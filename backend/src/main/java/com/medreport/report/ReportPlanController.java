package com.medreport.report;

import com.medreport.auth.RequirePermission;
import com.medreport.auth.AuthInterceptor;
import com.medreport.auth.PermissionService;
import com.medreport.auth.TokenService;
import com.medreport.common.ApiResponse;
import com.medreport.system.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/report-plans")
@RequirePermission("REPORT_GENERATE")
public class ReportPlanController {
    private final ReportPlanService plans;private final AuditService audit;
    private final PermissionService permissions;
    public ReportPlanController(ReportPlanService plans,AuditService audit,PermissionService permissions){this.plans=plans;this.audit=audit;this.permissions=permissions;}
    @GetMapping public ApiResponse<List<Map<String,Object>>> list(){return ApiResponse.ok(plans.list());}
    @org.springframework.transaction.annotation.Transactional
    @PostMapping public ApiResponse<Map<String,Object>> create(@RequestBody Map<String,Object> body,HttpServletRequest request){long id=plans.save(null,body,canSend(request));audit.log(request,"新增上报计划","数据上报",id,"SUCCESS",String.valueOf(body.get("name")));return ApiResponse.ok(Map.of("id",id));}
    @org.springframework.transaction.annotation.Transactional
    @PostMapping("/{id}") public ApiResponse<Void> update(@PathVariable long id,@RequestBody Map<String,Object> body,HttpServletRequest request){plans.save(id,body,canSend(request));audit.log(request,"修改上报计划","数据上报",id,"SUCCESS",String.valueOf(body.get("name")));return ApiResponse.ok();}
    @org.springframework.transaction.annotation.Transactional
    @DeleteMapping("/{id}") public ApiResponse<Void> delete(@PathVariable long id,HttpServletRequest request){plans.delete(id);audit.log(request,"删除上报计划","数据上报",id,"SUCCESS",null);return ApiResponse.ok();}
    @PostMapping("/{id}/run") public ApiResponse<Map<String,Object>> run(@PathVariable long id,HttpServletRequest request){
        long executionId=plans.runNow(id,canSend(request),AuditService.username(request));
        audit.log(request,"执行上报计划","数据上报",id,"SUCCESS",String.valueOf(executionId));
        return ApiResponse.ok(Map.of("batchId",executionId));
    }

    private boolean canSend(HttpServletRequest request) {
        var session = (TokenService.Session) request.getAttribute(AuthInterceptor.SESSION_ATTRIBUTE);
        return permissions.hasAny(session.role(),new String[]{"REPORT_SEND"});
    }
}
