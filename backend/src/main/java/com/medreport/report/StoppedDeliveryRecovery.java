package com.medreport.report;

import com.medreport.system.AuditService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@Order(30)
class StoppedDeliveryRecovery implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final AuditService audit;
    @org.springframework.beans.factory.annotation.Autowired
    private DeliveryOrigin deliveryOrigin;
    private final boolean offline;

    StoppedDeliveryRecovery(JdbcTemplate jdbc, TransactionTemplate transactions, AuditService audit,
                            @Value("${spring.main.web-application-type:servlet}") String web,
                            @Value("${app.scheduling-enabled:true}") boolean scheduling) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.audit = audit;
        this.offline = "none".equals(web) && !scheduling;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!args.containsOption("recover-stopped-delivery")) return;
        if (!offline) throw new IllegalStateException("Recovery requires the offline application");
        long id = Long.parseLong(required(args, "recover-stopped-delivery"));
        deliveryOrigin.requireProductionOrigin(id);
        String token = required(args, "stopped-execution-id");
        String evidence = required(args, "stop-evidence");
        if (evidence.length() > 500) throw new IllegalStateException("Stop evidence exceeds 500 characters");
        transactions.executeWithoutResult(tx -> {
            int changed = jdbc.update("""
                    UPDATE report_batch SET status='DELIVERY_UNKNOWN',send_execution_id=NULL,next_retry_time=NULL,last_error=?
                    WHERE id=? AND status='REPORTING' AND send_execution_id <=> NULLIF(?,'LEGACY')
                    """, "已确认原执行器终止，待核对接收结果",id,token);
            if (changed != 1) throw new IllegalStateException("Batch or stopped execution id does not match");
            jdbc.update("UPDATE report_record SET status='DELIVERY_UNKNOWN' WHERE batch_id=?", id);
            jdbc.update("UPDATE report_job SET status='DELIVERY_UNKNOWN' WHERE batch_id=? AND send_authorized=1", id);
            dbEvent(id);
            audit.log("SYSTEM","离线确认发送执行器终止","数据上报",id,"DELIVERY_UNKNOWN",token+" "+evidence);
        });
    }

    private void dbEvent(long id) {
        var batch=jdbc.queryForMap("SELECT report_job_id,total_count FROM report_batch WHERE id=?",id);
        ReportEvents.add(jdbc,batch.get("report_job_id"),id,"RECOVERY","DELIVERY_UNKNOWN","INTERRUPTED",
                "执行器已停止，等待核对",batch.get("total_count"),"SYSTEM");
    }

    private String required(ApplicationArguments args, String key) {
        var values = args.getOptionValues(key);
        if (values == null || values.size() != 1 || values.getFirst().isBlank()) {
            throw new IllegalStateException("Recovery requires " + key);
        }
        return values.getFirst();
    }
}
