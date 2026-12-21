package com.medreport.report;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ReportRecoveryTest {
    @TempDir Path root;

    @Test
    void failedBatchCannotSendWithoutAuthorization() {
        var jdbc = mock(JdbcTemplate.class);
        var sender = mock(ReportSender.class);
        var service = new ReportService(jdbc, List.of(), List.of(sender), null, null, null, null, "");
        when(jdbc.queryForList(anyString(), eq(9L))).thenReturn(List.of(
                Map.of("status", "FAILED", "sender_type", "HTTP", "report_job_id", 3L)));
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq(3L))).thenReturn(0);
        assertThrows(com.medreport.common.BizException.class, () -> service.send(9, "SYSTEM"));
        verifyNoInteractions(sender);
    }

    @Test
    void competingSenderCannotDispatchAfterLosingClaim() throws Exception {
        var jdbc = mock(JdbcTemplate.class);
        var sender = mock(ReportSender.class);
        when(sender.supports("HTTP")).thenReturn(true);
        var files = mock(com.medreport.file.FileAssetService.class);
        var service = new ReportService(jdbc, List.of(), List.of(sender), null, null, files, null, "http://localhost");
        org.springframework.test.util.ReflectionTestUtils.setField(service, "deliveryOrigin", mock(DeliveryOrigin.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "credentialChecks", mock(com.medreport.security.CredentialChecks.class));
        var manager=mock(org.springframework.transaction.PlatformTransactionManager.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "transactions",
                new org.springframework.transaction.support.TransactionTemplate(manager));
        var path = Files.writeString(root.resolve("report.json"), "{}");
        when(jdbc.queryForList(anyString(), eq(9L))).thenReturn(List.of(
                Map.of("status", "READY", "sender_type", "HTTP", "report_type", "PATIENT", "file_path", path.toString(), "retry_count", 0)));
        when(jdbc.queryForList(contains("FROM file_asset"),eq(9L),eq("PATIENT")))
                .thenReturn(List.of(Map.of("id", 11L, "file_name", "report.json", "file_size", 2L,
                        "md5", "99914b932bd37a50b983c5e7c90ae93b")));
        when(files.downloadVersion(11,1)).thenReturn(new com.medreport.file.FileAssetService.DownloadFile(
                "report.json",2,Files.newInputStream(path)));
        when(jdbc.update(contains("SET status='REPORTING'"), anyString(), anyString(), eq(9L), eq("READY"), eq(0))).thenReturn(0);
        assertThrows(com.medreport.common.BizException.class, () -> service.send(9, "SYSTEM"));
        verify(jdbc).update(contains("SET status='REPORTING'"), anyString(), anyString(), eq(9L), eq("READY"), eq(0));
        verify(sender, never()).send(any());
    }
}

