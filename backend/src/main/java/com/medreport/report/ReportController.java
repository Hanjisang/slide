package com.medreport.report;

import com.medreport.auth.RequirePermission;
import com.medreport.common.ApiResponse;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/report-batches")
public class ReportController {
    private final JdbcTemplate jdbc;
    private final ReportService service;

    public ReportController(JdbcTemplate jdbc, ReportService service) {
        this.jdbc = jdbc;
        this.service = service;
    }

    @GetMapping
    @RequirePermission({"DATA_VIEW","REPORT_GENERATE"})
    public ApiResponse<List<Map<String, Object>>> list() {
        return ApiResponse.ok(jdbc.queryForList("SELECT * FROM report_batch ORDER BY id DESC LIMIT 300"));
    }

    @GetMapping("/historical-delivery-inventory")
    @RequirePermission("REPORT_SEND")
    public ApiResponse<List<Map<String,Object>>> historicalDeliveryInventory(@RequestParam(defaultValue = "0") long after) {
        return ApiResponse.ok(service.historicalDeliveryInventory(after));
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
    public ResponseEntity<StreamingResponseBody> download(@PathVariable long id) throws java.io.IOException {
        var file = service.materialize(id);
        try {
            long size = Files.size(file.path());
            StreamingResponseBody body = output -> {
                try (file) {
                    Files.copy(file.path(), output);
                }
            };
            return downloadHeaders(file.path().getFileName().toString()).contentLength(size).body(body);
        } catch (java.io.IOException | RuntimeException failure) {
            file.close();
            throw failure;
        }
    }

    private ResponseEntity.BodyBuilder downloadHeaders(String filename) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(filename, StandardCharsets.UTF_8).build().toString());
    }

    private List<Long> ids(Object value){if(!(value instanceof List<?> list))return List.of();
        return list.stream().filter(Number.class::isInstance).map(Number.class::cast).map(Number::longValue).toList();}
}
