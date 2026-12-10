package com.medreport.config;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class InstitutionDatabaseBindingTest {
    @Test
    void permitsSameInstitutionAndRejectsDifferentOne() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject("SELECT institution_code FROM deployment_identity WHERE id=1", String.class))
                .thenReturn("HOSPITAL_A");
        assertDoesNotThrow(() -> new InstitutionDatabaseBinding(jdbc, "HOSPITAL_A").verifyDatabase());
        assertThrows(IllegalStateException.class, () -> new InstitutionDatabaseBinding(jdbc, "HOSPITAL_B").verifyDatabase());
    }

    @Test
    void invalidScopeCannotClaimDatabase() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        assertThrows(IllegalStateException.class, () -> new InstitutionDatabaseBinding(jdbc, "").verifyDatabase());
        verifyNoInteractions(jdbc);
    }
}
