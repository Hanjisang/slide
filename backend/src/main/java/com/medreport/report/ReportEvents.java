package com.medreport.report;

import org.springframework.jdbc.core.JdbcTemplate;

final class ReportEvents {
    private ReportEvents() {}
    static void add(JdbcTemplate db,Object job,Object batch,String stage,String result,
                    String code,String detail,Object quantity,String actor) {
        db.update("""
            INSERT INTO report_event(job_id,batch_id,stage,result,reason_code,detail,quantity,actor)
            VALUES (?,?,?,?,?,?,?,?)
            """,job,batch,stage,result,code,detail,quantity,actor);
    }
}
