package com.medreport.governance;

import com.medreport.common.BizException;
import com.medreport.medical.MedicalDataService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Pattern;

@Service
public class ValidationService {
    private final JdbcTemplate jdbc;
    private final MedicalDataService medicalDataService;

    public ValidationService(JdbcTemplate jdbc, MedicalDataService medicalDataService) {
        this.jdbc = jdbc;
        this.medicalDataService = medicalDataService;
    }

    @Transactional
    public boolean validate(String businessType, long businessId) {
        businessType = businessType.toUpperCase(Locale.ROOT);
        DataDefinition definition = definition(businessType);
        Map<String, Object> data = lockData(businessType, businessId);
        List<Map<String, Object>> active = jdbc.queryForList("""
                SELECT id,rule_id,status FROM validation_error
                WHERE business_type=? AND business_id=? AND status IN ('PENDING','FAILED','CORRECTED','IGNORED')
                ORDER BY id DESC FOR UPDATE
                """, businessType, businessId);
        Map<Long, Map<String, Object>> byRule = new HashMap<>();
        for (Map<String, Object> error : active) byRule.putIfAbsent(((Number) error.get("rule_id")).longValue(), error);
        Set<Object> stillFailing = new HashSet<>();
        List<Map<String, Object>> rules = jdbc.queryForList("SELECT * FROM validation_rule WHERE business_type=? AND enabled=1", businessType);
        int failures = 0;
        for (Map<String, Object> rule : rules) {
            String field = String.valueOf(rule.get("field_name"));
            Object value = lookup(data, field);
            String ruleType = String.valueOf(rule.get("rule_type"));
            String config = rule.get("rule_config") == null ? null : String.valueOf(rule.get("rule_config"));
            boolean passed = false;
            String message = String.valueOf(rule.get("error_message"));
            try {
                if (!data.containsKey(field)) throw new IllegalArgumentException("未知校验字段");
                passed = switch (ruleType) {
                    case "UNIQUE" -> unique(definition, field, value, businessId);
                    case "CROSS_FIELD" -> crossField(data, field, config);
                    case "CROSS_RECORD" -> crossRecord(businessType, data, field, value);
                    case "LAB_RANGE" -> labRange(businessType, data, field, config);
                    default -> passes(ruleType, value, config);
                };
            } catch (IllegalArgumentException | java.time.DateTimeException ex) {
                message = "校验规则配置或字段类型无效，请检查规则 " + rule.get("id");
            }
            if (!passed) {
                Map<String, Object> previous = byRule.get(((Number) rule.get("id")).longValue());
                String current = value == null ? null : String.valueOf(value);
                if (previous == null) jdbc.update("""
                        INSERT INTO validation_error(business_type,business_id,patient_id,field_name,current_value,rule_id,rule_type,error_message,status)
                        VALUES (?,?,?,?,?,?,?,?, 'PENDING')
                        """, businessType, businessId, businessType.equals("PATIENT") ? businessId : data.get("patient_id"), field,
                        current, rule.get("id"), ruleType, message);
                else {
                    stillFailing.add(previous.get("id"));
                    jdbc.update("UPDATE validation_error SET status='FAILED',current_value=?,error_message=? WHERE id=?",
                            current, message, previous.get("id"));
                }
                failures++;
            }
        }
        for (Map<String, Object> error : active) {
            if (!stillFailing.contains(error.get("id"))) {
                jdbc.update("UPDATE validation_error SET status='PASSED' WHERE id=?", error.get("id"));
            }
        }
        if (businessType.equals("PATIENT")) jdbc.update("UPDATE patient SET quality_status=? WHERE id=?", failures == 0 ? "PASSED" : "FAILED", businessId);
        return failures == 0;
    }

    public Map<String, Object> lockData(String businessType, long businessId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM " + definition(businessType).table() + " WHERE id=? FOR UPDATE", businessId);
        if (rows.isEmpty()) throw new BizException("待校验数据不存在");
        return rows.getFirst();
    }

    private record DataDefinition(String table, Set<String> fields) {}

    private DataDefinition definition(String businessType) {
        if ("PATHOLOGY_CASE".equalsIgnoreCase(businessType)) return new DataDefinition("pathology_case",
                Set.of("pathology_no","patient_id","visit_id","specimen_name","specimen_type_code","clinical_diagnosis","pathology_diagnosis","case_status"));
        MedicalDataService.Definition current = medicalDataService.definition(businessType);
        return new DataDefinition(current.table(), current.fields());
    }

    private boolean unique(DataDefinition definition, String field, Object value, long id) {
        if (value == null || String.valueOf(value).isBlank()) return true;
        if (!definition.fields().contains(field)) throw new IllegalArgumentException("UNIQUE 规则字段无效");
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM " + definition.table() + " WHERE " + field + "=? AND id<>?", Integer.class, value, id);
        return count == null || count == 0;
    }

    boolean crossField(Map<String, Object> data, String field, String config) {
        if (config == null || config.isBlank()) throw new IllegalArgumentException("缺少跨字段配置");
        String[] parts = config.split(",", 2);
        String operator = parts.length == 2 ? parts[0].trim() : "<=";
        String other = parts.length == 2 ? parts[1].trim() : parts[0].trim();
        if (!data.containsKey(other) || !Set.of("<=", "<", ">=", ">", "==", "=").contains(operator)) {
            throw new IllegalArgumentException("无效的跨字段配置");
        }
        Object left = lookup(data, field), right = lookup(data, other);
        if (left == null || right == null) return true;
        int compared;
        if (left instanceof Number && right instanceof Number) {
            compared = new BigDecimal(left.toString()).compareTo(new BigDecimal(right.toString()));
        } else if (left instanceof java.sql.Date || left instanceof java.sql.Timestamp
                || left instanceof LocalDate || left instanceof LocalDateTime) {
            compared = toDateTime(left).compareTo(toDateTime(right));
        } else if (left instanceof String a && right instanceof String b) {
            compared = a.compareTo(b);
        } else throw new IllegalArgumentException("无法比较字段类型");
        return switch (operator) { case "<=" -> compared <= 0; case "<" -> compared < 0; case ">=" -> compared >= 0;
            case ">" -> compared > 0; case "==", "=" -> compared == 0; default -> false; };
    }

    private LocalDateTime toDateTime(Object value) {
        return switch (value) {
            case LocalDate date -> date.atStartOfDay();
            case LocalDateTime dateTime -> dateTime;
            case java.sql.Date date -> date.toLocalDate().atStartOfDay();
            case java.sql.Timestamp timestamp -> timestamp.toLocalDateTime();
            default -> throw new IllegalArgumentException("无法转换日期字段");
        };
    }

    private boolean crossRecord(String businessType, Map<String, Object> data, String field, Object value) {
        if (!"PATIENT".equalsIgnoreCase(businessType) || !"gender".equalsIgnoreCase(field)) {
            throw new IllegalArgumentException("不支持的跨记录规则");
        }
        if (value == null) return true;
        Object patientNo = lookup(data, "patient_no");
        if (patientNo == null) return true;
        Integer inconsistent = jdbc.queryForObject("SELECT COUNT(*) FROM patient WHERE patient_no=? AND id<>? AND gender IS NOT NULL AND gender<>?",
                Integer.class, patientNo, data.get("id"), value);
        return inconsistent == null || inconsistent == 0;
    }

    private boolean labRange(String businessType, Map<String, Object> data, String field, String config) {
        if (!"LAB".equals(businessType) || !"result_value".equals(field)) {
            throw new IllegalArgumentException("检验参考范围规则只能用于检验结果");
        }
        String[] parts = requireConfig(config).split(",", -1);
        if (parts.length != 4 || parts[0].isBlank() || parts[1].isBlank()) {
            throw new IllegalArgumentException("检验参考范围需要配置项目编码、单位、下限和上限");
        }
        if (!parts[0].trim().equals(lookup(data, "item_code")) || !parts[1].trim().equals(lookup(data, "result_unit"))) return true;
        Object value = lookup(data, field);
        return inRange(value == null ? null : value.toString().trim(), parts[2] + "," + parts[3]);
    }

    public boolean passes(String ruleType, Object value, String config) {
        String text = value == null ? null : String.valueOf(value).trim();
        return switch (ruleType) {
            case "NOT_NULL" -> text != null && !text.isBlank();
            case "MIN" -> bound(text, config, true);
            case "MAX" -> bound(text, config, false);
            case "RANGE" -> inRange(text, config);
            case "REGEX" -> matches(text, requireConfig(config));
            case "ENUM" -> enumContains(text, requireConfig(config));
            case "DATE_RANGE" -> dateInRange(text, config);
            case "LENGTH" -> lengthInRange(text, config);
            default -> throw new IllegalArgumentException("未知校验类型");
        };
    }

    private Object lookup(Map<String, Object> data, String field) {
        for (Map.Entry<String, Object> entry : data.entrySet()) if (entry.getKey().equalsIgnoreCase(field)) return entry.getValue();
        return null;
    }

    private boolean empty(String text) { return text == null || text.isBlank(); }
    private String requireConfig(String config) {
        if (empty(config)) throw new IllegalArgumentException("缺少校验配置");
        return config.trim();
    }
    private boolean bound(String text, String config, boolean minimum) {
        BigDecimal limit = new BigDecimal(requireConfig(config));
        if (empty(text)) return true;
        int comparison = new BigDecimal(text).compareTo(limit);
        return minimum ? comparison >= 0 : comparison <= 0;
    }
    private boolean matches(String text, String config) {
        Pattern pattern = Pattern.compile(config);
        return empty(text) || pattern.matcher(text).matches();
    }
    private boolean enumContains(String text, String config) {
        List<String> values = Arrays.stream(config.split(",", -1)).map(String::trim).toList();
        if (values.contains("")) throw new IllegalArgumentException("枚举包含空值");
        return empty(text) || values.contains(text);
    }
    private String[] range(String config) {
        String[] bounds = requireConfig(config).split(",", -1);
        if (bounds.length != 2) throw new IllegalArgumentException("范围需要上下界");
        return bounds;
    }
    private boolean inRange(String text, String config) {
        String[] p = range(config);
        BigDecimal min = new BigDecimal(p[0].trim()), max = new BigDecimal(p[1].trim());
        if (min.compareTo(max) > 0) throw new IllegalArgumentException("范围上下界颠倒");
        if (empty(text)) return true;
        BigDecimal value = new BigDecimal(text);
        return value.compareTo(min) >= 0 && value.compareTo(max) <= 0;
    }
    private boolean dateInRange(String text, String config) {
        String[] p = range(config);
        LocalDate min = LocalDate.parse(p[0].trim()), max = LocalDate.parse(p[1].trim());
        if (min.isAfter(max)) throw new IllegalArgumentException("日期范围上下界颠倒");
        if (empty(text)) return true;
        LocalDate value = text.length() == 10 ? LocalDate.parse(text) : LocalDateTime.parse(text.replace(' ', 'T')).toLocalDate();
        return !value.isBefore(min) && !value.isAfter(max);
    }
    private boolean lengthInRange(String text, String config) {
        String[] p = requireConfig(config).split(",", 2);
        int min = Integer.parseInt(p[0].trim()), max = p.length == 1 ? min : Integer.parseInt(p[1].trim());
        if (min < 0 || min > max) throw new IllegalArgumentException("长度范围无效");
        return empty(text) || (text.length() >= min && text.length() <= max);
    }
}
