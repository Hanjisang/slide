package com.medreport.security;

import com.medreport.auth.RequirePermission;
import com.medreport.common.ApiResponse;
import com.medreport.common.BizException;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Component
@Order(-55)
public class CredentialChecks implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final SecretCipher cipher;

    public CredentialChecks(JdbcTemplate jdbc, SecretCipher cipher) {
        this.jdbc = jdbc;
        this.cipher = cipher;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (args.containsOption("migrate-storage-target") || args.containsOption("relocate-file-target")) return;
        for (var row : jdbc.queryForList("SELECT id,password_encrypted,credential_status FROM data_source_config")) {
            if (!"READY".equals(sourceStatus(row))) persist("data_source_config", row, "RECONFIGURE_REQUIRED");
            else if ("UNVERIFIED".equals(row.get("credential_status"))) persist("data_source_config", row, "READY");
        }
        for (var row : jdbc.queryForList("""
                SELECT id,auth_type,password_encrypted,token_encrypted FROM report_endpoint
                """)) {
            persist("report_endpoint", row, endpointStatus(row));
        }
        for (var row : jdbc.queryForList("""
                SELECT id,access_key_encrypted,secret_key_encrypted FROM storage_target WHERE storage_type='S3'
                """)) {
            String status = decryptable(row.get("access_key_encrypted")) && decryptable(row.get("secret_key_encrypted"))
                    ? "READY" : "RECONFIGURE_REQUIRED";
            persist("storage_target", row, status);
        }
    }

    private void persist(String table, Map<String,Object> row, String status) {
        jdbc.update("UPDATE " + table + " SET credential_status=? WHERE id=? AND credential_status<>?",
                status, row.get("id"), status);
    }

    public String sourceStatus(Map<String,Object> row) {
        return decryptable(row.get("password_encrypted")) ? "READY" : "RECONFIGURE_REQUIRED";
    }

    private String endpointStatus(Map<String,Object> row) {
        String auth = Objects.toString(row.get("auth_type"), "NONE");
        if (!"NONE".equalsIgnoreCase(auth) || present(row.get("password_encrypted")) || present(row.get("token_encrypted"))) {
            // This sender has no resolver for references or legacy credential values.
            return "RECONFIGURE_REQUIRED";
        }
        return "READY";
    }

    public void requireUsableEndpoint(String endpoint) {
        if (endpoint == null || endpoint.isBlank()) return;
        String normalized = endpoint.replaceFirst("/+$", "");
        for (var row : jdbc.queryForList("""
                SELECT id,auth_type,password_encrypted,token_encrypted FROM report_endpoint
                WHERE TRIM(TRAILING '/' FROM endpoint_url)=?
                """, normalized)) {
            if (!"READY".equals(endpointStatus(row))) {
                throw new BizException(409, "接收端凭据必须核对并完成重新配置，配置编号 " + row.get("id"));
            }
        }
    }

    public void requireUsableSource(Map<String,Object> source) {
        if (!"READY".equals(sourceStatus(source))) {
            throw new BizException(409, "数据源凭据无法使用当前密钥读取，请重新配置并验证连接");
        }
    }

    public List<Map<String,Object>> inventory() {
        var result = new ArrayList<Map<String,Object>>();
        result.addAll(jdbc.queryForList("""
                SELECT 'DATA_SOURCE' AS config_type,id,name,credential_status
                FROM data_source_config WHERE credential_status IN ('RECONFIGURE_REQUIRED','UNVERIFIED','PENDING_TEST')
                """));
        result.addAll(jdbc.queryForList("""
                SELECT 'REPORT_ENDPOINT' AS config_type,id,name,credential_status
                FROM report_endpoint WHERE credential_status='RECONFIGURE_REQUIRED'
                """));
        result.addAll(jdbc.queryForList("""
                SELECT 'S3' AS config_type,id,name,credential_status FROM storage_target
                WHERE storage_type='S3' AND credential_status='RECONFIGURE_REQUIRED'
                """));
        return result;
    }

    private boolean present(Object value) {
        return value != null && !value.toString().isBlank();
    }

    private boolean decryptable(Object value) {
        if (!present(value)) return true;
        try {
            cipher.decrypt(value.toString());
            return true;
        } catch (BizException invalid) {
            return false;
        }
    }
}

@RestController
class CredentialInventoryController {
    private final CredentialChecks checks;

    CredentialInventoryController(CredentialChecks checks) {
        this.checks = checks;
    }

    @GetMapping("/api/system/credential-inventory")
    @RequirePermission("SYSTEM_CONFIG")
    public ApiResponse<List<Map<String,Object>>> inventory() {
        return ApiResponse.ok(checks.inventory());
    }
}
