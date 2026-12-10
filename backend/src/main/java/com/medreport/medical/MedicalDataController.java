package com.medreport.medical;

import com.medreport.auth.RequirePermission;
import com.medreport.common.ApiResponse;
import com.medreport.governance.ValidationService;
import com.medreport.system.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/medical-data")
public class MedicalDataController {
    private final MedicalDataService service;
    private final ValidationService validation;
    private final AuditService audit;

    public MedicalDataController(MedicalDataService service, ValidationService validation, AuditService audit) {
        this.service = service;
        this.validation = validation;
        this.audit = audit;
    }

    @GetMapping("/{type}")
    @RequirePermission("DATA_VIEW")
    public ApiResponse<Map<String, Object>> list(@PathVariable String type,
                                                 @RequestParam(defaultValue = "1") int page,
                                                 @RequestParam(defaultValue = "20") int size,
                                                 @RequestParam(required = false) String keyword) {
        return ApiResponse.ok(Map.of("items", service.list(type, page, size, keyword), "total", service.count(type, keyword), "page", page, "size", size));
    }

    @PostMapping("/{type}")
    @RequirePermission("DATA_EDIT")
    @Transactional
    public ApiResponse<Map<String, Object>> create(@PathVariable String type, @RequestBody Map<String, Object> body) {
        long id = service.create(type, body);
        validation.validate(type.toUpperCase(), id);
        return ApiResponse.ok(Map.of("id", id));
    }

    @PostMapping("/{type}/{id}")
    @RequirePermission("DATA_EDIT")
    @Transactional
    public ApiResponse<Void> update(@PathVariable String type, @PathVariable long id, @RequestBody Map<String, Object> body, HttpServletRequest request) {
        validation.lockData(type, id);
        service.update(type, id, body);
        validation.validate(type.toUpperCase(), id);
        audit.log(request, "修改医疗数据", "医疗数据", id, "SUCCESS",
                "类型=" + type.toUpperCase(java.util.Locale.ROOT) + ", 已重新校验");
        return ApiResponse.ok();
    }
}
