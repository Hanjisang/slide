-- MySQL 8.4, single maintenance session, all application writers stopped.
-- Default is read-only for business tables. Back up first. For authorized execution only:
-- SET @bug31_confirm = 'EMPTY_FILE_DATABASE';
SET TRANSACTION ISOLATION LEVEL SERIALIZABLE;
START TRANSACTION;
SELECT id,storage_type,storage_class,enabled FROM storage_target ORDER BY id FOR UPDATE;
SET @hot = (SELECT id FROM storage_target WHERE storage_type='FILE' AND enabled=1 AND storage_class='HOT' AND mount_alias='LEGACY' ORDER BY id LIMIT 1);
SET @arc = (SELECT id FROM storage_target WHERE storage_type='FILE' AND enabled=1 AND storage_class='ARCHIVE' AND mount_alias='ARCHIVE' ORDER BY id LIMIT 1);
SET @bak = (SELECT id FROM storage_target WHERE storage_type='FILE' AND enabled=1 AND storage_class='BACKUP' AND mount_alias='BACKUP' ORDER BY id LIMIT 1);
SET @eligible = (
    DATABASE()='medical_report' AND @hot IS NOT NULL AND @arc IS NOT NULL AND @bak IS NOT NULL
    AND NOT EXISTS (SELECT 1 FROM slide_file)
    AND NOT EXISTS (SELECT 1 FROM file_asset)
    AND NOT EXISTS (SELECT 1 FROM file_version)
    AND NOT EXISTS (SELECT 1 FROM archive_task)
    AND NOT EXISTS (SELECT 1 FROM backup_task)
    AND NOT EXISTS (SELECT 1 FROM report_batch)
    AND NOT EXISTS (SELECT 1 FROM backup_policy p JOIN storage_target s ON s.id=p.source_storage_id
        JOIN storage_target t ON t.id=p.target_storage_id
        WHERE (s.storage_type='S3' AND s.storage_class NOT IN ('HOT','ARCHIVE'))
           OR (t.storage_type='S3' AND s.id=@bak)
           OR (s.storage_type='S3' AND t.id=IF(s.storage_class='HOT',@hot,@arc)))
    AND NOT EXISTS (SELECT 1 FROM backup_policy p LEFT JOIN storage_target s ON s.id=p.source_storage_id
        LEFT JOIN storage_target t ON t.id=p.target_storage_id WHERE s.id IS NULL OR t.id IS NULL)
);
SET @apply = (@eligible AND COALESCE(@bug31_confirm='EMPTY_FILE_DATABASE',0));
SET @bug31_confirm = NULL;
SELECT @eligible AS empty_and_configured,@apply AS authorized_and_eligible,@hot AS hot_id,@arc AS archive_id,@bak AS backup_id;
INSERT INTO operation_log(username,operation,module,business_id,result,detail)
SELECT 'SYSTEM','BUG31_OFFLINE','STORAGE',s.id,'SUCCESS',CONCAT('FILE targets ',@hot,',',@arc,',',@bak)
FROM storage_target s WHERE @apply=1 AND s.storage_type='S3' AND (s.enabled=1
 OR EXISTS(SELECT 1 FROM archive_policy WHERE target_storage_id=s.id)
 OR EXISTS(SELECT 1 FROM backup_policy WHERE source_storage_id=s.id OR target_storage_id=s.id));
UPDATE archive_policy p JOIN storage_target t ON t.id=p.target_storage_id
 SET p.target_storage_id=@arc WHERE @apply=1 AND t.storage_type='S3';
UPDATE backup_policy p JOIN storage_target s ON s.id=p.source_storage_id
 SET p.source_storage_id=IF(s.storage_class='HOT',@hot,@arc) WHERE @apply=1 AND s.storage_type='S3';
UPDATE backup_policy p JOIN storage_target t ON t.id=p.target_storage_id
 SET p.target_storage_id=@bak WHERE @apply=1 AND t.storage_type='S3';
UPDATE storage_target SET enabled=0 WHERE @apply=1 AND storage_type='S3' AND enabled=1;
COMMIT;
SET @apply = 0;
