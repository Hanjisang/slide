package com.medreport.slide.storage;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@Order(10)
class StorageReferences implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final boolean legacyRead;

    StorageReferences(JdbcTemplate jdbc, @Value("${app.legacy-storage-read:false}") boolean legacyRead) {
        this.jdbc = jdbc;
        this.legacyRead = legacyRead;
    }

    List<String> keys(long id) {
        return jdbc.queryForList("""
                SELECT object_key FROM slide_file WHERE storage_target_id=? AND deleted=0
                UNION SELECT archive_object_key FROM slide_file WHERE archive_target_id=? AND deleted=0
                UNION SELECT object_key FROM file_asset WHERE storage_target_id=? AND deleted=0
                UNION SELECT v.object_key FROM file_version v JOIN file_asset f ON f.id=v.file_id
                  WHERE v.storage_target_id=? AND f.deleted=0
                UNION SELECT target_object_key FROM archive_task WHERE target_storage_id=? AND status='SUCCESS'
                UNION SELECT target_object_key FROM backup_task WHERE target_storage_id=? AND status='SUCCESS'
                """, String.class, id, id, id, id, id, id);
    }

    @Override
    public void run(ApplicationArguments args) {
        if (legacyRead || args.containsOption("migrate-storage-target")) return;
        List<Long> legacyIds = jdbc.queryForList("SELECT id FROM storage_target WHERE storage_type='S3'", Long.class);
        for (long id : legacyIds) {
            Integer policies = jdbc.queryForObject("""
                    SELECT (SELECT COUNT(*) FROM archive_policy WHERE target_storage_id=? AND enabled=1)
                         + (SELECT COUNT(*) FROM backup_policy WHERE (source_storage_id=? OR target_storage_id=?) AND enabled=1)
                    """, Integer.class, id, id, id);
            if (!keys(id).isEmpty() || (policies != null && policies > 0)) {
                throw new IllegalStateException("Migrate referenced legacy storage target " + id + " before normal startup");
            }
        }
    }
}
