package com.medreport.report;

import com.medreport.auth.AuthInterceptor;
import com.medreport.auth.PermissionService;
import com.medreport.auth.TokenService;
import com.medreport.common.GlobalExceptionHandler;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ReportAuthorizationTest {
    @Test
    void generationRoleCannotCreateSendJobOrInvokeSendEndpoints() throws Exception {
        var tokens = new TokenService();
        var token = tokens.issue(1, "generator", "GENERATOR");
        var permissions = mock(PermissionService.class);
        when(permissions.hasAny("GENERATOR", new String[]{"REPORT_GENERATE"})).thenReturn(true);
        var sender = mock(ReportSender.class);
        var jdbc = mock(JdbcTemplate.class);
        var legacy = new ReportService(jdbc, List.of(), List.of(sender), null, null, null, null, "");
        var gateway = spy(new ReportGatewayService(jdbc, null, List.of(), null, null, null, legacy, null));
        var mvc = MockMvcBuilders.standaloneSetup(new ReportJobController(gateway, permissions))
                .addInterceptors(new AuthInterceptor(tokens, permissions)).setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(post("/api/report-jobs").header("Authorization", "Bearer " + token).contentType("application/json")
                .content("{\"specId\":1,\"caseIds\":[1],\"executionMode\":\"GENERATE_AND_SEND\"}")).andExpect(status().isForbidden());
        mvc.perform(post("/api/report-jobs").header("Authorization", "Bearer " + token).contentType("application/json")
                .content("{\"specId\":1,\"caseIds\":[1]}")).andExpect(status().isBadRequest());
        mvc.perform(post("/api/report-jobs/1/send").header("Authorization", "Bearer " + token)).andExpect(status().isForbidden());
        verifyNoInteractions(jdbc, sender);
    }

    @Test
    void precheckUsesAuthenticatedIdentityAndRejectsForeignIssue() throws Exception {
        var tokens = new TokenService();
        var token = tokens.issue(2, "verified-operator", "ADMIN");
        var permissions = new PermissionService(null);
        var jdbc = mock(JdbcTemplate.class);
        var gateway = spy(new ReportGatewayService(jdbc, null, List.of(), null, null, null, null, null));
        doReturn(3L).when(gateway).precheck(1, "verified-operator");
        var mvc = MockMvcBuilders.standaloneSetup(new ReportJobController(gateway, permissions), new ReportPrecheckController(gateway, jdbc))
                .addInterceptors(new AuthInterceptor(tokens, permissions)).setControllerAdvice(new GlobalExceptionHandler()).build();
        mvc.perform(post("/api/report-jobs/1/precheck").header("Authorization", "Bearer " + token)
                .header("X-User", "spoof")).andExpect(status().isOk());
        verify(gateway).precheck(1, "verified-operator");
        when(jdbc.queryForList(anyString(), eq(3L), eq(7L))).thenReturn(List.<Map<String, Object>>of());
        mvc.perform(post("/api/report-prechecks/3/issues/7/ignore").header("Authorization", "Bearer " + token)
                .contentType("application/json").content("{}")).andExpect(status().isBadRequest());
        verify(jdbc, never()).update(anyString(), any(Object[].class));
    }
}
