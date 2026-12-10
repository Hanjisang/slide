package com.medreport.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@Order(-200)
class InstitutionDatabaseBinding implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final String institutionCode;

    InstitutionDatabaseBinding(JdbcTemplate jdbc, @Value("${app.institution-code}") String institutionCode) {
        this.jdbc = jdbc;
        this.institutionCode = institutionCode;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!institutionCode.matches("[A-Z0-9][A-Z0-9_-]{0,63}")) {
            throw new IllegalStateException("Set INSTITUTION_CODE to a stable uppercase institution code");
        }
        jdbc.update("INSERT IGNORE INTO deployment_identity(id,institution_code) VALUES (1,?)", institutionCode);
        String stored = jdbc.queryForObject("SELECT institution_code FROM deployment_identity WHERE id=1", String.class);
        if (!institutionCode.equals(stored)) {
            throw new IllegalStateException("This database belongs to another institution. Use a dedicated database.");
        }
    }
}
