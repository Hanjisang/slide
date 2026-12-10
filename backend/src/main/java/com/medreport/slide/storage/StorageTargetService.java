package com.medreport.slide.storage;

import com.medreport.common.BizException;
import com.medreport.security.SecretCipher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Service
public class StorageTargetService {
    private final JdbcTemplate jdbc;
    private final SecretCipher cipher;

    public StorageTargetService(JdbcTemplate jdbc, SecretCipher cipher) {
        this.jdbc = jdbc;
        this.cipher = cipher;
    }

    public StorageTarget find(long id) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM storage_target WHERE id=?", id);
        if (rows.isEmpty()) throw new BizException("存储目标不存在");
        return map(rows.getFirst());
    }

    public StorageTarget requireClass(String storageClass) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM storage_target WHERE storage_class=? AND enabled=1 AND storage_type='FILE' ORDER BY (mount_alias=storage_class) DESC,id LIMIT 1",
                storageClass.toUpperCase(Locale.ROOT));
        if (rows.isEmpty()) throw new BizException("未配置可用的 " + storageClass + " 存储目标");
        return map(rows.getFirst());
    }

    public List<Map<String, Object>> listSafe() {
        return jdbc.queryForList("""
                SELECT id,name,storage_type,endpoint,bucket,base_path,storage_class,mount_alias,enabled,created_at,updated_at
                FROM storage_target ORDER BY id
                """);
    }

    public long save(Long id, Map<String, Object> body) {
        String name = text(body, "name");
        String type = text(body, "storageType").toUpperCase(Locale.ROOT);
        String storageClass = text(body, "storageClass").toUpperCase(Locale.ROOT);
        if (!"FILE".equals(type)) throw new BizException("新配置仅支持 FILE，旧 S3 目标用于迁移读取");
        if (!List.of("HOT", "ARCHIVE", "BACKUP", "TEST").contains(storageClass)) throw new BizException("存储等级无效");
        String alias = String.valueOf(body.getOrDefault("mountAlias", "LEGACY"));
        if (!List.of("LEGACY", "ARCHIVE", "BACKUP").contains(alias)) throw new BizException("未知的存储挂载别名");
        if (!"LEGACY".equals(alias) && !alias.equals(storageClass)) throw new BizException("挂载别名与存储等级不一致");
        String endpoint = null;
        String bucket = "";
        String accessKey = body.get("accessKey") == null ? null : String.valueOf(body.get("accessKey"));
        String secretKey = body.get("secretKey") == null ? null : String.valueOf(body.get("secretKey"));
        boolean enabled = bool(body.getOrDefault("enabled", true));
        if (id == null) {
            jdbc.update("""
                    INSERT INTO storage_target(name,storage_type,endpoint,access_key_encrypted,secret_key_encrypted,bucket,base_path,storage_class,mount_alias,enabled)
                    VALUES (?,?,?,?,?,?,?,?,?,?)
                    """, name, type, endpoint, cipher.encrypt(accessKey), cipher.encrypt(secretKey), bucket,
                    body.getOrDefault("basePath", ""), storageClass, alias, enabled);
            return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        }
        Map<String, Object> current = jdbc.queryForMap("SELECT storage_type,storage_class,access_key_encrypted,secret_key_encrypted,mount_alias FROM storage_target WHERE id=?", id);
        if (!"FILE".equals(current.get("storage_type"))) throw new BizException("旧目标必须通过迁移工具切换");
        if (!"LEGACY".equals(current.get("mount_alias")) && !storageClass.equals(current.get("storage_class"))) {
            throw new BizException("独立挂载的存储等级不可修改");
        }
        if (body.containsKey("mountAlias") && !alias.equals(current.get("mount_alias"))) {
            throw new BizException("已创建目标的挂载不可直接修改，请创建新目标并复制数据");
        }
        jdbc.update("""
                UPDATE storage_target SET name=?,storage_type=?,endpoint=?,access_key_encrypted=?,secret_key_encrypted=?,bucket=?,base_path=?,storage_class=?,enabled=? WHERE id=?
                """, name, type, endpoint,
                accessKey == null || accessKey.isBlank() ? current.get("access_key_encrypted") : cipher.encrypt(accessKey),
                secretKey == null || secretKey.isBlank() ? current.get("secret_key_encrypted") : cipher.encrypt(secretKey),
                bucket, body.getOrDefault("basePath", ""), storageClass, enabled, id);
        return id;
    }

    private StorageTarget map(Map<String, Object> row) {
        return new StorageTarget(((Number) row.get("id")).longValue(), String.valueOf(row.get("name")),
                String.valueOf(row.get("storage_type")), String.valueOf(row.get("endpoint")),
                "S3".equals(row.get("storage_type")) ? cipher.decrypt((String) row.get("access_key_encrypted")) : null,
                "S3".equals(row.get("storage_type")) ? cipher.decrypt((String) row.get("secret_key_encrypted")) : null,
                String.valueOf(row.get("bucket")), row.get("base_path") == null ? "" : String.valueOf(row.get("base_path")),
                String.valueOf(row.get("storage_class")), bool(row.get("enabled")), String.valueOf(row.getOrDefault("mount_alias","LEGACY")));
    }

    private String text(Map<String, Object> body, String key) {
        String value = body.get(key) == null ? "" : String.valueOf(body.get(key)).trim();
        if (value.isEmpty()) throw new BizException(key + " 不能为空");
        return value;
    }

    private boolean bool(Object value) {
        return value instanceof Boolean b ? b : value instanceof Number n ? n.intValue() != 0 : Boolean.parseBoolean(String.valueOf(value));
    }
}
