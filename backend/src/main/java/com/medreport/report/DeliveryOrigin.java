package com.medreport.report;

import com.medreport.common.BizException;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

@Component
public class DeliveryOrigin {
    private final JdbcTemplate jdbc;
    private final Environment environment;

    private static final String SOURCE = """
            FROM report_batch b
            LEFT JOIN report_job j ON j.id=b.report_job_id
            LEFT JOIN report_spec s ON s.id=b.report_spec_id
            LEFT JOIN report_spec js ON js.id=j.spec_id
            LEFT JOIN report_template t ON t.id=b.template_id
            """;
    private static final String CLASSIFICATION = """
            CASE WHEN b.delivery_origin='DEMO' OR s.demo=1 OR js.demo=1
                OR JSON_UNQUOTE(JSON_EXTRACT(j.spec_snapshot,'$.spec.demo')) IN ('true','1')
                OR COALESCE(b.endpoint,'') REGEXP '/api/mock-(report|resumable)(/|$)'
                OR COALESCE(t.endpoint,'') REGEXP '/api/mock-(report|resumable)(/|$)' THEN 'DEMO'
                WHEN b.delivery_origin='PRODUCTION' THEN 'PRODUCTION'
                ELSE 'UNCONFIRMED' END
            """;

    DeliveryOrigin(JdbcTemplate jdbc, Environment environment) {
        this.jdbc = jdbc;
        this.environment = environment;
    }

    String newBatchOrigin() {
        return demoEnvironment() ? "DEMO" : "PRODUCTION";
    }

    boolean demoEnvironment() {
        return environment.acceptsProfiles(Profiles.of("demo"));
    }

    void requireProductionOrigin(long batchId) {
        if (demoEnvironment()) return;
        String origin = jdbc.queryForObject("SELECT " + CLASSIFICATION + SOURCE + " WHERE b.id=?", String.class, batchId);
        if (!"PRODUCTION".equals(origin)) {
            throw new BizException(403, "DEMO".equals(origin)
                    ? "正式环境禁止发送历史演示批次"
                    : "历史批次来源待确认，已隔离。请核查后按正式流程重建任务");
        }
    }

    public void suspendHistoricalRetries() {
        if (demoEnvironment()) return;
        jdbc.update("UPDATE report_batch b SET next_retry_time=NULL WHERE next_retry_time IS NOT NULL"
                + " AND (delivery_origin IS NULL OR delivery_origin<>'PRODUCTION')");
    }

    List<Map<String,Object>> pending(long after) {
        return jdbc.queryForList("""
                SELECT * FROM (
                SELECT b.id,b.batch_no,b.status,b.created_at,
                """ + CLASSIFICATION + " AS origin " + SOURCE + """
                WHERE b.id>? AND b.status IN ('READY','FAILED','REPORTING','DELIVERY_UNKNOWN')
                  AND COALESCE(b.sender_type,'')<>'NONE'
                ) inventory WHERE origin<>'PRODUCTION' ORDER BY id LIMIT 500
                """, after);
    }
}
