package com.medreport.slide.storage;

import com.medreport.common.BizException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.*;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;

@Component
class FileStorageProvider {
    private final Path root;

    FileStorageProvider(@Value("${app.storage-root:./data/storage}") String root) {
        this.root = Path.of(root).toAbsolutePath().normalize();
    }

    private Path objectPath(StorageTarget target, String key) {
        if (target.id() <= 0 || key == null || key.isBlank() || key.contains("\\") || key.contains(":")) {
            throw new BizException("对象键无效");
        }
        Path path = root.resolve(Long.toString(target.id()));
        for (String component : key.split("/", -1)) {
            if (component.isBlank() || component.equals(".") || component.equals("..")) throw new BizException("对象键无效");
            path = path.resolve(component);
        }
        for (Path current = path; current != null; current = current.getParent()) {
            if (Files.isSymbolicLink(current)) throw new BizException("存储目录不允许符号链接");
        }
        return path;
    }

    void upload(StorageTarget target, String key, InputStream input, long size) {
        Path path = objectPath(target, key);
        Path temporary = null;
        try {
            Files.createDirectories(path.getParent());
            temporary = Files.createTempFile(path.getParent(), ".upload-", ".part");
            long actual;
            try (OutputStream out = Files.newOutputStream(temporary)) {
                actual = input.transferTo(out);
            }
            if (actual != size) throw new IOException("size mismatch");
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ex) {
            throw new BizException("STORAGE_WRITE_FAILED: 文件写入或原子发布失败");
        } finally {
            if (temporary != null) {
                try { Files.deleteIfExists(temporary); } catch (IOException ignored) { }
            }
        }
    }

    InputStream read(StorageTarget target, String key) {
        Path path = objectPath(target, key);
        try {
            return Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException ex) {
            throw new BizException("STORAGE_OBJECT_NOT_FOUND: 文件不存在");
        } catch (IOException ex) {
            throw new BizException("STORAGE_READ_FAILED: 文件读取失败");
        }
    }

    boolean exists(StorageTarget target, String key) {
        return Files.isRegularFile(objectPath(target, key), LinkOption.NOFOLLOW_LINKS);
    }

    void delete(StorageTarget target, String key) {
        try { Files.deleteIfExists(objectPath(target, key)); }
        catch (IOException ex) { throw new BizException("文件删除失败"); }
    }

    FileMetadata metadata(StorageTarget target, String key) {
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            long size;
            try (DigestInputStream input = new DigestInputStream(read(target, key), digest)) {
                size = input.transferTo(OutputStream.nullOutputStream());
            }
            return new FileMetadata(size, HexFormat.of().formatHex(digest.digest()));
        } catch (Exception ex) {
            throw ex instanceof BizException biz ? biz : new BizException("STORAGE_READ_FAILED: 文件校验失败");
        }
    }

    Map<String,Object> probe(StorageTarget target) {
        Path dir = objectPath(target, ".probe").getParent();
        try {
            Files.createDirectories(dir);
            var disk = Files.getFileStore(dir);
            return Map.of("capacityBytes", disk.getTotalSpace(), "availableBytes", disk.getUsableSpace(),
                    "readStatus", Files.isReadable(dir) ? "UP" : "DOWN",
                    "writeStatus", Files.isWritable(dir) ? "UP" : "DOWN");
        } catch (IOException ex) {
            throw new BizException("文件存储探测失败");
        }
    }
}
