package com.medreport.report;

import com.medreport.common.BizException;
import com.medreport.system.AlertService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Service
public class ReportPlanService {
    private final JdbcTemplate jdbc;
    private final ReportService reports;
    private final AlertService alerts;
    private final ReportGatewayService gateway;

    public ReportPlanService(JdbcTemplate jdbc,ReportService reports,AlertService alerts,ReportGatewayService gateway){
        this.jdbc=jdbc;this.reports=reports;this.alerts=alerts;this.gateway=gateway;
    }

    public List<Map<String,Object>> list(){return jdbc.queryForList("""
            SELECT p.*,COALESCE(t.name,s.spec_name) template_name,t.report_type,t.format,t.sender_type
            FROM report_plan p LEFT JOIN report_template t ON t.id=p.template_id
            LEFT JOIN report_spec s ON s.id=p.spec_id ORDER BY p.id DESC
            """);}

    @Transactional
    public long save(Long id,Map<String,Object> body,boolean canSend){
        String name=text(body,"name");
        Object specId=body.get("specId");
        String mode = String.valueOf(body.get("executionMode"));
        if (!List.of("GENERATE_ONLY","GENERATE_AND_SEND").contains(mode)) throw new BizException("执行模式无效");
        boolean generateOnly = "GENERATE_ONLY".equals(mode);
        if (!generateOnly && !canSend) throw new BizException(403, "配置自动发送需要上报发送权限");
        Long templateId = generateOnly ? null : number(body,"templateId");
        String period = generateOnly ? String.valueOf(body.getOrDefault("periodType", "PREVIOUS_DAY")) : null;
        if (generateOnly) {
            Map<String,Object> spec = gateway.spec(number(body, "specId"));
            if (!bool(spec.get("enabled")) || "PATHOLOGY_PACKAGE".equals(spec.get("business_type"))) {
                throw new BizException("请选择启用的医疗数据上报规范");
            }
            if (!List.of("PREVIOUS_HOUR","PREVIOUS_DAY","PREVIOUS_WEEK","PREVIOUS_MONTH").contains(period)) {
                throw new BizException("统计周期无效");
            }
        }
        String frequency=text(body,"frequencyType").toUpperCase(Locale.ROOT);
        if(!List.of("MANUAL","HOURLY","DAILY","WEEKLY","MONTHLY","CRON").contains(frequency))throw new BizException("frequencyType 无效");
        if(templateId!=null && jdbc.queryForObject("SELECT COUNT(*) FROM report_template WHERE id=?",Integer.class,templateId)==0)throw new BizException("上报模板不存在");
        String cron=body.get("cronExpression")==null?null:String.valueOf(body.get("cronExpression")).trim();
        if("CRON".equals(frequency)){if(cron==null||cron.isBlank())throw new BizException("CRON 计划必须填写 cronExpression");parseCron(cron);}
        LocalTime executionTime=parseTime(body.getOrDefault("executionTime", "02:00:00"));
        int scheduleDay = body.containsKey("scheduleDay") ? Math.toIntExact(number(body, "scheduleDay")) : 1;
        if (scheduleDay < 1 || scheduleDay > ("WEEKLY".equals(frequency) ? 7 : 31)) throw new BizException("执行日无效");
        boolean enabled=bool(body.getOrDefault("enabled",true));
        LocalDateTime next=enabled?next(frequency,cron,executionTime,LocalDateTime.now(),scheduleDay):null;
        if(id==null){
            jdbc.update("INSERT INTO report_plan(name,template_id,spec_id,frequency_type,cron_expression,execution_time,priority,max_retry,retry_policy,execution_timeout_minutes,concurrency_policy,enabled,next_run_time,execution_mode,period_type,schedule_day,send_authorized) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    name,templateId,specId,frequency,cron,executionTime,priority(body),body.getOrDefault("maxRetry",4),body.getOrDefault("retryPolicy","FIXED"),body.getOrDefault("executionTimeoutMinutes",60),body.getOrDefault("concurrencyPolicy","QUEUE"),enabled,next,mode,period,scheduleDay,!generateOnly);
            return jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class);
        }
        if(jdbc.update("UPDATE report_plan SET name=?,template_id=?,spec_id=?,frequency_type=?,cron_expression=?,execution_time=?,priority=?,max_retry=?,retry_policy=?,execution_timeout_minutes=?,concurrency_policy=?,enabled=?,next_run_time=?,execution_mode=?,period_type=?,schedule_day=?,send_authorized=? WHERE id=?",
                name,templateId,specId,frequency,cron,executionTime,priority(body),body.getOrDefault("maxRetry",4),body.getOrDefault("retryPolicy","FIXED"),body.getOrDefault("executionTimeoutMinutes",60),body.getOrDefault("concurrencyPolicy","QUEUE"),enabled,next,mode,period,scheduleDay,!generateOnly,id)==0)throw new BizException("上报计划不存在");
        return id;
    }

    public void delete(long id){if(jdbc.update("DELETE FROM report_plan WHERE id=?",id)==0)throw new BizException("上报计划不存在");}

    public long runNow(long id, boolean canSend){
        Map<String,Object> plan=find(id);
        if ("GENERATE_ONLY".equals(plan.get("execution_mode"))) return enqueue(plan, LocalDateTime.now());
        if (!canSend || !bool(plan.get("send_authorized"))) throw new BizException(403, "执行发送计划需要上报发送权限");
        return execute(plan);
    }

    @Scheduled(fixedDelay=30000,initialDelay=30000)
    public void runDue(){
        for(Map<String,Object> plan:jdbc.queryForList("SELECT * FROM report_plan WHERE enabled=1 AND (execution_mode='GENERATE_ONLY' OR send_authorized=1) AND next_run_time IS NOT NULL AND next_run_time<=NOW() ORDER BY id")){
            try {
                if ("GENERATE_ONLY".equals(plan.get("execution_mode"))) {
                    Object runTime = plan.get("next_run_time");
                    LocalDateTime slot = runTime instanceof java.sql.Timestamp timestamp ? timestamp.toLocalDateTime() : (LocalDateTime)runTime;
                    enqueue(plan, slot);
                    String frequency = String.valueOf(plan.get("frequency_type"));
                    jdbc.update("UPDATE report_plan SET last_run_time=NOW(),next_run_time=? WHERE id=? AND next_run_time=?",
                            next(frequency, (String)plan.get("cron_expression"), parseTime(plan.get("execution_time")), slot, scheduleDay(plan)), id(plan), slot);
                } else execute(plan);
            } catch(Exception ex) {
                alerts.emit("REPORT_PLAN_FAILED","WARNING","REPORT_PLAN",id(plan),"上报计划执行失败");
                if (!"GENERATE_ONLY".equals(plan.get("execution_mode"))) advance(plan);
            }
        }
    }

    private long enqueue(Map<String,Object> plan, LocalDateTime slot) {
        String period = String.valueOf(plan.get("period_type"));
        LocalDateTime end = switch (period) {
            case "PREVIOUS_HOUR" -> slot.truncatedTo(java.time.temporal.ChronoUnit.HOURS);
            case "PREVIOUS_DAY" -> slot.toLocalDate().atStartOfDay();
            case "PREVIOUS_WEEK" -> slot.toLocalDate().with(java.time.DayOfWeek.MONDAY).atStartOfDay();
            case "PREVIOUS_MONTH" -> slot.toLocalDate().withDayOfMonth(1).atStartOfDay();
            default -> throw new BizException("统计周期无效");
        };
        LocalDateTime start = switch (period) {
            case "PREVIOUS_HOUR" -> end.minusHours(1);
            case "PREVIOUS_DAY" -> end.minusDays(1);
            case "PREVIOUS_WEEK" -> end.minusWeeks(1);
            default -> end.minusMonths(1);
        };
        return gateway.createJob(Map.of("specId",plan.get("spec_id"),"planId",id(plan),"priority",plan.get("priority"),
                "executionMode","GENERATE_ONLY","scheduledAt",end.toString(),"periodStart",start,"periodEnd",end), "SCHEDULE", false);
    }

    private long execute(Map<String,Object> plan){
        if(plan.get("spec_id")!=null){Map<String,Object> b=new java.util.HashMap<>();b.put("specId",plan.get("spec_id"));b.put("executionMode","GENERATE_AND_SEND");b.put("planId",plan.get("id"));b.put("scheduledAt",LocalDateTime.now().toString());b.put("priority",plan.getOrDefault("priority",5));long job=gateway.createJob(b,"SCHEDULE",true);gateway.precheck(job,"SYSTEM");if("READY".equals(gateway.job(job).get("status"))){gateway.generate(job);gateway.send(job);}advance(plan);return job;}
        long batchId=reports.generate(null,null,null,null,List.of(),((Number)plan.get("template_id")).longValue());
        reports.send(batchId,false);advance(plan);return batchId;
    }

    private void advance(Map<String,Object> plan){String frequency=String.valueOf(plan.get("frequency_type"));String cron=plan.get("cron_expression")==null?null:String.valueOf(plan.get("cron_expression"));
        jdbc.update("UPDATE report_plan SET last_run_time=NOW(),next_run_time=? WHERE id=?",next(frequency,cron,parseTime(plan.get("execution_time")),LocalDateTime.now(),scheduleDay(plan)),id(plan));}
    private Map<String,Object> find(long id){List<Map<String,Object>> rows=jdbc.queryForList("SELECT * FROM report_plan WHERE id=?",id);
        if(rows.isEmpty())throw new BizException("上报计划不存在");return rows.getFirst();}
    private int scheduleDay(Map<String,Object> plan) {
        return plan.get("schedule_day") instanceof Number n ? n.intValue() : 1;
    }
    LocalDateTime next(String frequency,String cron,LocalTime time,LocalDateTime now,int day) {
        return switch (frequency) {
            case "MANUAL" -> null;
            case "HOURLY" -> now.plusHours(1).withMinute(0).withSecond(0).withNano(0);
            case "DAILY" -> {
                var candidate = now.toLocalDate().atTime(time);
                yield candidate.isAfter(now) ? candidate : candidate.plusDays(1);
            }
            case "WEEKLY" -> {
                var weekday = java.time.DayOfWeek.of(day);
                var candidate = now.toLocalDate().with(java.time.temporal.TemporalAdjusters.nextOrSame(weekday)).atTime(time);
                yield candidate.isAfter(now) ? candidate : candidate.plusWeeks(1);
            }
            case "MONTHLY" -> {
                var month = java.time.YearMonth.from(now);
                var candidate = month.atDay(Math.min(day, month.lengthOfMonth())).atTime(time);
                if (candidate.isAfter(now)) yield candidate;
                var following = month.plusMonths(1);
                yield following.atDay(Math.min(day, following.lengthOfMonth())).atTime(time);
            }
            case "CRON" -> parseCron(cron).next(now);
            default -> throw new BizException("frequencyType 无效");
        };
    }
    private CronExpression parseCron(String value){try{return CronExpression.parse(value);}catch(IllegalArgumentException ex){throw new BizException("Cron 表达式无效: "+ex.getMessage());}}
    private long id(Map<String,Object> row){return ((Number)row.get("id")).longValue();}
    private String text(Map<String,Object> body,String key){String value=body.get(key)==null?"":String.valueOf(body.get(key)).trim();if(value.isEmpty())throw new BizException(key+" 不能为空");return value;}
    private long number(Map<String,Object> body,String key){Object value=body.get(key);if(value instanceof Number n)return n.longValue();try{return Long.parseLong(String.valueOf(value));}catch(Exception ex){throw new BizException(key+" 无效");}}
    private boolean bool(Object value){return value instanceof Boolean b?b:value instanceof Number n?n.intValue()!=0:Boolean.parseBoolean(String.valueOf(value));}
    private LocalTime parseTime(Object value){if(value instanceof LocalTime t)return t;if(value instanceof java.sql.Time t)return t.toLocalTime();try{return LocalTime.parse(String.valueOf(value));}catch(Exception ex){throw new BizException("executionTime 应为 HH:mm:ss");}}
    private int priority(Map<String,Object>b){Object v=b.getOrDefault("priority",5);return Math.max(1,Math.min(9,v instanceof Number n?n.intValue():Integer.parseInt(String.valueOf(v))));}
}
