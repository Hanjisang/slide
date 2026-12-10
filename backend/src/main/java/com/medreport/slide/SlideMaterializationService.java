package com.medreport.slide;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medreport.common.BizException;
import com.medreport.slide.storage.StorageProvider;
import com.medreport.slide.storage.StorageTarget;
import com.medreport.slide.storage.StorageTargetService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileStore;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

@Service
public class SlideMaterializationService {
    private static final int LOCK_STRIPES = 256;

    private final JdbcTemplate jdbc;
    private final StorageTargetService targets;
    private final StorageProvider storage;
    private final ObjectMapper objectMapper;
    private final Path cacheRoot;
    private final Path ingressRoot;
    private final ReentrantLock[] locks = new ReentrantLock[LOCK_STRIPES];

    public SlideMaterializationService(JdbcTemplate jdbc, StorageTargetService targets, StorageProvider storage,
                                       ObjectMapper objectMapper,
                                       @Value("${app.slide-cache-dir:${SLIDE_CACHE_DIR:/data/slides}}") String cacheDir,
                                       @Value("${app.slide-ingress-dir:${SLIDE_INGRESS_DIR:/data/slide-ingress}}") String ingressDir) {
        this.jdbc = jdbc;
        this.targets = targets;
        this.storage = storage;
        this.objectMapper = objectMapper;
        this.cacheRoot = initializeRoot(cacheDir, "SLIDE_CACHE_DIR");
        this.ingressRoot = initializeRoot(ingressDir, "SLIDE_INGRESS_DIR");
        for (int index = 0; index < locks.length; index++) locks[index] = new ReentrantLock();
    }

    public StagedSlide stage(MultipartFile file, String extension) {
        String normalizedExtension = normalizeExtension(extension);
        Path temporary = ingressRoot.resolve(UUID.randomUUID() + ".part");
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            try (InputStream input = file.getInputStream();
                 OutputStream raw = Files.newOutputStream(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                 DigestOutputStream output = new DigestOutputStream(raw, digest)) {
                input.transferTo(output);
            }
            long size = Files.size(temporary);
            if (size <= 0) throw new SlideMaterializationException("LOCAL_FILE_MISSING", "上传文件为空");
            return new StagedSlide(temporary, normalizedExtension, size, HexFormat.of().formatHex(digest.digest()));
        } catch (SlideMaterializationException ex) {
            deleteQuietly(temporary);
            throw ex;
        } catch (Exception ex) {
            deleteQuietly(temporary);
            throw ioFailure("写入上传临时文件失败", ex);
        }
    }

    public Path install(long slideId, StagedSlide staged) {
        ReentrantLock lock = lock(slideId);
        lock.lock();
        try (ProcessLock ignored = processLock(slideId)) {
            Map<String, Object> slide = slide(slideId);
            long expectedSize = number(slide.get("file_size"), "file_size");
            String expectedMd5 = text(slide.get("md5"));
            if (expectedSize != staged.size() || !expectedMd5.equalsIgnoreCase(staged.md5())) {
                throw new SlideMaterializationException("LOCAL_FILE_CHECKSUM_MISMATCH", "上传临时文件与数据库完整性信息不一致");
            }
            Path source = sourcePath(slideId, staged.extension());
            installFromFile(slideId, staged.path(), source, expectedSize, expectedMd5);
            return source;
        } finally {
            deleteQuietly(staged.path());
            lock.unlock();
        }
    }

    public Path ensureMaterialized(long slideId) {
        ReentrantLock lock = lock(slideId);
        lock.lock();
        try (ProcessLock ignored = processLock(slideId)) {
            Map<String, Object> slide = slide(slideId);
            Path source = sourcePath(slideId, text(slide.get("file_extension")));
            long expectedSize = number(slide.get("file_size"), "file_size");
            String expectedMd5 = text(slide.get("md5"));
            if (isValidLocal(source, expectedSize) && checksumMatches(source, expectedMd5)) {
                if (!isValidManifest(slideId, source, expectedSize, expectedMd5)) {
                    ensureManifest(slideId, source, expectedSize, expectedMd5);
                }
                return source;
            }
            return materializeLocked(slideId, slide, source, expectedSize, expectedMd5);
        } finally {
            lock.unlock();
        }
    }

    public Path materialize(long slideId) {
        ReentrantLock lock = lock(slideId);
        lock.lock();
        try (ProcessLock ignored = processLock(slideId)) {
            Map<String, Object> slide = slide(slideId);
            Path source = sourcePath(slideId, text(slide.get("file_extension")));
            return materializeLocked(slideId, slide, source, number(slide.get("file_size"), "file_size"), text(slide.get("md5")));
        } finally {
            lock.unlock();
        }
    }

    public boolean validateLocal(long slideId) {
        ReentrantLock lock = lock(slideId);
        lock.lock();
        try (ProcessLock ignored = processLock(slideId)) {
            Map<String, Object> slide = slide(slideId);
            Path source = sourcePath(slideId, text(slide.get("file_extension")));
            return isValidLocal(source, number(slide.get("file_size"), "file_size")) && checksumMatches(source, text(slide.get("md5")));
        } finally {
            lock.unlock();
        }
    }

    public void discard(StagedSlide staged) {
        if (staged != null) deleteQuietly(staged.path());
    }

    private Path materializeLocked(long slideId, Map<String, Object> slide, Path source, long expectedSize, String expectedMd5) {
        Object targetId = slide.get("storage_target_id");
        if (!(targetId instanceof Number number)) {
            throw new SlideMaterializationException("STORAGE_READ_FAILED", "切片未关联 StorageTarget");
        }
        StorageTarget target = targets.find(number.longValue());
        String objectKey = text(slide.get("object_key"));
        Path part = source.resolveSibling("." + source.getFileName() + "." + UUID.randomUUID() + ".part");
        if (!isValidLocal(source, expectedSize)) {
            deleteQuietly(manifestPath(slideId));
            deleteQuietly(source);
        }
        ensureSpace(source.getParent(), expectedSize);
        try (InputStream input = storage.read(target, objectKey)) {
            copyWithDigest(input, part, expectedSize, expectedMd5, true);
            atomicReplace(part, source);
            ensureManifest(slideId, source, expectedSize, expectedMd5);
            return source;
        } catch (SlideMaterializationException ex) {
            deleteQuietly(part);
            throw ex;
        } catch (BizException ex) {
            deleteQuietly(part);
            String message = ex.getMessage() == null ? "对象读取失败" : ex.getMessage();
            String code = message.startsWith("STORAGE_OBJECT_NOT_FOUND") ? "STORAGE_OBJECT_NOT_FOUND" : "STORAGE_READ_FAILED";
            throw new SlideMaterializationException(code, message, ex);
        } catch (Exception ex) {
            deleteQuietly(part);
            throw ioFailure("恢复本地切片失败", ex);
        }
    }

    private void installFromFile(long slideId, Path staged, Path source, long expectedSize, String expectedMd5) {
        Path part = source.resolveSibling("." + source.getFileName() + "." + UUID.randomUUID() + ".part");
        ensureSpace(source.getParent(), expectedSize);
        try (InputStream input = Files.newInputStream(staged)) {
            copyWithDigest(input, part, expectedSize, expectedMd5, false);
            atomicReplace(part, source);
            ensureManifest(slideId, source, expectedSize, expectedMd5);
        } catch (SlideMaterializationException ex) {
            deleteQuietly(part);
            throw ex;
        } catch (Exception ex) {
            deleteQuietly(part);
            throw ioFailure("生成标准解析文件失败", ex);
        }
    }

    private void copyWithDigest(InputStream input, Path part, long expectedSize, String expectedMd5, boolean storageSource) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("MD5");
        try (DigestInputStream checked = new DigestInputStream(input, digest);
             OutputStream output = Files.newOutputStream(part, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            byte[] buffer = new byte[1024 * 1024];
            while (true) {
                int count;
                try {
                    count = checked.read(buffer);
                } catch (IOException ex) {
                    String code = storageSource ? "STORAGE_READ_FAILED" : "MATERIALIZE_FAILED";
                    throw new SlideMaterializationException(code, "读取源文件失败: " + ex.getMessage(), ex);
                }
                if (count < 0) break;
                try {
                    output.write(buffer, 0, count);
                } catch (IOException ex) {
                    throw ioFailure("写入物化临时文件失败", ex);
                }
            }
        }
        long actualSize = Files.size(part);
        if (actualSize != expectedSize) {
            throw new SlideMaterializationException("LOCAL_FILE_SIZE_MISMATCH", "期望 " + expectedSize + " 字节，实际 " + actualSize + " 字节");
        }
        String actualMd5 = HexFormat.of().formatHex(digest.digest());
        if (!expectedMd5.isBlank() && !actualMd5.equalsIgnoreCase(expectedMd5)) {
            throw new SlideMaterializationException("LOCAL_FILE_CHECKSUM_MISMATCH", "期望 MD5 " + expectedMd5 + "，实际 " + actualMd5);
        }
    }

    private void ensureManifest(long slideId, Path source, long size, String md5) {
        Path manifest = manifestPath(slideId);
        Path part = manifest.resolveSibling(".manifest." + UUID.randomUUID() + ".part");
        try {
            byte[] json = objectMapper.writeValueAsBytes(new Manifest(slideId, source.getFileName().toString(),
                    extension(source.getFileName().toString()), size, md5));
            Files.write(part, json, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            atomicReplace(part, manifest);
        } catch (SlideMaterializationException ex) {
            deleteQuietly(part);
            throw ex;
        } catch (Exception ex) {
            deleteQuietly(part);
            throw ioFailure("写入切片 manifest 失败", ex);
        }
    }

    private void atomicReplace(Path part, Path target) {
        try {
            Files.move(part, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ex) {
            throw new SlideMaterializationException("MATERIALIZE_FAILED", "文件系统不支持原子替换: " + target, ex);
        } catch (IOException ex) {
            throw ioFailure("原子替换失败: " + target, ex);
        }
    }

    private boolean isValidLocal(Path source, long expectedSize) {
        try {
            return !Files.isSymbolicLink(source)
                    && Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)
                    && Files.size(source) > 0
                    && Files.size(source) == expectedSize;
        } catch (IOException ex) {
            return false;
        }
    }

    private boolean checksumMatches(Path source, String expectedMd5) {
        if (expectedMd5 == null || expectedMd5.isBlank()) return true;
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            try (DigestInputStream input = new DigestInputStream(Files.newInputStream(source), digest)) {
                input.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(digest.digest()).equalsIgnoreCase(expectedMd5);
        } catch (Exception ex) {
            return false;
        }
    }

    private boolean isValidManifest(long slideId, Path source, long size, String md5) {
        Path manifestPath = manifestPath(slideId);
        try {
            if (Files.isSymbolicLink(manifestPath) || !Files.isRegularFile(manifestPath, LinkOption.NOFOLLOW_LINKS)) return false;
            Manifest manifest = objectMapper.readValue(Files.readAllBytes(manifestPath), Manifest.class);
            return manifest.slideId() == slideId
                    && manifest.sourceFile().equals(source.getFileName().toString())
                    && manifest.extension().equals(extension(source.getFileName().toString()))
                    && manifest.size() == size
                    && manifest.md5().equalsIgnoreCase(md5);
        } catch (Exception ex) {
            return false;
        }
    }

    private Path sourcePath(long slideId, String extension) {
        Path directory = slideDirectory(slideId);
        return directory.resolve("source." + normalizeExtension(extension));
    }

    private Path slideDirectory(long slideId) {
        if (slideId <= 0) throw new SlideMaterializationException("MATERIALIZE_FAILED", "非法 slideId");
        Path directory = cacheRoot.resolve(Long.toString(slideId)).normalize();
        if (!directory.getParent().equals(cacheRoot)) throw new SlideMaterializationException("MATERIALIZE_FAILED", "切片路径逃逸缓存根目录");
        try {
            if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(directory)) {
                throw new SlideMaterializationException("LOCAL_FILE_NOT_REGULAR", "切片缓存目录不能是符号链接");
            }
            Files.createDirectories(directory);
            return directory;
        } catch (SlideMaterializationException ex) {
            throw ex;
        } catch (IOException ex) {
            throw ioFailure("创建切片缓存目录失败", ex);
        }
    }

    private Path manifestPath(long slideId) {
        return slideDirectory(slideId).resolve("manifest.json");
    }

    private Map<String, Object> slide(long slideId) {
        var rows = jdbc.queryForList("SELECT id,storage_target_id,object_key,file_extension,file_size,md5 FROM slide_file WHERE id=? AND deleted=0", slideId);
        if (rows.isEmpty()) throw new SlideMaterializationException("LOCAL_FILE_MISSING", "切片记录不存在: " + slideId);
        return rows.getFirst();
    }

    private Path initializeRoot(String configured, String name) {
        Path root = Path.of(configured).toAbsolutePath().normalize();
        try {
            if (Files.exists(root, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(root)) {
                throw new IllegalStateException(name + " 不能是符号链接");
            }
            Files.createDirectories(root);
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS) || !Files.isWritable(root)) {
                throw new IllegalStateException(name + " 不可写: " + root);
            }
            return root;
        } catch (IOException ex) {
            throw new IllegalStateException("无法初始化 " + name + ": " + root, ex);
        }
    }

    private void ensureSpace(Path directory, long expectedSize) {
        try {
            FileStore store = Files.getFileStore(directory);
            if (expectedSize > 0 && store.getUsableSpace() < expectedSize) {
                throw new SlideMaterializationException("MATERIALIZE_FAILED", "磁盘可用空间不足");
            }
        } catch (SlideMaterializationException ex) {
            throw ex;
        } catch (IOException ex) {
            throw ioFailure("检查磁盘空间失败", ex);
        }
    }

    private ReentrantLock lock(long slideId) {
        return locks[Math.floorMod(Long.hashCode(slideId), locks.length)];
    }

    private ProcessLock processLock(long slideId) {
        Path lockPath = slideDirectory(slideId).resolve(".materialize.lock");
        try {
            FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            try {
                return new ProcessLock(channel, channel.lock());
            } catch (Exception ex) {
                channel.close();
                throw ex;
            }
        } catch (Exception ex) {
            throw ioFailure("获取切片物化锁失败", ex);
        }
    }

    private String normalizeExtension(String extension) {
        String value = extension == null ? "" : extension.toLowerCase(Locale.ROOT).trim();
        if (!value.matches("[a-z0-9]{1,20}")) {
            throw new SlideMaterializationException("MATERIALIZE_FAILED", "非法切片扩展名");
        }
        return value;
    }

    private long number(Object value, String field) {
        if (value instanceof Number number) return number.longValue();
        throw new SlideMaterializationException("MATERIALIZE_FAILED", "切片字段缺失: " + field);
    }

    private String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private String extension(String fileName) {
        int index = fileName.lastIndexOf('.');
        return index < 0 ? "" : fileName.substring(index + 1).toLowerCase(Locale.ROOT);
    }

    private SlideMaterializationException ioFailure(String action, Exception ex) {
        String detail = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
        return new SlideMaterializationException("MATERIALIZE_FAILED", action + ": " + detail, ex);
    }

    private void deleteQuietly(Path path) {
        try {
            if (path != null) Files.deleteIfExists(path);
        } catch (IOException ignored) {
        }
    }

    public record StagedSlide(Path path, String extension, long size, String md5) {}
    private record Manifest(long slideId, String sourceFile, String extension, long size, String md5) {}
    private record ProcessLock(FileChannel channel, FileLock lock) implements AutoCloseable {
        @Override
        public void close() {
            try {
                lock.release();
            } catch (IOException ignored) {
            }
            try {
                channel.close();
            } catch (IOException ignored) {
            }
        }
    }
}
