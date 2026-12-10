package com.medreport.slide;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medreport.common.BizException;
import com.medreport.file.FileAssetService;
import com.medreport.slide.file.SlideFileService;
import com.medreport.slide.storage.S3StorageProvider;
import com.medreport.slide.storage.StorageProvider;
import com.medreport.slide.storage.StorageTarget;
import com.medreport.slide.storage.StorageTargetService;
import com.medreport.slide.worker.SlideWorkerClient;
import com.medreport.system.AuditService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
@Order(10)
public class SlideService implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(SlideService.class);
    private static final Set<String> ALLOWED = Set.of("svs", "tmap", "kfb", "tron", "mdsx", "sdpc", "dmetrix", "fenlan", "zyp", "hwp", "csp");

    private final JdbcTemplate jdbc;
    private final StorageTargetService targets;
    private final StorageProvider storage;
    private final SlideFileService files;
    private final SlideWorkerClient worker;
    private final ObjectMapper objectMapper;
    private final AuditService audit;
    private final FileAssetService fileAssets;
    private final SlideMaterializationService materialization;

    public SlideService(JdbcTemplate jdbc, StorageTargetService targets, StorageProvider storage, SlideFileService files,
                        SlideWorkerClient worker, ObjectMapper objectMapper, AuditService audit, FileAssetService fileAssets,
                        SlideMaterializationService materialization) {
        this.jdbc = jdbc;
        this.targets = targets;
        this.storage = storage;
        this.files = files;
        this.worker = worker;
        this.objectMapper = objectMapper;
        this.audit = audit;
        this.fileAssets = fileAssets;
        this.materialization = materialization;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            if (storage instanceof S3StorageProvider s3) {
                for (Map<String, Object> row : targets.listSafe()) {
                    if (Boolean.TRUE.equals(asBoolean(row.get("enabled")))) {
                        s3.ensureBucket(targets.find(((Number) row.get("id")).longValue()));
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("Storage target initialization deferred: {}", ex.getMessage());
        }
    }

    public long upload(long caseId, String slideNo, MultipartFile file) {
        if (file.isEmpty()) throw new BizException("请选择切片文件");
        String fileName = safeName(file.getOriginalFilename());
        String extension = extension(fileName);
        if (!ALLOWED.contains(extension)) throw new BizException("不支持的切片扩展名: " + extension);
        List<Map<String, Object>> cases = jdbc.queryForList("SELECT * FROM pathology_case WHERE id=?", caseId);
        if (cases.isEmpty()) throw new BizException("病理病例不存在");
        Map<String, Object> pathologyCase = cases.getFirst();
        StorageTarget target = targets.requireClass("HOT");
        LocalDate now = LocalDate.now();
        String objectKey = "%04d/%02d/%02d/%s/%s".formatted(now.getYear(), now.getMonthValue(), now.getDayOfMonth(),
                pathologyCase.get("pathology_no"), UUID.randomUUID() + "-" + fileName);

        SlideMaterializationService.StagedSlide staged = materialization.stage(file, extension);
        long id = 0;
        boolean storagePersisted = false;
        boolean analysisStarted = false;
        try {
            jdbc.update("""
                    INSERT INTO slide_file(case_id,slide_no,file_name,display_name,specimen_type_code,file_extension,file_format,file_size,
                      bucket_name,object_key,md5,storage_target_id,storage_class,status,sdk_status,scan_time)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,'UPLOADING','UNKNOWN',NOW())
                    """, caseId, slideNo, fileName, fileName, pathologyCase.get("specimen_type_code"), extension,
                    extension.toUpperCase(Locale.ROOT), staged.size(), target.bucket(), objectKey, staged.md5(), target.id(), target.storageClass());
            id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
            Path source = materialization.install(id, staged);
            try (var input = Files.newInputStream(source)) {
                storage.upload(target, objectKey, input, staged.size(), "application/octet-stream");
            }
            storagePersisted = true;
            jdbc.update("UPDATE slide_file SET status='UPLOADED',error_message=NULL WHERE id=?", id);
            fileAssets.registerExisting("SLIDE", "PATHOLOGY", id, fileName, fileName, target.id(), objectKey,
                    staged.size(), staged.md5(), "SYSTEM");
            audit.log("SYSTEM", "上传切片", "数字切片", id, "SUCCESS", fileName);
            analysisStarted = true;
            analyze(id);
            return id;
        } catch (SlideMaterializationException ex) {
            if (id > 0) jdbc.update("UPDATE slide_file SET status='FAILED',error_message=? WHERE id=?", ex.persistedMessage(), id);
            throw new BizException("切片文件准备失败: " + ex.persistedMessage());
        } catch (Exception ex) {
            if (id > 0 && !storagePersisted) {
                jdbc.update("UPDATE slide_file SET status='FAILED',error_message=? WHERE id=?",
                        "UPLOAD/STORAGE_WRITE_FAILED: " + message(ex), id);
            } else if (id > 0 && !analysisStarted) {
                jdbc.update("UPDATE slide_file SET status='FAILED',error_message=? WHERE id=?",
                        "UPLOAD/POST_PERSIST_FAILED: " + message(ex), id);
            }
            throw ex instanceof BizException biz ? biz : new BizException("切片上传失败: " + message(ex));
        } finally {
            materialization.discard(staged);
        }
    }

    public Map<String, Object> analyze(long id) {
        Map<String, Object> slide = files.find(id);
        if ("METADATA_ONLY".equals(String.valueOf(slide.get("status")))) {
            throw new BizException("该切片仅登记元数据，未提供原始文件，无法执行解析");
        }
        jdbc.update("UPDATE slide_file SET status='MATERIALIZING',error_message=NULL WHERE id=?", id);
        try {
            materialization.ensureMaterialized(id);
        } catch (SlideMaterializationException ex) {
            jdbc.update("UPDATE slide_file SET status='FAILED',error_message=? WHERE id=?", ex.persistedMessage(), id);
            audit.log("SYSTEM", "物化切片", "数字切片", id, "FAILED", ex.persistedMessage());
            throw new BizException("切片本地文件准备失败: " + ex.persistedMessage());
        }

        jdbc.update("UPDATE slide_file SET status='PARSING',error_message=NULL WHERE id=?", id);
        try {
            Map<String, Object> result = worker.analyze(id);
            String resultStatus = String.valueOf(result.get("status"));
            boolean ready = "READY".equals(resultStatus);
            String parserCode = String.valueOf(result.getOrDefault("errorCode", "PARSER_FAILED"));
            String errorStage = parserCode.startsWith("LOCAL_") ? "MATERIALIZE" : "PARSER";
            String parserError = ready ? null : errorStage + "/" + parserCode + ": " + result.getOrDefault("error", resultStatus);
            jdbc.update("""
                    UPDATE slide_file SET file_format=?,adapter_type=?,sdk_status=?,width=?,height=?,level_count=?,levels_json=?,status=?,error_message=? WHERE id=?
                    """, result.getOrDefault("format", slide.get("file_format")), result.get("adapterType"), result.get("sdkStatus"),
                    result.get("width"), result.get("height"), result.get("levelCount"),
                    result.get("levels") == null ? null : objectMapper.writeValueAsString(result.get("levels")),
                    ready ? "READY" : "FAILED", parserError, id);
            return result;
        } catch (Exception ex) {
            String error = "PARSER/PARSER_FAILED: " + message(ex);
            jdbc.update("UPDATE slide_file SET status='FAILED',error_message=? WHERE id=?", error, id);
            audit.log("SYSTEM", "解析切片", "数字切片", id, "FAILED", error);
            throw ex instanceof BizException biz ? biz : new BizException("切片解析失败: " + message(ex));
        }
    }

    public byte[] tile(long id, int level, int x, int y) {
        requireReadable(id);
        return worker.tile(id, level, x, y);
    }

    public byte[] thumbnail(long id) {
        requireReadable(id);
        return worker.thumbnail(id);
    }

    private void requireReadable(long id) {
        String status = String.valueOf(files.find(id).get("status"));
        if (!Set.of("READY", "ARCHIVED").contains(status)) throw new BizException("切片尚未就绪");
    }

    private String safeName(String original) {
        String value = original == null ? "slide" : original.replace('\\', '/');
        return value.substring(value.lastIndexOf('/') + 1).replaceAll("[^A-Za-z0-9._\\-\\u4e00-\\u9fa5]", "_");
    }

    private String extension(String name) {
        int index = name.lastIndexOf('.');
        return index < 0 ? "" : name.substring(index + 1).toLowerCase(Locale.ROOT);
    }

    private String message(Exception ex) {
        return ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
    }

    private boolean asBoolean(Object value) {
        return value instanceof Boolean b ? b : value instanceof Number n && n.intValue() != 0;
    }
}
