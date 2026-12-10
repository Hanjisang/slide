package com.medreport.slide.storage;

import com.medreport.auth.RequirePermission;
import com.medreport.common.ApiResponse;
import com.medreport.system.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/storage-targets")
public class StorageTargetController {
    private final StorageTargetService targets;
    private final S3StorageProvider storage;
    private final AuditService audit;

    public StorageTargetController(StorageTargetService targets, S3StorageProvider storage, AuditService audit) {
        this.targets = targets;
        this.storage = storage;
        this.audit = audit;
    }

    @GetMapping
    @RequirePermission({"SLIDE_ARCHIVE","SYSTEM_CONFIG"})
    public ApiResponse<List<Map<String, Object>>> list() { return ApiResponse.ok(targets.listSafe()); }

    @PostMapping
    @RequirePermission("SYSTEM_CONFIG")
    public ApiResponse<Map<String, Object>> create(@RequestBody Map<String, Object> body) {
        long id = targets.save(null, body); return ApiResponse.ok(Map.of("id", id));
    }

    @PostMapping("/{id}")
    @RequirePermission("SYSTEM_CONFIG")
    @Transactional
    public ApiResponse<Void> update(@PathVariable long id, @RequestBody Map<String, Object> body, HttpServletRequest request) {
        targets.save(id, body);
        StorageTarget saved = targets.find(id);
        audit.log(request, "修改存储目标", "文件管理", id, "SUCCESS",
                "等级=" + saved.storageClass() + ", 挂载=" + saved.mountAlias() + ", enabled=" + saved.enabled());
        return ApiResponse.ok();
    }

    @PostMapping("/{id}/test")
    @RequirePermission("SYSTEM_CONFIG")
    public ApiResponse<Map<String, Object>> test(@PathVariable long id) {
        StorageTarget target = targets.find(id);
        return ApiResponse.ok(storage.probe(target));
    }
}
