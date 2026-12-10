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
    private final StorageTargetService targets;
    private final S3StorageProvider storage;
    private final boolean offline;

    StorageMigrationRunner(JdbcTemplate jdbc, StorageTargetService targets, S3StorageProvider storage,
            @Value("${app.scheduling-enabled:true}") boolean scheduling,
            @Value("${spring.main.web-application-type:servlet}") String webType) {
        this.jdbc = jdbc;
        this.targets = targets;
        this.storage = storage;
        this.offline = !scheduling && "none".equalsIgnoreCase(webType);
    }

    @Override
    public void run(ApplicationArguments args) {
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
            var keys = jdbc.queryForList("""
                    SELECT object_key FROM slide_file WHERE storage_target_id=? AND deleted=0
                    UNION SELECT archive_object_key FROM slide_file WHERE archive_target_id=? AND deleted=0
                    UNION SELECT object_key FROM file_asset WHERE storage_target_id=? AND deleted=0
                    UNION SELECT v.object_key FROM file_version v JOIN file_asset f ON f.id=v.file_id
                      WHERE v.storage_target_id=? AND f.deleted=0
                    UNION SELECT target_object_key FROM backup_task WHERE target_storage_id=? AND status='SUCCESS'
                    """, String.class, id, id, id, id, id);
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
}
