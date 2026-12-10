package com.medreport.report;

import com.medreport.auth.RequirePermission;
import com.medreport.common.ApiResponse;
import com.medreport.common.BizException;
import com.medreport.file.FileAssetService;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.InputStreamResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/report-batches")
public class ReportController {
    private final JdbcTemplate jdbc;
    private final ReportService service;

    private final FileAssetService files;

    public ReportController(JdbcTemplate jdbc, ReportService service, FileAssetService files) {
        this.jdbc = jdbc;
        this.service = service;
        this.files = files;
    }

    @GetMapping
    @RequirePermission({"DATA_VIEW","REPORT_GENERATE"})
    public ApiResponse<List<Map<String, Object>>> list() {
        return ApiResponse.ok(jdbc.queryForList("SELECT * FROM report_batch ORDER BY id DESC LIMIT 300"));
    }

    @GetMapping("/{id}/records")
    @RequirePermission({"DATA_VIEW","REPORT_GENERATE"})
    public ApiResponse<List<Map<String, Object>>> records(@PathVariable long id) {
        return ApiResponse.ok(jdbc.queryForList("SELECT * FROM report_record WHERE batch_id=? ORDER BY id", id));
    }

    @PostMapping
    @RequirePermission("REPORT_GENERATE")
    public ApiResponse<Map<String, Object>> generate(@RequestBody Map<String, Object> body) {
        long id=service.generate(String.valueOf(body.getOrDefault("reportType","PATIENT")),String.valueOf(body.getOrDefault("format","JSON")),
                String.valueOf(body.getOrDefault("senderType","HTTP")),body.get("endpoint")==null?null:String.valueOf(body.get("endpoint")),
                ids(body.get("caseIds")),body.get("templateId") instanceof Number n?n.longValue():null);
        return ApiResponse.ok(Map.of("id", id, "batch", service.find(id)));
    }

    @GetMapping("/pending-cases")
    @RequirePermission({"DATA_VIEW","REPORT_GENERATE"})
    public ApiResponse<List<Map<String,Object>>> pendingCases(){return ApiResponse.ok(service.pendingCases());}

    @PostMapping("/{id}/send")
    @RequirePermission("REPORT_SEND")
    public ApiResponse<ReportModels.SendResult> send(@PathVariable long id, jakarta.servlet.http.HttpServletRequest request) {
        return ApiResponse.ok(service.send(id, com.medreport.system.AuditService.username(request)));
    }

    public record DeliveryReview(String outcome, String reason) {}

    @PostMapping("/{id}/delivery-review")
    @RequirePermission("REPORT_SEND")
    public ApiResponse<Void> reconcileDelivery(@PathVariable long id, @RequestBody DeliveryReview review,
                                              jakarta.servlet.http.HttpServletRequest request) {
        service.reconcileDelivery(id, review.outcome(), review.reason(), com.medreport.system.AuditService.username(request));
        return ApiResponse.ok();
    }

    @GetMapping("/{id}/delivery-review")
    @RequirePermission("REPORT_SEND")
    public ApiResponse<List<Map<String,Object>>> deliveryReviews(@PathVariable long id) {
        return ApiResponse.ok(service.deliveryReviews(id));
    }

    @GetMapping("/{id}/download")
    @RequirePermission({"DATA_VIEW","REPORT_GENERATE"})
    public ResponseEntity<Resource> download(@PathVariable long id) {
        Map<String, Object> batch = service.find(id);
        if (batch.get("file_path") instanceof String filePath) {
            Path path = Path.of(filePath);
            if (Files.isRegularFile(path)) {
                return downloadHeaders(path.getFileName().toString()).body(new FileSystemResource(path));
            }
        }
        var assets = jdbc.queryForList("""
                SELECT id FROM file_asset
                WHERE file_type='REPORT' AND business_id=? AND business_type=? AND deleted=0
                ORDER BY id DESC LIMIT 1
                """, Long.class, id, batch.get("report_type"));
        if (assets.isEmpty()) throw new BizException(404, "未找到该批次的历史文件");
        var file = files.downloadVersion(assets.getFirst(), 1);
        return downloadHeaders(file.name()).contentLength(file.size()).body(new InputStreamResource(file.input()));
    }

    private ResponseEntity.BodyBuilder downloadHeaders(String filename) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(filename, StandardCharsets.UTF_8).build().toString());
    }

    private List<Long> ids(Object value){if(!(value instanceof List<?> list))return List.of();
        return list.stream().filter(Number.class::isInstance).map(Number.class::cast).map(Number::longValue).toList();}
}
