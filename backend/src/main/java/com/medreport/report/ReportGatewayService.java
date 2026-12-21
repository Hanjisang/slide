package com.medreport.report;

import com.medreport.common.BizException;
import com.medreport.file.FileAssetService;
import com.medreport.report.ReportModels.ExportResult;
import com.medreport.report.ReportModels.ReportContext;
import com.medreport.system.AlertService;
import com.medreport.system.AuditService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;

/** v0.4 workflow facade.  It deliberately uses the existing package builder/exporters/senders. */
@Service
public class ReportGatewayService {
    private final JdbcTemplate jdbc; private final ReportPackageBuilder builder; private final List<ReportExporter> exporters;
    private final FileAssetService files; private final AuditService audit; private final AlertService alerts; private final ReportService legacy;
    private final TransactionTemplate transactions;
    @org.springframework.beans.factory.annotation.Value("${app.report-dir}")
    private String reportDirectory;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.core.env.Environment environment;
    public ReportGatewayService(JdbcTemplate jdbc, ReportPackageBuilder builder, List<ReportExporter> exporters, FileAssetService files,
                                AuditService audit, AlertService alerts, ReportService legacy, TransactionTemplate transactions) {
        this.jdbc=jdbc; this.builder=builder; this.exporters=exporters; this.files=files; this.audit=audit; this.alerts=alerts; this.legacy=legacy;
        this.transactions=transactions;
    }

    public List<Map<String,Object>> specs(){return jdbc.queryForList("SELECT * FROM report_spec ORDER BY spec_code,version");}
    public Map<String,Object> spec(long id){return one("SELECT * FROM report_spec WHERE id=?",id,"上报规范不存在");}
    @Transactional public long saveSpec(Map<String,Object> b, Long id){
        String code=req(b,"specCode"), version=req(b,"version"), name=req(b,"specName");
        String structure = Objects.toString(b.get("fileStructure"), "ENVELOPE");
        String compression = Objects.toString(b.get("compressionType"), "NONE");
        if (!Set.of("ENVELOPE","RECORDS").contains(structure) || !Set.of("NONE","ZIP").contains(compression)) {
            throw new BizException("Unsupported report structure or compression");
        }
        if ("RECORDS".equals(structure) && ("PATHOLOGY_PACKAGE".equals(b.get("businessType"))
                || !Set.of("JSON","ZIP").contains(b.getOrDefault("fileFormat","JSON")))) {
            throw new BizException("RECORDS requires JSON output");
        }
        int demo=bool(b.getOrDefault("demo",false))?1:0;
        if (demo == 1 && !demoAllowed()) throw new BizException("正式环境不能启用演示规范");
        if(id==null){jdbc.update("INSERT INTO report_spec(spec_code,spec_name,authority_name,region_code,business_type,version,effective_from,effective_to,file_format,encoding,compression_type,file_structure,file_naming_rule,transport_mode,default_frequency,demo,enabled) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",code,name,b.get("authorityName"),b.get("regionCode"),b.getOrDefault("businessType","PATHOLOGY"),version,b.get("effectiveFrom"),b.get("effectiveTo"),b.getOrDefault("fileFormat","JSON"),b.getOrDefault("encoding","UTF-8"),compression,structure,b.get("fileNamingRule"),b.getOrDefault("transportMode","HTTP"),b.get("defaultFrequency"),demo,bool(b.getOrDefault("enabled",true))?1:0); return jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class);}
        jdbc.update("UPDATE report_spec SET spec_code=?,spec_name=?,authority_name=?,region_code=?,business_type=?,version=?,effective_from=?,effective_to=?,file_format=?,encoding=?,compression_type=?,file_structure=?,file_naming_rule=?,transport_mode=?,default_frequency=?,demo=?,enabled=? WHERE id=?",code,name,b.get("authorityName"),b.get("regionCode"),b.getOrDefault("businessType","PATHOLOGY"),version,b.get("effectiveFrom"),b.get("effectiveTo"),b.getOrDefault("fileFormat","JSON"),b.getOrDefault("encoding","UTF-8"),compression,structure,b.get("fileNamingRule"),b.getOrDefault("transportMode","HTTP"),b.get("defaultFrequency"),demo,bool(b.getOrDefault("enabled",true))?1:0,id); return id;
    }
    public List<Map<String,Object>> fields(long specId){return jdbc.queryForList("SELECT * FROM report_spec_field WHERE spec_id=? ORDER BY sort_order,id",specId);}
    @Transactional
    public void updateField(long specId, long fieldId, Map<String, Object> body) {
        Object[] values = fieldValues(specId, body);
        if (jdbc.update("""
                UPDATE report_spec_field SET dataset_code=?,field_code=?,field_name=?,source_expression=?,data_type=?,
                    required=?,max_length=?,dictionary_type=?,format_pattern=?,transform_type=?,default_value=?,sort_order=?,enabled=?
                WHERE spec_id=? AND id=?
                """, java.util.stream.Stream.concat(Arrays.stream(values), java.util.stream.Stream.of(specId, fieldId)).toArray()) == 0) {
            throw new BizException("字段不存在或不属于指定规范");
        }
    }

    @Transactional
    public long saveField(long specId, Map<String,Object> body) {
        Object[] values = fieldValues(specId, body);
        jdbc.update("""
                INSERT INTO report_spec_field(dataset_code,field_code,field_name,source_expression,data_type,required,
                    max_length,dictionary_type,format_pattern,transform_type,default_value,sort_order,enabled,spec_id)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, java.util.stream.Stream.concat(Arrays.stream(values), java.util.stream.Stream.of(specId)).toArray());
        return jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class);
    }

    private Object[] fieldValues(long specId, Map<String,Object> body) {
        String businessType = String.valueOf(spec(specId).get("business_type"));
        String dataset = Objects.toString(body.get("datasetCode"), businessType);
        if (!businessType.equals(dataset) || "PATHOLOGY_PACKAGE".equals(dataset)) throw new BizException("字段数据集与上报规范不匹配");
        String code = req(body, "fieldCode"), source = Objects.toString(body.get("sourceExpression"), code);
        if (!code.matches("[A-Za-z][A-Za-z0-9_]{0,63}") || !source.matches("[a-z][a-z0-9_]*")) throw new BizException("字段编码或来源字段无效");
        String type = Objects.toString(body.get("dataType"), "STRING");
        String transform = Objects.toString(body.get("transformType"), "NONE");
        if (!Set.of("STRING","INTEGER","NUMBER","DECIMAL","DATE","DATETIME").contains(type)
                || !Set.of("","NONE","TRIM","UPPERCASE","LOWERCASE").contains(transform)) throw new BizException("字段类型或转换方式无效");
        Object max = body.get("maxLength");
        if (max != null && (!(max instanceof Number number) || number.intValue() <= 0)) throw new BizException("最大长度必须为正整数");
        return new Object[] {dataset,code,req(body,"fieldName"),source,type,bool(body.get("required")),max,
                body.get("dictionaryType"),body.get("formatPattern"),transform,body.get("defaultValue"),
                body.getOrDefault("sortOrder",0),bool(body.getOrDefault("enabled",true))};
    }

    @Transactional public long createJob(Map<String,Object> b, String trigger, boolean canSend, String actor){
        String mode = Objects.toString(b.get("executionMode"), "");
        boolean only = "GENERATE_ONLY".equals(mode);
        if (!only && !"GENERATE_AND_SEND".equals(mode)) throw new BizException("必须明确选择任务执行模式");
        if (!only && !canSend) throw new BizException(403, "创建自动发送任务需要上报发送权限");
        long specId=num(b.get("specId")); Map<String,Object> spec=spec(specId); Long planId=b.get("planId") instanceof Number n?n.longValue():null;
        LocalDateTime scheduled=b.get("scheduledAt") instanceof String s?LocalDateTime.parse(s):LocalDateTime.now(); int priority=Math.max(1,Math.min(9,((Number)b.getOrDefault("priority",5)).intValue()));
        String no="RJ"+UUID.randomUUID().toString().replace("-","");
        if ("MANUAL".equals(trigger) && (planId != null || !(b.get("caseIds") instanceof List<?> selection)
                || selection.isEmpty() || selection.stream().anyMatch(id -> !(id instanceof Number n) || n.longValue() <= 0))) {
            throw new BizException("请选择待上报记录");
        }
        var snapshot = snapshot(specId, spec);
        if(planId!=null) {
            var plan=jdbc.queryForMap("SELECT name,period_type FROM report_plan WHERE id=?",planId);
            snapshot.spec().put("task_name",plan.get("name"));
            snapshot.spec().put("period_type",plan.get("period_type"));
        } else {
            snapshot.spec().put("task_name",spec.get("spec_name"));
            snapshot.spec().put("source_scope","");
        }
        String sendSlot = !only && planId != null ? planId + "|" +
                scheduled.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")) : null;
        String generationKey = null;
        if (only && planId != null && b.get("periodEnd") != null && b.get("periodStart") != null) {
            jdbc.queryForObject("SELECT id FROM report_plan WHERE id=? FOR UPDATE", Long.class, planId);
            generationKey = generationKey(planId, specId, String.valueOf(spec.get("version")),
                    b.get("periodStart"), b.get("periodEnd"));
            var previous = jdbc.queryForList("""
                    SELECT id FROM report_job
                    WHERE generation_key=? OR (generation_key IS NULL AND plan_id=? AND spec_id=?
                      AND execution_mode='GENERATE_ONLY' AND period_start=? AND period_end=?
                      AND JSON_UNQUOTE(JSON_EXTRACT(spec_snapshot,'$.spec.version'))=?)
                    ORDER BY generation_revision DESC,id DESC LIMIT 1 FOR UPDATE
                    """, Long.class, generationKey, planId, specId, b.get("periodStart"), b.get("periodEnd"),
                    String.valueOf(spec.get("version")));
            if (!previous.isEmpty()) {
                long existing = previous.getFirst();
                jdbc.update("UPDATE report_job SET generation_key=? WHERE id=? AND generation_key IS NULL",generationKey,existing);
                return existing;
            }
        }
        try { jdbc.update("INSERT INTO report_job(job_no,plan_id,spec_id,trigger_type,scheduled_at,priority,execution_mode,period_start,period_end,send_authorized,spec_snapshot,send_operator,created_by,triggered_by,execution_kind,generation_key,send_slot_key,status) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?, 'WAITING')",
                no,planId,specId,trigger,scheduled,priority,mode,b.get("periodStart"),b.get("periodEnd"),!only,snapshot.encode(), actor,actor,actor,"MANUAL".equals(trigger) ? "MANUAL_QUEUE" : ("SYSTEM".equals(actor) ? "SCHEDULED" : "MANUAL_PLAN"),generationKey,sendSlot); }
        catch(org.springframework.dao.DuplicateKeyException e){
            if(sendSlot!=null) return jdbc.queryForObject("SELECT id FROM report_job WHERE send_slot_key=? FOR UPDATE",Long.class,sendSlot);
            throw e;
        }
        long id=jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class); Object ids=b.get("caseIds");
        if(ids instanceof List<?> list) for(Object x:list) if(x instanceof Number n) jdbc.update("INSERT IGNORE INTO report_job_item(job_id,business_type,business_id,snapshot_version) VALUES (?,?,?,?)",id,spec.get("business_type"),n.longValue(),UUID.randomUUID().toString());
        audit.log(actor,"创建上报任务","数据上报",id,"SUCCESS",mode);
        ReportEvents.add(jdbc,id,null,"QUEUE","WAITING","","已创建任务",0,actor);
        return id;
    }
    private String generationKey(long planId, long specId, String version, Object start, Object end) {
        try {
            var value = planId + "|" + specId + "|" + version + "|" + start + "|" + end;
            return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    @Transactional
    public long regenerate(long id, String reason, String actor) {
        if (reason == null || reason.isBlank() || reason.length() > 500) throw new BizException("请填写重新生成原因");
        var original = one("SELECT * FROM report_job WHERE id=? FOR UPDATE", id, "任务不存在");
        if (!"GENERATE_ONLY".equals(original.get("execution_mode"))
                || !Set.of("GENERATED","FAILED","BLOCKED").contains(original.get("status"))
                || original.get("spec_snapshot") == null || original.get("generation_key") == null) {
            throw new BizException("当前任务不可重新生成");
        }
        String key = String.valueOf(original.get("generation_key"));
        var latest = jdbc.queryForList("SELECT id,generation_revision,status FROM report_job WHERE generation_key=? ORDER BY generation_revision DESC LIMIT 1 FOR UPDATE", key).getFirst();
        if (((Number)latest.get("id")).longValue() != id) throw new BizException("请从最新版本重新生成");
        int revision = ((Number)latest.get("generation_revision")).intValue() + 1;
        jdbc.update("""
                INSERT INTO report_job(job_no,spec_id,trigger_type,scheduled_at,priority,execution_mode,period_start,period_end,
                    send_authorized,spec_snapshot,send_operator,created_by,triggered_by,execution_kind,generation_key,generation_revision,regeneration_reason,status)
                VALUES (?,?,'REGENERATE',NOW(),?,'GENERATE_ONLY',?,?,0,?,'SYSTEM',?,?,'MANUAL_REGENERATION',?,?,?,'WAITING')
                """, "RJ"+UUID.randomUUID().toString().replace("-",""), original.get("spec_id"), original.get("priority"),
                original.get("period_start"),original.get("period_end"),original.get("spec_snapshot"),actor,actor,key,revision,reason.trim());
        long created = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        audit.log(actor,"重新生成报表","数据上报",created,"SUCCESS","原任务 " + id + "，版本 " + revision + "，" + reason.trim());
        return created;
    }

    public List<Map<String,Object>> jobs(){return jdbc.queryForList("SELECT * FROM report_job ORDER BY priority DESC,scheduled_at ASC,id ASC LIMIT 500");}
    public Map<String,Object> job(long id){return one("SELECT * FROM report_job WHERE id=?",id,"上报任务不存在");}
    public List<Map<String,Object>> prechecks(){return jdbc.queryForList("SELECT * FROM report_precheck ORDER BY id DESC LIMIT 300");}
    public List<Map<String,Object>> issues(long id){return jdbc.queryForList("SELECT * FROM report_precheck_issue WHERE precheck_id=? ORDER BY severity DESC,id",id);}

    @Transactional public long precheck(long jobId, String operator){
        Map<String,Object> job=job(jobId);
        if (jdbc.update("UPDATE report_job SET status='PRECHECKING',started_at=COALESCE(started_at,NOW()),attempt_count=attempt_count+1 WHERE id=? AND batch_id IS NULL AND status IN ('WAITING','BLOCKED','FAILED')",jobId) == 0) {
            throw new BizException("任务当前状态不允许预审核");
        }
        long pc=insertPrecheck(jobId,((Number)job.get("spec_id")).longValue(),operator); int total=0,failed=0,warn=0;
        var snapshot=ReportSpecSnapshot.decode(job.get("spec_snapshot"));
        Map<String,Object> spec=snapshot.spec(); List<Long> ids=jdbc.queryForList("SELECT business_id FROM report_job_item WHERE job_id=?",Long.class,jobId);
        List<Map<String,Object>> rules=snapshot.rules();
        try {
            for (Map<String,Object> record : extract(job,snapshot,ids)) {
                total++;
                boolean recordFailed = false;
                try {
                    Map<String,Object> mapped = builder.project(List.of(record), snapshot.fields(), String.valueOf(spec.get("business_type"))).getFirst();
                    for (Map<String,Object> rule : rules) {
                        String field = String.valueOf(rule.get("field_code"));
                        if (rulePasses(rule, value(mapped, field))) continue;
                        String severity = String.valueOf(rule.get("severity"));
                        if ("WARNING".equals(severity)) warn++; else recordFailed = true;
                        issue(pc, spec.get("business_type"), record.get("id"), field, null,
                                String.valueOf(rule.get("error_message")), rule.get("suggestion"), severity);
                    }
                } catch (BizException ex) {
                    recordFailed = true;
                    issue(pc, spec.get("business_type"), record.get("id"), "MAPPING", null, ex.getMessage(), "检查字段映射和源数据", "ERROR");
                }
                if (recordFailed) failed++;
            }
        } catch (BizException ex) {
            issue(pc,null,null,"SYSTEM",null,ex.getMessage(),"修正数据后重试","ERROR");
            failed++;
        }
        boolean coding=failed>0 && jdbc.queryForObject("SELECT COUNT(*) FROM report_precheck_issue WHERE precheck_id=? AND error_message LIKE '%编码转换%'",Integer.class,pc)>0;
        ReportEvents.add(jdbc,jobId,null,"CHECK",failed>0?"BLOCKED":"PASSED",
                failed==0?"":coding?"CODE_MAPPING":"VALIDATION",failed==0?"预审核通过":"预审核未通过，问题数 "+failed,total,operator);
        String status=failed>0?"BLOCKED":"PASSED"; jdbc.update("UPDATE report_precheck SET status=?,total_count=?,passed_count=?,failed_count=?,warning_count=?,finished_at=NOW() WHERE id=?",status,total,Math.max(0,total-failed),failed,warn,pc); jdbc.update("UPDATE report_job SET status=? WHERE id=?",failed>0?"BLOCKED":"READY",jobId); if(failed>0) alerts.emit("REPORT_PRECHECK_BLOCKED","WARNING","REPORT_JOB",jobId,"上报预审核未通过，共"+failed+"项失败"); return pc;
    }
    @Transactional public long rerun(long precheckId,String operator){long jobId=jdbc.queryForObject("SELECT job_id FROM report_precheck WHERE id=?",Long.class,precheckId); return precheck(jobId,operator);}
    @Transactional
    public void overrideIssue(long precheckId,long issueId,Map<String,Object> b,String operator){
        var rows=jdbc.queryForList("SELECT * FROM report_precheck_issue WHERE precheck_id=? AND id=? FOR UPDATE",precheckId,issueId);
        if(rows.isEmpty()) throw new BizException("预审核问题不存在");
        var issue=rows.getFirst();
        jdbc.update("UPDATE report_precheck_issue SET status='IGNORED',handled_by=?,handled_at=NOW() WHERE precheck_id=? AND id=?",operator,precheckId,issueId);
        jdbc.update("""
                INSERT INTO report_data_override(job_id,batch_id,business_type,business_id,dataset_code,field_path,old_value,new_value,reason,operator)
                VALUES ((SELECT job_id FROM report_precheck WHERE id=?),NULL,?,?,?,?,?,?,?,?)
                """,precheckId,issue.get("business_type"),issue.get("business_id"),issue.get("dataset_code"),
                issue.get("field_code"),issue.get("current_value"),b.get("newValue"),b.get("reason"),operator);
    }

    public long generate(long jobId) {
        try {
            return transactions.execute(status -> generateLocked(jobId));
        } catch (RuntimeException ex) {
            markGenerationFailed(jobId, ex, false);
            throw ex;
        }
    }

    private long generateLocked(long jobId) {
        var job = one("SELECT * FROM report_job WHERE id=? FOR UPDATE", jobId, "上报任务不存在");
        if (!"READY".equals(job.get("status")) || job.get("batch_id") != null) throw new BizException("任务尚未通过预审核或已生成");
        var snapshot = ReportSpecSnapshot.decode(job.get("spec_snapshot"));
        var spec = snapshot.spec();
        var ids = jdbc.queryForList("SELECT business_id FROM report_job_item WHERE job_id=?", Long.class, jobId);
        String type = String.valueOf(spec.get("business_type"));
        var records = extract(job, snapshot, ids);
        String format = String.valueOf(spec.get("file_format"));
        String batchNo = "RP" + UUID.randomUUID().toString().replace("-", "");
        ReportExporter exporter = exporters.stream().filter(x -> x.supports(format,type)).findFirst()
                .orElseThrow(() -> new BizException("不支持导出格式"));
        jdbc.update("""
                INSERT INTO report_batch(batch_no,report_type,format,total_count,status,sender_type,endpoint,report_spec_id,report_job_id,precheck_status,delivery_origin)
                VALUES (?,?,?,?,'GENERATING',?,?,?,?,'PASSED',?)
                """, batchNo,type,format,0,generateOnly(job)?"NONE":spec.get("transport_mode"),null,spec.get("id"),jobId,demoAllowed() ? "DEMO" : "PRODUCTION");
        long batchId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        var counts = new int[1];
        Iterable<Map<String,Object>> mapped = () -> java.util.stream.StreamSupport.stream(records.spliterator(), false)
                .map(record -> {
                    var item = builder.project(List.of(record), snapshot.fields(), type).getFirst();
                    verifyRules(snapshot.rules(), List.of(item));
                    jdbc.update("INSERT INTO report_record(batch_id,business_type,business_id,status) VALUES (?,?,?,'PENDING')",
                            batchId,type,record.get("id"));
                    counts[0]++;
                    return item;
                }).iterator();
        ReportContext context = new ReportContext(batchNo, type, mapped, exportOptions(job, spec, batchNo));
        Path exportDirectory = context.exportDirectory(Path.of(reportDirectory)).toAbsolutePath();
        ExportResult exported;
        try {
            exported = exporter.export(context);
            if ("ZIP".equals(spec.get("compression_type")) && !"ZIP".equals(exported.format())) {
                exported = ReportArchive.compress(exported);
            }
        } catch (java.io.IOException | RuntimeException ex) {
            ReportArchive.clean(exportDirectory);
            Throwable cause = ex;
            while (cause != null) {
                if (cause instanceof BizException biz) throw biz;
                cause = cause.getCause();
            }
            throw new BizException("导出文件失败，请检查文件格式、编码及磁盘空间");
        }
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override public void afterCompletion(int status) {
                        if (status == STATUS_ROLLED_BACK) {
                            ReportArchive.clean(exportDirectory);
                        }
                    }
                });
        try { files.registerGenerated(exported.path(),type,batchId,"SYSTEM"); }
        catch(RuntimeException ex) { throw new BizException("存储登记失败"); }
        ReportEvents.add(jdbc,jobId,batchId,"EXPORT","GENERATED","",exported.format()+" / "+exported.size()+" bytes",counts[0],"SYSTEM");
        jdbc.update("UPDATE report_batch SET file_path=?,format=?,total_count=?,status='READY' WHERE id=?",exported.path().toString(),exported.format(),counts[0],batchId);
        jdbc.update("UPDATE report_job SET status=?,batch_id=?,error_message=NULL,finished_at=NOW() WHERE id=?",generateOnly(job)?"GENERATED":"READY",batchId,jobId);
        return batchId;
    }

    private Map<String,Object> exportOptions(Map<String,Object> job, Map<String,Object> spec, String batchNo) {
        String stem = Objects.toString(spec.get("file_naming_rule"), "");
        if (stem.isBlank()) stem = batchNo;
        else {
            stem = stem.replace("{batchNo}", batchNo)
                    .replace("{specCode}", String.valueOf(spec.get("spec_code")))
                    .replace("{version}", String.valueOf(spec.get("version")).replace('.', '_'));
            if (job.get("period_start") != null) {
                stem = stem.replace("{periodStart}", dateTime(job.get("period_start")).toLocalDate().toString())
                        .replace("{periodEnd}", dateTime(job.get("period_end")).toLocalDate().toString());
            }
        }
        if (!stem.matches("[A-Za-z0-9_-]{1,180}")) throw new BizException("文件命名规则含不支持的字符或变量");
        String encoding = Objects.toString(spec.get("encoding"), "UTF-8");
        if (!List.of("UTF-8","GB18030").contains(encoding)) throw new BizException("不支持的文件编码");
        return Map.of("encoding",encoding,"fileStem",stem,"isolated",true,
                "fileStructure", Objects.toString(spec.get("file_structure"), "ENVELOPE"));
    }
    public ReportModels.SendResult send(long jobId, String operator) {
        var task = job(jobId);
        if (generateOnly(task)) throw new BizException("仅生成任务不能发送");
        if (!(task.get("batch_id") instanceof Number batchId) || !Set.of("READY","FAILED").contains(task.get("status"))) {
            throw new BizException("任务未准备好");
        }
        return legacy.send(batchId.longValue(), operator);
    }
    @Scheduled(fixedDelay=30000,initialDelay=15000)
    public void runQueue() {
        jdbc.update("""
                UPDATE report_job j JOIN report_batch b ON b.id=j.batch_id
                SET j.status=b.status,j.result_message=b.last_error,j.finished_at=NOW()
                WHERE j.execution_mode='GENERATE_AND_SEND' AND j.send_authorized=1
                  AND j.status IN ('READY','FAILED','DELIVERY_UNKNOWN') AND j.status<>b.status AND b.status IN ('SUCCESS','FAILED','DELIVERY_UNKNOWN')
                """);
        var rows = jdbc.queryForList("""
                SELECT * FROM report_job WHERE scheduled_at<=NOW()
                  AND (status='WAITING' OR (status='READY' AND batch_id IS NULL AND (execution_mode='GENERATE_ONLY' OR send_authorized=1)))
                ORDER BY priority DESC,scheduled_at ASC,id ASC LIMIT 10
                """);
        for (var row : rows) {
            long id = ((Number) row.get("id")).longValue();
            try {
                transactions.execute(status -> {
                    var current = one("SELECT * FROM report_job WHERE id=? FOR UPDATE", id, "上报任务不存在");
                    if ("WAITING".equals(current.get("status"))) precheck(id, "SYSTEM");
                    else if (!"READY".equals(current.get("status")) || current.get("batch_id") != null) return false;
                    if (!"READY".equals(job(id).get("status"))) return false;
                    generateLocked(id);
                    return true;
                });
            } catch (Exception ex) {
                markGenerationFailed(id, ex, true);
            }
        }
        var outstanding = jdbc.queryForList("""
                SELECT b.id,j.triggered_by FROM report_job j JOIN report_batch b ON b.id=j.batch_id
                WHERE j.execution_mode='GENERATE_AND_SEND' AND j.send_authorized=1
                  AND j.status='READY' AND b.status='READY' AND b.sender_type<>'NONE'
                """ + (demoAllowed() ? "" : " AND b.delivery_origin='PRODUCTION' ") + """
                ORDER BY j.priority DESC,j.id LIMIT 10
                """);
        for (var batch : outstanding) {
            try {
                legacy.send(((Number) batch.get("id")).longValue(), "SYSTEM");
            } catch (Exception ex) {
                org.slf4j.LoggerFactory.getLogger(ReportGatewayService.class).warn("Could not send pending batch {}", batch.get("id"), ex);
            }
        }
    }

    private void markGenerationFailed(long id, Exception exception, boolean includeWaiting) {
        transactions.executeWithoutResult(tx -> {
        int changed=jdbc.update("""
                UPDATE report_job SET status='FAILED',error_message=?,finished_at=NOW()
                WHERE id=? AND batch_id IS NULL AND (status='READY' OR (? AND status='WAITING'))
                """, exception instanceof BizException ? exception.getMessage() : "任务执行失败，请检查任务配置与日志",
                id, includeWaiting);
        if(changed==1) ReportEvents.add(jdbc,id,null,"EXPORT","FAILED",
                "存储登记失败".equals(exception.getMessage())?"STORAGE":"EXPORT","生成失败，请检查字段配置与存储",0,"SYSTEM");
        });
    }

    private long insertPrecheck(long job,long spec,String op){jdbc.update("INSERT INTO report_precheck(job_id,spec_id,status,started_at,operator) VALUES (?,?,'RUNNING',NOW(),?)",job,spec,op); return jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class);}
    private void issue(long pc,Object bt,Object bid,String field,Object val,String msg,Object suggestion,String sev){jdbc.update("INSERT INTO report_precheck_issue(precheck_id,business_type,business_id,field_code,current_value,error_message,suggestion,severity) VALUES (?,?,?,?,?,?,?,?)",pc,bt,bid,field,val==null?null:String.valueOf(val),msg,suggestion,sev);}
    private boolean generateOnly(Map<String,Object> job) {
        return !"GENERATE_AND_SEND".equals(job.get("execution_mode")) || !bool(job.get("send_authorized"));
    }

    private Iterable<Map<String,Object>> extract(Map<String,Object> job, ReportSpecSnapshot snapshot, List<Long> ids) {
        var spec = snapshot.spec();
        String type = String.valueOf(spec.get("business_type"));
        if (bool(spec.get("demo")) && !demoAllowed()) throw new BizException("演示规范仅可在演示环境使用");
        if (!bool(spec.get("enabled"))) throw new BizException("上报规范已停用");
        var effectiveDate = dateTime(job.get("scheduled_at")).toLocalDate();
        var start = spec.get("effective_from");
        var end = spec.get("effective_to");
        if ((start != null && effectiveDate.isBefore(java.time.LocalDate.parse(start.toString())))
                || (end != null && effectiveDate.isAfter(java.time.LocalDate.parse(end.toString())))) {
            throw new BizException("计划时间不在规范生效范围内");
        }
        if ("PATHOLOGY_PACKAGE".equals(type)) {
            if (ids.isEmpty() || !"ZIP".equals(spec.get("file_format"))) {
                throw new BizException("病理上报包必须明确选择病例并使用 ZIP 固定结构");
            }
            return builder.build(type, ids);
        }
        if (snapshot.fields().isEmpty()) {
            throw new BizException("规范未配置启用的上报字段");
        }
        if ("MANUAL".equals(job.get("trigger_type"))) {
            if (ids.isEmpty() || !Set.of("PATIENT","PATHOLOGY").contains(type)) {
                throw new BizException("手动任务必须明确选择该规范支持的病例范围");
            }
            return builder.build(type, ids);
        }
        return builder.buildPeriod(type, dateTime(job.get("period_start")), dateTime(job.get("period_end")),Objects.toString(spec.get("source_scope"),""));
    }


    private boolean demoAllowed() {
        return environment != null && environment.acceptsProfiles(org.springframework.core.env.Profiles.of("demo"));
    }

    private LocalDateTime dateTime(Object value) {
        if (value instanceof LocalDateTime dateTime) return dateTime;
        if (value instanceof java.sql.Timestamp timestamp) return timestamp.toLocalDateTime();
        throw new BizException("缺少统计周期");
    }

    private ReportSpecSnapshot snapshot(long specId, Map<String,Object> spec) {
        var normalized = new LinkedHashMap<>(spec);
        normalized.put("source_scope",jdbc.queryForObject("SELECT COALESCE((SELECT source_code FROM report_scope WHERE spec_id=?),'')",String.class,specId));
        for (String key : List.of("effective_from","effective_to")) {
            if (normalized.get(key) != null) normalized.put(key, normalized.get(key).toString());
        }
        normalized.remove("created_at");
        normalized.remove("updated_at");
        var snapshotFields = new ArrayList<Map<String,Object>>();
        for (var original : fields(specId)) {
            if (!bool(original.get("enabled"))) continue;
            var field = new LinkedHashMap<>(original);
            field.remove("created_at");
            field.remove("updated_at");
            String dictionary = Objects.toString(field.get("dictionary_type"), "");
            if (!dictionary.isBlank() && !dictionary.contains(",")) {
                var mappings = new LinkedHashMap<String,String>();
                for (var row : jdbc.queryForList("""
                        SELECT i.source_value,i.target_value FROM dictionary_item i JOIN dictionary d ON d.id=i.dictionary_id
                        WHERE d.dict_type=? AND d.enabled=1 AND i.enabled=1
                        """, dictionary)) {
                    if (mappings.putIfAbsent(String.valueOf(row.get("source_value")), String.valueOf(row.get("target_value"))) != null) {
                        throw new BizException("规范字典含重复源值");
                    }
                }
                field.put("dictionary_snapshot", mappings);
            }
            snapshotFields.add(field);
        }
        var snapshotRules = rules(specId).stream().map(rule -> {
            Map<String,Object> copy = new LinkedHashMap<>(rule);
            copy.remove("created_at");
            copy.remove("updated_at");
            return copy;
        }).toList();
        return new ReportSpecSnapshot(normalized, snapshotFields, snapshotRules);
    }

    private List<Map<String,Object>> rules(Object specId) {
        return jdbc.queryForList("SELECT * FROM report_precheck_rule WHERE spec_id=? AND enabled=1", specId);
    }

    private void verifyRules(List<Map<String,Object>> rules, List<Map<String,Object>> records) {
        for (var rule : rules) {
            if ("WARNING".equals(rule.get("severity"))) continue;
            String field = String.valueOf(rule.get("field_code"));
            for (var record : records) {
                if (!rulePasses(rule, value(record, field))) throw new BizException("生成前校验未通过，字段 " + field);
            }
        }
    }

    private boolean rulePasses(Map<String,Object> rule, Object value) {
        try {
            return satisfies(String.valueOf(rule.get("rule_type")), value, rule.get("rule_config"));
        } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
            return false;
        }
    }

    private Object value(Map<String,Object> r,String field){
        if(r.containsKey(field)) return r.get(field);
        return r.get(field.toLowerCase(Locale.ROOT));
    }
    private boolean satisfies(String t,Object v,Object cfg){String s=v==null?"":String.valueOf(v); return switch(t){case "REQUIRED","NOT_NULL"->!s.isBlank();case "REGEX"->s.matches(String.valueOf(cfg));case "ENUM","DICTIONARY"->Arrays.asList(String.valueOf(cfg).split(",")).contains(s);case "LENGTH"->cfg==null||s.length()<=Integer.parseInt(String.valueOf(cfg));case "RANGE"->{String[] p=String.valueOf(cfg).split(",");double n=Double.parseDouble(s);yield n>=Double.parseDouble(p[0])&&n<=Double.parseDouble(p[1]);}default->false;};}
    private Map<String,Object> one(String sql,Object p,String msg){List<Map<String,Object>> r=jdbc.queryForList(sql,p);if(r.isEmpty())throw new BizException(msg);return r.getFirst();}
    private String req(Map<String,Object>b,String k){Object v=b.get(k);if(v==null||String.valueOf(v).isBlank())throw new BizException(k+"不能为空");return String.valueOf(v);}
    private long num(Object v){if(!(v instanceof Number n))throw new BizException("specId不能为空");return n.longValue();}
    private boolean bool(Object v){return v instanceof Boolean b?b:v instanceof Number n?n.intValue()!=0:Boolean.parseBoolean(String.valueOf(v));}
}
