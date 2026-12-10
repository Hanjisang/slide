package com.medreport.slide.storage;

import com.medreport.common.BizException;
import io.minio.*;
import io.minio.errors.ErrorResponseException;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

@Component
public class S3StorageProvider implements StorageProvider {
    private final FileStorageProvider files;
    private final boolean legacyRead;

    @org.springframework.beans.factory.annotation.Autowired
    S3StorageProvider(FileStorageProvider files, @org.springframework.beans.factory.annotation.Value("${app.legacy-storage-read:false}") boolean legacyRead) {
        this.files = files;
        this.legacyRead = legacyRead;
    }

    @Override
    public void upload(StorageTarget target, String objectKey, InputStream input, long size, String contentType) {
        if (!isFile(target) || !target.enabled()) throw new BizException("仅允许写入已启用的文件存储目标");
        files.upload(target, objectKey, input, size);
    }

    @Override
    public InputStream read(StorageTarget target, String objectKey) {
        if (isFile(target)) return files.read(target, objectKey);
        ensureS3(target);
        try {
            MinioClient client = client(target);
            String resolvedKey = key(target, objectKey);
            client.statObject(StatObjectArgs.builder().bucket(target.bucket()).object(resolvedKey).build());
            return client.getObject(GetObjectArgs.builder().bucket(target.bucket()).object(resolvedKey).build());
        } catch (ErrorResponseException ex) {
            String code = ex.errorResponse() == null ? "" : ex.errorResponse().code();
            if ("NoSuchKey".equals(code) || "NoSuchObject".equals(code) || "NoSuchBucket".equals(code)) {
                throw new BizException("STORAGE_OBJECT_NOT_FOUND: " + ex.getMessage());
            }
            throw new BizException("STORAGE_READ_FAILED: " + ex.getMessage());
        } catch (Exception ex) {
            throw new BizException("STORAGE_READ_FAILED: " + ex.getMessage());
        }
    }

    @Override
    public FileMetadata copy(StorageTarget source, String sourceObjectKey, StorageTarget target, String targetObjectKey) {
        FileMetadata sourceMetadata = metadata(source, sourceObjectKey);
        try (InputStream input = read(source, sourceObjectKey)) {
            upload(target, targetObjectKey, input, sourceMetadata.size(), "application/octet-stream");
        } catch (Exception ex) {
            throw ex instanceof BizException biz ? biz : new BizException("对象复制失败: " + ex.getMessage());
        }
        return metadata(target, targetObjectKey);
    }

    @Override
    public void delete(StorageTarget target, String objectKey) {
        if (!isFile(target)) return; // Preserve legacy objects during migration.
        files.delete(target, objectKey);
    }

    @Override
    public boolean exists(StorageTarget target, String objectKey) {
        if (isFile(target)) return files.exists(target, objectKey);
        try {
            client(target).statObject(StatObjectArgs.builder().bucket(target.bucket()).object(key(target, objectKey)).build());
            return true;
        } catch (Exception ex) {
            return false;
        }
    }

    @Override
    public FileMetadata metadata(StorageTarget target, String objectKey) {
        if (isFile(target)) return files.metadata(target, objectKey);
        try {
            StatObjectResponse stat = client(target).statObject(StatObjectArgs.builder().bucket(target.bucket()).object(key(target, objectKey)).build());
            MessageDigest digest = MessageDigest.getInstance("MD5");
            try (DigestInputStream input = new DigestInputStream(read(target, objectKey), digest)) {
                input.transferTo(java.io.OutputStream.nullOutputStream());
            }
            return new FileMetadata(stat.size(), HexFormat.of().formatHex(digest.digest()));
        } catch (Exception ex) {
            throw ex instanceof BizException biz ? biz : new BizException("对象元数据读取失败: " + ex.getMessage());
        }
    }

    public Map<String,Object> probe(StorageTarget target){
        if (isFile(target)) return files.probe(target);
        ensureS3(target);
        try {
            long bytes=0,objects=0;
            MinioClient client=client(target);
            if(!client.bucketExists(BucketExistsArgs.builder().bucket(target.bucket()).build()))throw new BizException("Bucket 不存在");
            for(Result<io.minio.messages.Item> result:client.listObjects(ListObjectsArgs.builder().bucket(target.bucket()).recursive(true).build())){
                io.minio.messages.Item item=result.get();bytes+=item.size();objects++;
            }
            Map<String,Object> probe=new LinkedHashMap<>();probe.put("usedBytes",bytes);probe.put("objectCount",objects);
            probe.put("capacityBytes","UNKNOWN");probe.put("availableBytes","UNKNOWN");probe.put("readStatus","UP");probe.put("writeStatus","NOT_TESTED");
            return probe;
        } catch(Exception ex){throw ex instanceof BizException biz?biz:new BizException("存储探测失败: "+ex.getMessage());}
    }

    long migrate(StorageTarget source, StorageTarget destination) {
        ensureS3(source);
        String base = key(source, "");
        long copied = 0;
        try {
            var objects = client(source).listObjects(ListObjectsArgs.builder().bucket(source.bucket())
                    .prefix(base).recursive(true).build());
            for (var result : objects) {
                var item = result.get();
                if (item.isDir()) continue;
                String object = item.objectName().substring(base.length());
                FileMetadata expected = metadata(source, object);
                if (!files.exists(destination, object)) {
                    try (var input = read(source, object)) {
                        files.upload(destination, object, input, expected.size());
                    }
                }
                if (!expected.equals(files.metadata(destination, object))) {
                    throw new BizException("迁移目标内容与源对象不一致");
                }
                copied++;
            }
            return copied;
        } catch (Exception ex) {
            throw ex instanceof BizException biz ? biz : new BizException("读取旧对象并迁移失败");
        }
    }

    private boolean isFile(StorageTarget target) {
        return "FILE".equalsIgnoreCase(target.storageType());
    }

    private MinioClient client(StorageTarget target) {
        ensureS3(target);
        return MinioClient.builder().endpoint(target.endpoint()).credentials(target.accessKey(), target.secretKey()).build();
    }

    private String key(StorageTarget target, String objectKey) {
        String base = target.basePath() == null ? "" : target.basePath().replaceAll("^/+|/+$", "");
        return base.isBlank() ? objectKey : base + "/" + objectKey;
    }

    private void ensureS3(StorageTarget target) {
        if (!legacyRead) throw new BizException("旧 S3 读取仅用于经授权的迁移或过渡环境");
        if (!"S3".equalsIgnoreCase(target.storageType())) throw new BizException("当前 StorageProvider 仅支持 S3");
        if (!target.enabled()) throw new BizException("存储目标已停用");
    }
}
