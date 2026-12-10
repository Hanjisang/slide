package com.medreport.security;

import com.medreport.common.BizException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CredentialChecksTest {
    @Test
    void distinguishesUnreadableCiphertextWithoutExposingPlaintext() throws Exception {
        var old = new SecretCipher("old-test-secret".repeat(3), false, "servlet", true);
        var current = new SecretCipher("new-test-secret".repeat(3), false, "servlet", true);
        var jdbc = mock(JdbcTemplate.class);
        var checks = new CredentialChecks(jdbc, current);
        var historical = Map.<String,Object>of("password_encrypted", old.encrypt("fixture"));
        assertEquals("RECONFIGURE_REQUIRED", checks.sourceStatus(historical));
        assertThrows(BizException.class, () -> checks.requireUsableSource(historical));
        assertDoesNotThrow(() -> checks.requireUsableSource(Map.of("password_encrypted", current.encrypt("fixture"))));
        when(jdbc.queryForList(anyString(), eq("https://receiver.example/report")))
                .thenReturn(List.of(Map.of("id", 2, "auth_type", "TOKEN", "token_encrypted", "fixture-reference")));
        assertThrows(BizException.class, () -> checks.requireUsableEndpoint("https://receiver.example/report/"));
    }
}
