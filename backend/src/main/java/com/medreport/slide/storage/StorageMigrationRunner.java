package com.medreport.slide.storage;

import com.medreport.common.BizException;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** An explicit offline operation. The target ID remains stable across cutover. */
@Component
@Order(20)
class StorageMigrationRunner implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final StorageReferences references;
    private final FileStorageProvider files;
    private final StorageTargetService targets;
    private final S3StorageProvider storage;
    private final boolean offline;

    StorageMigrationRunner(JdbcTemplate jdbc, StorageTargetService targets, S3StorageProvider storage, StorageReferences references, FileStorageProvider files,
            @Value("${app.scheduling-enabled:true}") boolean scheduling,
            @Value("${spring.main.web-application-type:servlet}") String webType) {
        this.jdbc = jdbc;
        this.references = references;
        this.files = files;
        this.targets = targets;
        this.storage = storage;
        this.offline = !scheduling && "none".equalsIgnoreCase(webType);
    }

    @Override
    public void run(ApplicationArguments args) {
        if (args.containsOption("relocate-file-target")) {
            relocate(args);
            return;
        }
        if (!args.containsOption("migrate-storage-target")) return;
        if (!offline) throw new BizException("迁移要求禁用 HTTP 服务及后台调度");
        var ids = args.getOptionValues("migrate-storage-target");
        if (ids == null || ids.size() != 1) throw new BizException("请指定唯一的迁移目标 ID");
        long id = Long.parseLong(ids.getFirst());
        var legacy = targets.find(id);
        if (!"S3".equals(legacy.storageType())) throw new BizException("迁移源必须是旧 S3 目标");
        var destination = new StorageTarget(id, legacy.name(), "FILE", null, null, null, "", "", legacy.storageClass(), true);
        long count = storage.migrate(legacy, destination);
        if (args.containsOption("commit-storage-cutover")) {
            var keys = references.keys(id);
            for (String key : keys) if (key != null) {
                if (!storage.metadata(legacy, key).equals(storage.metadata(destination, key))) {
                    throw new BizException("数据库引用的内容未通过迁移校验");
                }
            }
            if (jdbc.update("UPDATE storage_target SET storage_type='FILE' WHERE id=? AND storage_type='S3'", id) != 1) {
                throw new BizException("旧存储目标状态变更，停止切换");
            }
        }
        LoggerFactory.getLogger(getClass()).info("Storage migration target={}, verified objects={}, cutover={}",
                id, count, args.containsOption("commit-storage-cutover"));
    }
    private void relocate(ApplicationArguments args) {
        if (!offline) throw new BizException("文件迁移要求禁用 HTTP 服务及后台调度");
        long id = Long.parseLong(option(args, "relocate-file-target"));
        String alias = option(args, "destination-mount");
        var source = targets.find(id);
        if (!"FILE".equals(source.storageType()) || alias.equals(source.mountAlias())
                || !("LEGACY".equals(alias) || alias.equals(source.storageClass()))) {
            throw new BizException("目标类型或挂载别名无效");
        }
        var destination = new StorageTarget(id, source.name(), "FILE", null, null, null, "", "",
                source.storageClass(), true, alias);
        var sourceDir = files.storageRoot(source.mountAlias()).resolve(Long.toString(id));
        files.storageRoot(alias);
        long count = 0;
        try (var paths = java.nio.file.Files.walk(sourceDir)) {
            var iterator = paths.iterator();
            while (iterator.hasNext()) {
                var path = iterator.next();
                if (java.nio.file.Files.isSymbolicLink(path)) throw new BizException("迁移目录不能包含符号链接");
                if (!java.nio.file.Files.isRegularFile(path) || path.getFileName().toString().startsWith(".upload-")) continue;
                String key = sourceDir.relativize(path).toString().replace(java.io.File.separatorChar, '/');
                copyAndVerify(source, destination, key);
                count++;
            }
        } catch (java.io.IOException ex) {
            throw new BizException("文件目标迁移失败，请检查源挂载及权限");
        }
        for (String key : references.keys(id)) if (key != null) copyAndVerify(source, destination, key);
        if (args.containsOption("commit-storage-cutover")
                && jdbc.update("UPDATE storage_target SET mount_alias=? WHERE id=? AND storage_type='FILE' AND mount_alias=?",
                alias, id, source.mountAlias()) != 1) throw new BizException("存储目标已变更");
        LoggerFactory.getLogger(getClass()).info("File relocation target={}, verified objects={}, cutover={}",
                id, count, args.containsOption("commit-storage-cutover"));
    }

    private void copyAndVerify(StorageTarget source, StorageTarget destination, String key) {
        var expected = storage.metadata(source, key);
        if (!storage.exists(destination, key)) storage.copy(source, key, destination, key);
        if (!expected.equals(storage.metadata(destination, key))) throw new BizException("目标文件与源文件不一致");
    }

    private String option(ApplicationArguments args, String name) {
        var entries = args.getOptionValues(name);
        if (entries == null || entries.size() != 1) throw new BizException("缺少或重复指定参数 " + name);
        return entries.getFirst();
    }
}
