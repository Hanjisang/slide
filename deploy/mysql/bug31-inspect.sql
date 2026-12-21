-- MySQL 8.4. Read-only. No object keys, credentials, patient fields or endpoints.
START TRANSACTION READ ONLY;
SELECT id,storage_type,storage_class,mount_alias,enabled FROM storage_target ORDER BY id;
SELECT t.id,
 (SELECT COUNT(*) FROM slide_file WHERE storage_target_id=t.id OR archive_target_id=t.id) AS slides,
 (SELECT COUNT(*) FROM file_asset WHERE storage_target_id=t.id) AS assets,
 (SELECT COUNT(*) FROM file_version WHERE storage_target_id=t.id) AS versions,
 (SELECT COUNT(*) FROM archive_task WHERE source_storage_id=t.id OR target_storage_id=t.id) AS archives,
 (SELECT COUNT(*) FROM backup_task WHERE source_storage_id=t.id OR target_storage_id=t.id) AS backups,
 (SELECT COUNT(*) FROM archive_policy WHERE target_storage_id=t.id AND enabled=1) AS archive_policies,
 (SELECT COUNT(*) FROM backup_policy WHERE (source_storage_id=t.id OR target_storage_id=t.id) AND enabled=1) AS backup_policies
FROM storage_target t WHERE storage_type='S3';
SELECT COUNT(*) AS ambiguous_slides FROM slide_file
 WHERE storage_target_id IS NULL OR (archive_target_id IS NULL AND archive_object_key IS NOT NULL);
SELECT id,target_storage_id,enabled FROM archive_policy;
SELECT id,source_storage_id,target_storage_id,enabled FROM backup_policy;
COMMIT;
