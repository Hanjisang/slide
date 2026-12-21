package com.medreport.report;

import com.medreport.common.BizException;
import com.medreport.file.FileAssetService;
import com.medreport.report.ReportModels.*;
import com.medreport.system.AlertService;
import com.medreport.system.AuditService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

@Service
public class ReportService {
    private final JdbcTemplate jdbc;
    private final List<ReportExporter> exporters;
    private final List<ReportSender> senders;
    private final AuditService audit;
    private final ReportPackageBuilder packageBuilder;
    private final FileAssetService files;
    private final AlertService alerts;
    private final String executorInstance = UUID.randomUUID().toString();
    private final String defaultEndpoint;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.transaction.support.TransactionTemplate transactions;
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.core.env.Environment environment;
    @org.springframework.beans.factory.annotation.Autowired
    private DeliveryOrigin deliveryOrigin;
    @org.springframework.beans.factory.annotation.Autowired
    private com.medreport.security.CredentialChecks credentialChecks;

    public ReportService(JdbcTemplate jdbc, List<ReportExporter> exporters, List<ReportSender> senders, AuditService audit,
                         ReportPackageBuilder packageBuilder, FileAssetService files, AlertService alerts,
                         @Value("${app.report-url}") String defaultEndpoint) {
        this.jdbc = jdbc;
        this.exporters = exporters;
        this.senders = senders;
        this.audit = audit;
        this.packageBuilder = packageBuilder;
        this.files = files;
        this.alerts = alerts;
        this.defaultEndpoint = defaultEndpoint;
    }

    @Transactional(noRollbackFor=BizException.class)
    public long generate(String reportType, String format, String senderType, String endpoint) {
        return generate(reportType,format,senderType,endpoint,List.of(),null);
    }

    @Transactional(noRollbackFor=BizException.class)
    public long generate(String reportType,String format,String senderType,String endpoint,List<Long> selectedIds,Long templateId) {
        return generateBatch(reportType,format,senderType,endpoint,selectedIds,templateId,
                "RP" + UUID.randomUUID().toString().replace("-", ""));
    }

    @Transactional
    public long generateScheduled(long templateId, long planId, LocalDateTime slot) {
        jdbc.queryForObject("SELECT id FROM report_plan WHERE id=? FOR UPDATE", Long.class, planId);
        String batchNo = "PLAN-" + planId + "-" + slot.format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        var previous = jdbc.queryForList("SELECT id FROM report_batch WHERE batch_no=?", Long.class, batchNo);
        if (!previous.isEmpty()) return previous.getFirst();
        return generateBatch(null,null,null,null,List.of(),templateId,batchNo);
    }

    private long generateBatch(String reportType,String format,String senderType,String endpoint,List<Long> selectedIds,
                               Long templateId,String batchNo) {
        Map<String,Object> template=templateId==null?Map.of():template(templateId);
        String type=upper(template.getOrDefault("report_type",reportType==null?"PATIENT":reportType));
        String exportFormat=upper(template.getOrDefault("format",format==null?"JSON":format));
        String sendType=upper(template.getOrDefault("sender_type",senderType==null?"HTTP":senderType));
        String sendEndpoint=template.isEmpty()?endpoint:(template.get("endpoint")==null?endpoint:String.valueOf(template.get("endpoint")));
        if(bool(template.get("include_slide"))&&"PATHOLOGY".equals(type))type="PATHOLOGY_PACKAGE";
        List<Map<String,Object>> records=packageBuilder.build(type,selectedIds);
        jdbc.update("""
                INSERT INTO report_batch(batch_no,template_id,report_type,format,total_count,status,sender_type,endpoint,delivery_origin)
                VALUES (?,?,?,?,?,?,?,?,?)
                """,batchNo,templateId,type,exportFormat,records.size(),"GENERATING",sendType,sendEndpoint,deliveryOrigin.newBatchOrigin());
        long batchId = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        for (Map<String, Object> record : records) {
            jdbc.update("INSERT INTO report_record(batch_id,business_type,business_id,status) VALUES (?,?,?,'PENDING')", batchId, type, record.get("id"));
        }
        String finalType=type;
        ReportExporter exporter=exporters.stream().filter(item->item.supports(exportFormat,finalType)).findFirst()
                .orElseThrow(()->new BizException("不支持的导出格式: "+exportFormat+" / "+finalType));
        try {
            ExportResult result=exporter.export(new ReportContext(batchNo,type,records,Map.of("templateId",templateId==null?0:templateId)));
            files.registerGenerated(result.path(),type,batchId,"SYSTEM");
            jdbc.update("UPDATE report_batch SET file_path=?,status='READY' WHERE id=?", result.path().toString(), batchId);
            audit.log("SYSTEM","生成上报","数据上报",batchId,"SUCCESS",exportFormat+", "+records.size()+" 条");
            return batchId;
        } catch (Exception ex) {
            jdbc.update("UPDATE report_batch SET status='FAILED',last_error=? WHERE id=?", ex.getMessage(), batchId);
            throw new BizException(ex.getMessage());
        }
    }

    public SendResult send(long batchId, String operator) {
        Map<String, Object> batch = find(batchId);
        if ("NONE".equals(batch.get("sender_type"))) throw new BizException("仅生成文件的批次不能发送");
        if (batch.get("report_job_id") != null && jdbc.queryForObject("""
                SELECT COUNT(*) FROM report_job WHERE id=? AND execution_mode='GENERATE_AND_SEND' AND send_authorized=1
                """, Integer.class, batch.get("report_job_id")) != 1) {
            throw new BizException(403, "上报任务无有效发送授权");
        }
        deliveryOrigin.requireProductionOrigin(batchId);
        String status = String.valueOf(batch.get("status"));
        if (!Set.of("READY", "FAILED").contains(status)) throw new BizException("当前批次状态不允许上报");
        if (batch.get("report_job_id") != null && !"PASSED".equals(String.valueOf(batch.get("precheck_status")))) {
            throw new BizException("当前批次预审核未通过，禁止上报");
        }
        String senderType = String.valueOf(batch.get("sender_type"));
        ReportSender sender = senders.stream().filter(item -> item.supports(senderType)).findFirst().orElseThrow(() -> new BizException("不支持的发送方式: " + senderType));
        String configuredEndpoint = batch.get("endpoint") == null ? null : String.valueOf(batch.get("endpoint"));
        String endpoint = configuredEndpoint == null || configuredEndpoint.isBlank()
                ? ("HTTP".equalsIgnoreCase(senderType) ? defaultEndpoint : null)
                : configuredEndpoint;
        if (Set.of("HTTP","HTTP_RESUMABLE").contains(senderType)) {
            if (endpoint == null || endpoint.isBlank()) throw new BizException("未配置上报接收地址");
            try {
                var uri = java.net.URI.create(endpoint);
                if (environment != null && !environment.acceptsProfiles(org.springframework.core.env.Profiles.of("demo"))
                        && uri.getPath() != null && (uri.getPath().startsWith("/api/mock-report") || uri.getPath().startsWith("/api/mock-resumable"))) {
                    throw new IllegalArgumentException();
                }
                if (!Set.of("http","https").contains(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null) {
                    throw new IllegalArgumentException();
                }
            } catch (IllegalArgumentException ex) {
                throw new BizException("上报接收地址无效");
            }
        }
        credentialChecks.requireUsableEndpoint(endpoint);
        try (SendFile original = materialize(batchId, batch)) {
            Path filePath = original.path();
            if ("FILE".equals(senderType) && (endpoint == null || endpoint.isBlank()) && batch.get("file_path") instanceof String path) {
                endpoint = Path.of(path).toAbsolutePath().getParent().resolve("outbox").toString();
            }
            String execution = UUID.randomUUID().toString();
            int claimed = transactions.execute(tx -> {
                int count=claim(batchId,status,batch.get("retry_count"),execution,executorInstance);
                if(count==1) ReportEvents.add(jdbc,batch.get("report_job_id"),batchId,"SEND","REPORTING","","开始发送 "+execution,batch.get("total_count"),operator);
                return count;
            });
            if (claimed == 0) throw new BizException("批次已由其他执行器领取");
            SendResult delivered;
            try {
                delivered = sender.send(new ReportPackage(batchId, filePath, endpoint, senderType));
            } catch (RuntimeException failure) {
                delivered = SendResult.unknown("发送过程异常，需核对接收结果");
            }
            var result = new SendResult(delivered.success(), Objects.toString(delivered.message(), "发送方未返回详情"), delivered.delivery());
            try {
                transactions.executeWithoutResult(tx -> finish(batch, batchId, execution, operator, result));
            } catch (RuntimeException failure) {
                return SendResult.unknown("结果落库未确认，批次保持隔离并须核对接收结果");
            }
            return result;
        }
    }

    private int claim(long id, String status, Object retries, String execution, String executor) {
        return jdbc.update("""
                UPDATE report_batch SET status='REPORTING',next_retry_time=NULL,send_execution_id=?,send_executor=?
                WHERE id=? AND status=? AND retry_count=? AND send_execution_id IS NULL
                """, execution,executor,id,status,retries);
    }

    private void finish(Map<String,Object> batch, long id, String execution, String operator, SendResult result) {
        String status = switch (result.delivery()) {
            case SUCCESS -> "SUCCESS";
            case FAILED -> "FAILED";
            case UNKNOWN -> "DELIVERY_UNKNOWN";
        };
        int retries = ((Number)batch.get("retry_count")).intValue();
        if (result.delivery() == Delivery.FAILED) retries++;
        LocalDateTime next = null;
        if (result.delivery() == Delivery.FAILED && "HTTP_RESUMABLE".equals(batch.get("sender_type")) && retries < 4) {
            next = LocalDateTime.now().plusMinutes(switch (retries) {case 1 -> 1; case 2 -> 5; default -> 30;});
        }
        String message = result.message().substring(0, Math.min(result.message().length(), 1000));
        String error = result.success() ? null : message;
        int changed = jdbc.update("""
                UPDATE report_batch SET status=?,retry_count=?,next_retry_time=?,last_error=?,send_execution_id=NULL,
                    success_count=IF(?='SUCCESS',total_count,0),failed_count=IF(?='FAILED',total_count,0),
                    reported_at=IF(?='SUCCESS',NOW(),reported_at)
                WHERE id=? AND status='REPORTING' AND send_execution_id=?
                """, status,retries,next,error,status,status,status,id,execution);
        if (changed != 1) throw new IllegalStateException("Delivery execution ownership changed");
        jdbc.update("UPDATE report_record SET status=?,error_message=? WHERE batch_id=?", status,error,id);
        if (batch.get("report_job_id") != null) {
            int jobs = jdbc.update("""
                    UPDATE report_job SET status=?,finished_at=NOW(),result_message=?
                    WHERE id=? AND batch_id=? AND send_authorized=1
                    """, status,message,batch.get("report_job_id"),id);
            if (jobs != 1) throw new IllegalStateException("Authorized report job missing while committing delivery result");
        }
        String code=switch(result.delivery()) {
            case SUCCESS -> "";
            case FAILED -> "FILE".equals(batch.get("sender_type"))?"STORAGE":"REJECTED";
            case UNKNOWN -> message.contains("通信中断")?"NETWORK":"UNCONFIRMED";
        };
        ReportEvents.add(jdbc,batch.get("report_job_id"),id,"SEND",status,code,
                "HTTP".equals(batch.get("sender_type"))?message:"传输结果 "+status,batch.get("total_count"),operator);
        audit.log(operator, "SYSTEM".equals(operator) ? "自动上报" : "人工上报", "数据上报", id, result.delivery().name(),
                "执行 " + execution + "，" + message.substring(0, Math.min(message.length(), 900)));
        if (result.delivery() == Delivery.FAILED && alerts != null) {
            alerts.emit("REPORT_FAILED",retries>=4?"CRITICAL":"WARNING","REPORT",id,"上报失败（第 "+retries+" 次）");
        }
    }

    SendFile materialize(long batchId) {
        return materialize(batchId, find(batchId));
    }

    private SendFile materialize(long batchId, Map<String,Object> batch) {
        var assets = jdbc.queryForList("""
                SELECT a.id,a.file_name,a.deleted,v.file_size,v.md5 FROM file_asset a
                LEFT JOIN file_version v ON v.file_id=a.id AND v.version_no=1
                WHERE a.file_type='REPORT' AND a.business_id=? AND a.business_type=?
                ORDER BY a.id LIMIT 1
                """, batchId, batch.get("report_type"));
        if (assets.isEmpty()) {
            throw new BizException(404, "历史批次原件未登记，请离线核验并登记原始副本");
        }
        var asset = assets.getFirst();
        if (bool(asset.get("deleted")) || asset.get("md5") == null || asset.get("file_size") == null) {
            throw new BizException("原始上报文件版本缺失，不能以其他版本替代");
        }
        Path directory = null;
        try {
            var source = files.downloadVersion(((Number) asset.get("id")).longValue(), 1);
            try (var input = source.input()) {
                directory = java.nio.file.Files.createTempDirectory("medreport-send-");
                String name = String.valueOf(asset.get("file_name"));
                if (!name.matches("[A-Za-z0-9_\\p{IsHan}.-]+") || ".".equals(name) || "..".equals(name)) {
                    throw new BizException("历史批次文件名不合法");
                }
                Path path = directory.resolve(name);
                var md5 = java.security.MessageDigest.getInstance("MD5");
                try (var data = new java.security.DigestInputStream(input, md5)) {
                    long size = java.nio.file.Files.copy(data, path);
                    if (size != ((Number) asset.get("file_size")).longValue()
                            || !HexFormat.of().formatHex(md5.digest()).equalsIgnoreCase(String.valueOf(asset.get("md5")))) {
                        throw new BizException("历史报表文件大小或 MD5 不匹配");
                    }
                }
                return new SendFile(path, directory);
            }
        } catch (Exception ex) {
            if (directory != null) ReportArchive.clean(directory);
            throw ex instanceof BizException biz ? biz : new BizException("无法从持久存储恢复原上报文件");
        }
    }

    record SendFile(Path path, Path directory) implements AutoCloseable {
        @Override public void close() {
            if (directory != null) ReportArchive.clean(directory);
        }
    }

    @Scheduled(fixedDelay = 30000, initialDelay = 30000)
    public void retryFailed() {
        List<Map<String, Object>> batches = jdbc.queryForList("SELECT id FROM report_batch WHERE status='FAILED' AND sender_type='HTTP_RESUMABLE' AND retry_count<4 AND next_retry_time IS NOT NULL AND next_retry_time<=NOW()"
                + (deliveryOrigin.demoEnvironment() ? "" : " AND delivery_origin='PRODUCTION'"));
        for (Map<String, Object> batch : batches) {
            try { send(((Number) batch.get("id")).longValue(), "SYSTEM"); } catch (Exception ignored) { }
        }
    }

    public void reconcileDelivery(long id, String outcome, String reason, String operator) {
        if (!Set.of("RECEIVED", "NOT_RECEIVED").contains(outcome) || reason == null || reason.isBlank() || reason.length() > 500) {
            throw new BizException("请选择核对结果并填写核对依据（最多 500 字）");
        }
        deliveryOrigin.requireProductionOrigin(id);
        if (!"DELIVERY_UNKNOWN".equals(find(id).get("status"))) throw new BizException("批次尚未进入可核对状态");
        try (SendFile ignored = materialize(id)) {
            transactions.executeWithoutResult(tx -> reconcileVerifiedDelivery(id, outcome, reason, operator));
        }
    }

    private void reconcileVerifiedDelivery(long id, String outcome, String reason, String operator) {
        var rows = jdbc.queryForList("SELECT * FROM report_batch WHERE id=? FOR UPDATE", id);
        if (rows.isEmpty()) throw new BizException("上报批次不存在");
        var batch = rows.getFirst();
        boolean received = "RECEIVED".equals(outcome);
        String status = received ? "SUCCESS" : "FAILED";
        int changed = jdbc.update("""
                UPDATE report_batch SET status=?,next_retry_time=NULL,last_error=?,
                    success_count=IF(?,total_count,0),failed_count=IF(?,0,total_count),
                    reported_at=IF(?,NOW(),reported_at)
                WHERE id=? AND status='DELIVERY_UNKNOWN' AND send_execution_id IS NULL
                """, status, received ? null : "接收方确认未收到", received, received, received, id);
        if (changed == 0) throw new BizException("批次尚未进入可核对状态");
        jdbc.update("INSERT INTO report_delivery_review(batch_id,outcome,reason,operator) VALUES (?,?,?,?)",
                id, outcome, reason.trim(), operator);
        jdbc.update("UPDATE report_record SET status=?,error_message=? WHERE batch_id=?",
                status, received ? null : "接收方确认未收到", id);
        if (batch.get("report_job_id") != null) {
            jdbc.update("UPDATE report_job SET status=?,finished_at=NOW(),result_message=? WHERE id=? AND batch_id=?",
                    status, reason.trim(), batch.get("report_job_id"), id);
        }
        ReportEvents.add(jdbc,batch.get("report_job_id"),id,"REVIEW",status,received?"":"NOT_RECEIVED",
                received?"人工核对已收到":"人工核对未收到",batch.get("total_count"),operator);
        audit.log(operator, "核对上报送达结果", "数据上报", id, outcome, reason.trim());
    }

    public List<Map<String,Object>> historicalDeliveryInventory(long after) {
        return deliveryOrigin.pending(after);
    }

    public List<Map<String,Object>> deliveryReviews(long id) {
        return jdbc.queryForList("""
                SELECT outcome,reason,operator,created_at FROM report_delivery_review WHERE batch_id=? ORDER BY id
                """, id);
    }

    public Map<String, Object> find(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM report_batch WHERE id=?", id);
        if (rows.isEmpty()) throw new BizException("上报批次不存在");
        return rows.getFirst();
    }

    public List<Map<String,Object>> pendingCases(){return packageBuilder.pendingCases();}

    private Map<String,Object> template(long id){List<Map<String,Object>> rows=jdbc.queryForList("SELECT * FROM report_template WHERE id=? AND enabled=1",id);
        if(rows.isEmpty())throw new BizException("上报模板不存在或已停用");return rows.getFirst();}
    private String upper(Object value){return String.valueOf(value).toUpperCase(Locale.ROOT);}
    private boolean bool(Object value){return value instanceof Boolean b?b:value instanceof Number n?n.intValue()!=0:Boolean.parseBoolean(String.valueOf(value));}
}
