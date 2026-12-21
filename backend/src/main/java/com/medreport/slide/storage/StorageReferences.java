package com.medreport.slide.storage;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.medreport.system.AuditService;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Component
@Order(10)
class StorageReferences implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final boolean legacyRead;

    private final StorageTargetService targets;
    private final AuditService audit;

    StorageReferences(JdbcTemplate jdbc, StorageTargetService targets, AuditService audit, @Value("${app.legacy-storage-read:false}") boolean legacyRead) {
        this.jdbc = jdbc;
        this.targets = targets;
        this.audit = audit;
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

    // More conservative than the migration manifest: retain deleted versions, task sources
    // and ambiguous pre-target rows until an operator has established their ownership.
    private boolean hasBusinessReference(long id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM slide_file WHERE storage_target_id=? OR archive_target_id=?
                        OR storage_target_id IS NULL OR (archive_target_id IS NULL AND archive_object_key IS NOT NULL))
                    OR EXISTS(SELECT 1 FROM file_asset WHERE storage_target_id=?)
                    OR EXISTS(SELECT 1 FROM file_version WHERE storage_target_id=?)
                    OR EXISTS(SELECT 1 FROM archive_task WHERE source_storage_id=? OR target_storage_id=?)
                    OR EXISTS(SELECT 1 FROM backup_task WHERE source_storage_id=? OR target_storage_id=?)
                """, Boolean.class, id,id,id,id,id,id,id,id));
    }

    @Override
    @Transactional(isolation = Isolation.SERIALIZABLE)
    public void run(ApplicationArguments args) {
        if (legacyRead || args.containsOption("migrate-storage-target")) return;
        var legacy = jdbc.queryForList("SELECT id,storage_class FROM storage_target WHERE storage_type='S3' ORDER BY id FOR UPDATE");
        for (var row : legacy) {
            long id = ((Number)row.get("id")).longValue();
            if (hasBusinessReference(id)) {
                throw new IllegalStateException("Migrate referenced legacy storage target " + id + " before normal startup");
            }
        }
        if (args.containsOption("relocate-file-target")) return;
        for (var row : legacy) {
            long id = ((Number)row.get("id")).longValue();
            int archives = 0;
            if (jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM archive_policy WHERE target_storage_id=?)", Boolean.class, id)) {
                archives = jdbc.update("UPDATE archive_policy SET target_storage_id=? WHERE target_storage_id=?",
                        targets.requireClass("ARCHIVE").id(), id);
            }
            int backups = 0;
            if (jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM backup_policy WHERE target_storage_id=?)", Boolean.class, id)) {
                long destination = targets.requireClass("BACKUP").id();
                if (jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM backup_policy WHERE source_storage_id=? AND target_storage_id=?)",
                        Boolean.class, destination, id)) throw new IllegalStateException("Backup target would coincide with source for " + id);
                backups = jdbc.update("UPDATE backup_policy SET target_storage_id=? WHERE target_storage_id=?", destination, id);
            }
            int sources = 0;
            if (jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM backup_policy WHERE source_storage_id=?)", Boolean.class, id)) {
                long replacement = targets.requireClass(String.valueOf(row.get("storage_class"))).id();
                if (jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM backup_policy WHERE source_storage_id=? AND target_storage_id=?)",
                        Boolean.class, id, replacement)) throw new IllegalStateException("Backup source and destination would coincide for " + id);
                sources = jdbc.update("UPDATE backup_policy SET source_storage_id=? WHERE source_storage_id=?", replacement, id);
            }
            int disabled = jdbc.update("UPDATE storage_target SET enabled=0 WHERE id=? AND enabled=1", id);
            if (archives + backups + sources + disabled > 0) {
                audit.log("SYSTEM","RETIRE_UNUSED_S3","STORAGE",id,"SUCCESS",
                        "archiveTargets=" + archives + ", backupTargets=" + backups + ", backupSources=" + sources);
            }
        }
    }
}
