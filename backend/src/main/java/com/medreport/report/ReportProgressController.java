package com.medreport.report;

import com.medreport.auth.RequirePermission;
import com.medreport.common.*;
import com.medreport.system.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.transaction.annotation.Transactional;
import java.util.*;

@RestController
@RequestMapping("/api/report-progress")
@RequirePermission("REPORT_GENERATE")
public class ReportProgressController {
    private final JdbcTemplate db;
    private final AuditService audit;
    private final com.medreport.auth.PermissionService permissions;
    ReportProgressController(JdbcTemplate db, AuditService audit,com.medreport.auth.PermissionService permissions) {
        this.db=db; this.audit=audit; this.permissions=permissions;
    }

    @GetMapping("/summary")
    public ApiResponse<?> summary(@RequestParam String dataset,@RequestParam String from,@RequestParam String until,
                                  @RequestParam(defaultValue="") String source) {
        String definition=ReportPackageBuilder.DATASETS.get(dataset);
        if(definition==null) throw new BizException("请选择周期数据集");
        java.time.LocalDateTime start,end;
        try {
            start=java.time.LocalDateTime.parse(from.replace(' ','T'));
            end=java.time.LocalDateTime.parse(until.replace(' ','T'));
        } catch(java.time.DateTimeException ex) { throw new BizException("请填写业务时间范围"); }
        if(!start.isBefore(end)) throw new BizException("业务开始时间应早于结束时间");
        String[] parts=definition.split(" ");
        String patient="PATIENT".equals(dataset)?"d.id":"d.patient_id";
        String src="PATHOLOGY".equals(dataset)?"p.source_system":"d.source_system";
        String sql="""
            SELECT %1$s source_code,
              CASE WHEN (%2$s IS NOT NULL AND COALESCE(p.quality_status,'')<>'PASSED') OR EXISTS(
                  SELECT 1 FROM validation_error v WHERE v.status IN ('PENDING','FAILED','CORRECTED','IGNORED')
                  AND ((v.business_type=? AND v.business_id=d.id) OR (v.business_type='PATIENT' AND v.business_id=%2$s))
              ) THEN 'QUALITY' ELSE 'PRECHECK' END processing,
              CASE WHEN EXISTS(SELECT 1 FROM report_record r JOIN report_batch b ON b.id=r.batch_id
                  WHERE r.business_type=? AND r.business_id=d.id AND b.status='SUCCESS')
                  THEN 'CONFIRMED' ELSE 'PENDING' END delivery, COUNT(*) quantity
            FROM %3$s d LEFT JOIN patient p ON p.id=%2$s
            WHERE d.%4$s>=? AND d.%4$s<? AND (?='' OR %1$s=?)
            GROUP BY 1,2,3 ORDER BY 1,2,3
            """.formatted(src,patient,parts[0],parts[1]);
        return ApiResponse.ok(db.queryForList(sql,"PATHOLOGY".equals(dataset)?"PATHOLOGY_CASE":dataset,
                dataset,start,end,source,source));
    }

    @PostMapping("/scope/{id}")
    @Transactional
    public ApiResponse<?> scope(@PathVariable long id,@RequestBody Map<String,String> body,HttpServletRequest request) {
        String source=Objects.toString(body.get("source"),"").trim();
        if(!body.containsKey("source") || source.length()>30 || db.queryForList(
                "SELECT id FROM report_spec WHERE id=? AND business_type<>'PATHOLOGY_PACKAGE' FOR UPDATE",id).isEmpty())
            throw new BizException("请选择周期数据规范和有效来源");
        if(!source.isBlank() && db.queryForList("SELECT id FROM data_source_config WHERE code=? OR system_type=?",source,source).isEmpty())
            throw new BizException("请选择已登记的数据源编码或系统类型");
        if(!db.queryForList("SELECT id FROM report_plan WHERE spec_id=? AND execution_mode='GENERATE_AND_SEND' FOR UPDATE",id).isEmpty()) {
            var session=(com.medreport.auth.TokenService.Session)request.getAttribute(com.medreport.auth.AuthInterceptor.SESSION_ATTRIBUTE);
            if(!permissions.hasAny(session.role(),new String[]{"REPORT_SEND"})) throw new BizException(403,"修改发送计划范围需要发送权限");
        }
        db.update("INSERT INTO report_scope(spec_id,source_code) VALUES(?,?) ON DUPLICATE KEY UPDATE source_code=VALUES(source_code)",id,source);
        audit.log(request,"配置上报来源","数据上报",id,"SUCCESS",source.isBlank()?"全部来源":"指定来源");
        return ApiResponse.ok();
    }

    @GetMapping("/events")
    public ApiResponse<?> events(@RequestParam long jobId) {
        return ApiResponse.ok(db.queryForList("SELECT * FROM report_event WHERE job_id=? ORDER BY id DESC",jobId));
    }

    @GetMapping
    public ApiResponse<?> progress(@RequestParam(defaultValue="") String source,@RequestParam(defaultValue="") String dataset,
            @RequestParam(defaultValue="") String state,@RequestParam(defaultValue="") String period,
            @RequestParam(defaultValue="") String processing,@RequestParam(defaultValue="") String from,
            @RequestParam(defaultValue="") String until,@RequestParam(defaultValue="0") long before) {
        var rows=db.queryForList("""
            SELECT * FROM (
              SELECT j.id,j.job_no,j.scheduled_at,j.started_at,j.finished_at,j.period_start,j.period_end,
                     j.execution_mode,j.execution_kind,j.batch_id,j.attempt_count,j.triggered_by,
                     COALESCE(b.status,j.status) batch_state,
                     CASE WHEN b.status='READY' THEN 'GENERATED' ELSE COALESCE(b.status,j.status) END state,
                     j.spec_snapshot->>'$.spec.business_type' dataset,
                     j.spec_snapshot->>'$.spec.source_scope' source_code,
                     j.spec_snapshot->>'$.spec.task_name' task_name,
                     j.spec_snapshot->>'$.spec.period_type' period_type,
                     j.spec_snapshot->>'$.spec.spec_name' spec_name,
                     j.spec_snapshot->>'$.spec.file_format' file_format,
                     p.status processing,p.total_count checked_count,p.failed_count invalid_count,
                     b.batch_no,b.format,b.total_count,b.success_count,b.failed_count,
                     e.reason_code,e.detail,e.stage,e.result
              FROM report_job j LEFT JOIN report_batch b ON b.id=j.batch_id
              LEFT JOIN report_precheck p ON p.id=(SELECT MAX(id) FROM report_precheck WHERE job_id=j.id)
              LEFT JOIN report_event e ON e.id=(SELECT MAX(id) FROM report_event WHERE job_id=j.id)
            ) q WHERE (?='' OR source_code=?) AND (?='' OR dataset=?) AND (?='' OR state=?)
              AND (?='' OR period_type=?) AND (?='' OR processing=?)
              AND (?='' OR COALESCE(period_start,scheduled_at)>=NULLIF(?,''))
              AND (?='' OR COALESCE(period_end,scheduled_at)<=NULLIF(?,''))
              AND (?=0 OR id<?) ORDER BY id DESC LIMIT 100
            """,source,source,dataset,dataset,state,state,period,period,processing,processing,from,from,until,until,before,before);
        return ApiResponse.ok(Map.of("rows",rows,"institution",db.queryForObject(
            "SELECT institution_code FROM deployment_identity WHERE id=1",String.class),
            "scopes",db.queryForList("SELECT s.id,s.spec_name,s.business_type,s.version,COALESCE(c.source_code,'') source_code FROM report_spec s LEFT JOIN report_scope c ON s.id=c.spec_id")));
    }
}
