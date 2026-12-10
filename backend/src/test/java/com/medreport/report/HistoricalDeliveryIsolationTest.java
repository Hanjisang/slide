package com.medreport.report;

import com.medreport.common.BizException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class HistoricalDeliveryIsolationTest {
    @Test
    void rejectsHistoricalDemoAndUnconfirmedWithoutCallingAnySender() {
        var jdbc = mock(JdbcTemplate.class);
        var sender = mock(ReportSender.class);
        var service = new ReportService(jdbc, List.of(), List.of(sender), null, null, null, null, "");
        ReflectionTestUtils.setField(service, "deliveryOrigin", new DeliveryOrigin(jdbc, new MockEnvironment()));
        for (String status : List.of("READY", "FAILED", "DELIVERY_UNKNOWN")) {
            when(jdbc.queryForList(eq("SELECT * FROM report_batch WHERE id=?"), eq(7L)))
                    .thenReturn(List.of(Map.of("status", status, "sender_type", "HTTP_RESUMABLE")));
            for (String origin : List.of("DEMO", "UNCONFIRMED")) {
                when(jdbc.queryForObject(contains("AS origin"),eq(String.class),eq(7L))).thenReturn(origin);
                when(jdbc.queryForObject(contains("CASE WHEN"),eq(String.class),eq(7L))).thenReturn(origin);
                assertThrows(BizException.class, () -> service.send(7, "SYSTEM"));
            }
        }
        assertThrows(BizException.class, () -> service.reconcileDelivery(7,"NOT_RECEIVED","fixture","reviewer"));
        verifyNoInteractions(sender);
    }
}
