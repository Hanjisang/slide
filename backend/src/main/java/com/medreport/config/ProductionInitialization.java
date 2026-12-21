package com.medreport.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;

@Component
@Order(-60)
class ProductionInitialization implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final Environment environment;
    private final String password;
    private final String admin;
    @org.springframework.beans.factory.annotation.Autowired
    private com.medreport.report.DeliveryOrigin deliveryOrigin;

    ProductionInitialization(JdbcTemplate jdbc, Environment environment,
                             @Value("${app.bootstrap-admin-password:}") String password,
                             @Value("${app.bootstrap-admin-username:admin}") String admin) {
        this.jdbc = jdbc;
        this.environment = environment;
        this.password = password;
        this.admin = admin;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!environment.acceptsProfiles(Profiles.of("demo")) && !args.containsOption("migrate-storage-target")
                && !args.containsOption("relocate-file-target")) {
            var knownAccounts = jdbc.queryForList("SELECT id,username,password_hash FROM sys_user WHERE enabled=1 AND username IN ('admin','operator','viewer')");
            var bcrypt = new BCryptPasswordEncoder();
            for (var account : knownAccounts) {
                String legacy = switch (String.valueOf(account.get("username"))) {
                    case "admin" -> "Admin@123";
                    case "operator" -> "Operator@123";
                    default -> "Viewer@123";
                };
                if (bcrypt.matches(legacy, String.valueOf(account.get("password_hash")))) {
                    if ("admin".equals(admin) && "admin".equals(account.get("username")) && password.length() >= 16
                            && password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 72) {
                        jdbc.update("UPDATE sys_user SET password_hash=? WHERE id=? AND password_hash=?",
                                bcrypt.encode(password),account.get("id"),account.get("password_hash"));
                    } else {
                        jdbc.update("UPDATE sys_user SET enabled=0 WHERE id=? AND password_hash=?",
                                account.get("id"),account.get("password_hash"));
                    }
                }
            }
            if (jdbc.queryForObject("SELECT COUNT(*) FROM sys_user WHERE role='ADMIN' AND enabled=1", Integer.class) == 0) {
                if (admin.isBlank() || admin.length() > 64 || password.length() < 16
                        || password.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 72) {
                    throw new IllegalStateException("A fresh database needs a secret BOOTSTRAP_ADMIN_PASSWORD of 16 or more characters");
                }
                jdbc.update("INSERT IGNORE INTO sys_user(username,password_hash,display_name,role,enabled) VALUES (?,?,?,'ADMIN',1)",
                        admin, new BCryptPasswordEncoder().encode(password), "系统管理员");
                if (jdbc.queryForObject("SELECT COUNT(*) FROM sys_user WHERE role='ADMIN' AND enabled=1", Integer.class) == 0) {
                    throw new IllegalStateException("Bootstrap administrator name already belongs to a disabled or non-admin account");
                }
            }
            jdbc.update("""
                    UPDATE collect_task t JOIN data_source_config d ON d.id=t.data_source_id
                    SET t.enabled=0 WHERE d.code='MOCK_HIS' AND t.enabled=1
                    """);
            jdbc.update("UPDATE data_source_config SET enabled=0 WHERE code='MOCK_HIS' AND enabled=1");
            jdbc.update("UPDATE report_spec SET enabled=0 WHERE demo=1 AND enabled=1");
            jdbc.update("""
                    UPDATE report_plan p LEFT JOIN report_spec s ON s.id=p.spec_id
                    LEFT JOIN report_template t ON t.id=p.template_id
                    SET p.enabled=0 WHERE p.enabled=1 AND (s.demo=1 OR t.endpoint LIKE '%/api/mock-report/%'
                        OR t.endpoint LIKE '%/api/mock-resumable%')
                    """);
        }
        deliveryOrigin.suspendHistoricalRetries();
        createStorageTarget("默认文件存储", "HOT");
        createStorageTarget("默认文件归档", "ARCHIVE");
        createStorageTarget("默认文件备份", "BACKUP");
        // An unbound historical slide may still belong to the original S3 bucket.
        // Only the explicit legacy workflow may bind such rows while S3 targets exist.
        if (args.containsOption("migrate-storage-target") || environment.getProperty("app.legacy-storage-read", Boolean.class, false)
                || jdbc.queryForObject("SELECT COUNT(*) FROM storage_target WHERE storage_type='S3'", Long.class) == 0) {
            Long hotId = jdbc.queryForObject("SELECT id FROM storage_target WHERE storage_class='HOT' AND enabled=1 ORDER BY id LIMIT 1", Long.class);
            jdbc.update("UPDATE slide_file SET storage_target_id=?,storage_class='HOT' WHERE storage_target_id IS NULL", hotId);
        }
    }

    private void createStorageTarget(String name, String storageClass) {
        if (jdbc.queryForObject("SELECT COUNT(*) FROM storage_target WHERE storage_type='FILE' AND storage_class=?", Integer.class, storageClass) == 0) {
            jdbc.update("""
                    INSERT INTO storage_target(name,storage_type,bucket,base_path,storage_class,mount_alias,enabled)
                    VALUES (?,'FILE','','',?,?,1)
                    """, name, storageClass, "HOT".equals(storageClass) ? "LEGACY" : storageClass);
        }
    }
}
