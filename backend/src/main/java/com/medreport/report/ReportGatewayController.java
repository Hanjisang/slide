package com.medreport.report;

import com.medreport.auth.RequirePermission;
import com.medreport.auth.AuthInterceptor;
import com.medreport.auth.TokenService;
import com.medreport.auth.PermissionService;
import com.medreport.common.ApiResponse;
import com.medreport.system.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController
@RequestMapping("/api/report-specs")
@RequirePermission("REPORT_GENERATE")
public class ReportGatewayController {
    private final ReportGatewayService gateway;
    private final AuditService audit;
    public ReportGatewayController(ReportGatewayService gateway, AuditService audit){this.gateway=gateway;this.audit=audit;}
    @GetMapping public ApiResponse<List<Map<String,Object>>> list(){return ApiResponse.ok(gateway.specs());}
    @PostMapping @Transactional
    public ApiResponse<Map<String,Object>> create(@RequestBody Map<String,Object> b,HttpServletRequest request) {
        long id=gateway.saveSpec(b,null);
        audit.log(request,"新增上报规范","数据上报",id,"SUCCESS","创建规范版本");
        return ApiResponse.ok(gateway.spec(id));
    }
    @PostMapping("/{id}")
    @Transactional
    public ApiResponse<Map<String,Object>> update(@PathVariable long id, @RequestBody Map<String,Object> body, HttpServletRequest request) {
        gateway.saveSpec(body, id);
        Map<String,Object> saved = gateway.spec(id);
        audit.log(request, "修改上报规范", "数据上报", id, "SUCCESS", "规范配置已保存, enabled=" + saved.get("enabled"));
        return ApiResponse.ok(saved);
    }
    @GetMapping("/{id}/fields") public ApiResponse<List<Map<String,Object>>> fields(@PathVariable long id){return ApiResponse.ok(gateway.fields(id));}
    @PostMapping("/{id}/fields/{fieldId}")
    @Transactional
    public ApiResponse<Void> updateField(@PathVariable long id, @PathVariable long fieldId,
                                         @RequestBody Map<String,Object> body,HttpServletRequest request) {
        gateway.updateField(id, fieldId, body);
        audit.log(request,"修改上报字段","数据上报",fieldId,"SUCCESS","规范 "+id);
        return ApiResponse.ok();
    }

    @PostMapping("/{id}/fields") @Transactional
    public ApiResponse<Map<String,Object>> field(@PathVariable long id,@RequestBody Map<String,Object>b,HttpServletRequest request) {
        long f=gateway.saveField(id,b);
        audit.log(request,"新增上报字段","数据上报",f,"SUCCESS","规范 "+id);
        return ApiResponse.ok(Map.of("id",f));
    }
}

@RestController
@RequestMapping("/api/report-jobs")
@RequirePermission("REPORT_GENERATE")
class ReportJobController {
    private final ReportGatewayService gateway;
    private final PermissionService permissions;
    ReportJobController(ReportGatewayService gateway, PermissionService permissions){
        this.gateway=gateway;
        this.permissions=permissions;
    }
    @GetMapping public ApiResponse<List<Map<String,Object>>> list(){return ApiResponse.ok(gateway.jobs());}
    @GetMapping("/{id}") public ApiResponse<Map<String,Object>> get(@PathVariable long id){return ApiResponse.ok(gateway.job(id));}
    @PostMapping public ApiResponse<Map<String,Object>> create(@RequestBody Map<String,Object>b,HttpServletRequest request){
        var session = (TokenService.Session) request.getAttribute(AuthInterceptor.SESSION_ATTRIBUTE);
        long id = gateway.createJob(b, "MANUAL", permissions.hasAny(session.role(), new String[]{"REPORT_SEND"}), session.username());
        return ApiResponse.ok(gateway.job(id));
    }
    @PostMapping("/{id}/precheck") public ApiResponse<Map<String,Object>> precheck(@PathVariable long id,HttpServletRequest r){return ApiResponse.ok(Map.of("id",gateway.precheck(id,AuditService.username(r))));}
    @PostMapping("/{id}/regenerate")
    public ApiResponse<Map<String,Object>> regenerate(@PathVariable long id, @RequestBody Map<String,Object> body,
                                                      HttpServletRequest request) {
        long created = gateway.regenerate(id, Objects.toString(body.get("reason"), ""), AuditService.username(request));
        return ApiResponse.ok(Map.of("id", created));
    }

    @PostMapping("/{id}/generate") public ApiResponse<Map<String,Object>> generate(@PathVariable long id){long batch=gateway.generate(id);return ApiResponse.ok(Map.of("batchId",batch,"job",gateway.job(id)));}
    @PostMapping("/{id}/send") @RequirePermission("REPORT_SEND") public ApiResponse<ReportModels.SendResult> send(@PathVariable long id,HttpServletRequest request){return ApiResponse.ok(gateway.send(id,AuditService.username(request)));}
}

@RestController
@RequestMapping("/api/report-prechecks")
@RequirePermission({"DATA_VIEW","REPORT_GENERATE"})
class ReportPrecheckController {
    private final ReportGatewayService gateway; private final JdbcTemplate jdbc;
    ReportPrecheckController(ReportGatewayService gateway,JdbcTemplate jdbc){this.gateway=gateway;this.jdbc=jdbc;}
    @GetMapping public ApiResponse<List<Map<String,Object>>> list(){return ApiResponse.ok(gateway.prechecks());}
    @GetMapping("/{id}/issues") public ApiResponse<List<Map<String,Object>>> issues(@PathVariable long id){return ApiResponse.ok(gateway.issues(id));}
    @PostMapping("/{id}/rerun") @RequirePermission("REPORT_GENERATE") public ApiResponse<Map<String,Object>> rerun(@PathVariable long id,HttpServletRequest r){return ApiResponse.ok(Map.of("id",gateway.rerun(id,AuditService.username(r))));}
    @PostMapping("/{id}/issues/{issueId}/ignore") @RequirePermission("REPORT_PRECHECK_OVERRIDE") public ApiResponse<Void> ignore(@PathVariable long id,@PathVariable long issueId,@RequestBody Map<String,Object>b,HttpServletRequest r){gateway.overrideIssue(id,issueId,b,AuditService.username(r));return ApiResponse.ok(null);}
}
