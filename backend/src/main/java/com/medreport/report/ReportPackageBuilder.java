package com.medreport.report;

import com.medreport.common.BizException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import java.time.LocalDateTime;

import java.util.*;

@Component
public class ReportPackageBuilder {
    private final JdbcTemplate jdbc;
    public ReportPackageBuilder(JdbcTemplate jdbc){this.jdbc=jdbc;}

    static final Map<String, String> DATASETS = Map.of(
            "PATIENT", "patient created_at", "VISIT", "visit admission_time",
            "DIAGNOSIS", "diagnosis diagnosis_time", "LAB", "lab_result result_time",
            "EXAM", "exam_result exam_time", "OPERATION", "medical_operation operation_time",
            "MEDICATION", "medication start_time", "PATHOLOGY", "pathology_case created_at");

    public Iterable<Map<String,Object>> buildPeriod(String dataset, LocalDateTime from, LocalDateTime until) {
        return buildPeriod(dataset,from,until,"");
    }

    public Iterable<Map<String,Object>> buildPeriod(String dataset, LocalDateTime from, LocalDateTime until,String source) {
        String definition = DATASETS.get(dataset);
        if (definition == null || from == null || until == null || !from.isBefore(until)) {
            throw new BizException("上报计划需要有效的数据集和统计周期");
        }
        String[] columns = definition.split(" ");
        String filter = source.isBlank() ? "" : "PATHOLOGY".equals(dataset)
                ? " AND patient_id IN (SELECT id FROM patient WHERE source_system=?)" : " AND source_system=?";
        String query = "SELECT * FROM " + columns[0] + " WHERE " + columns[1] + ">=? AND "
                + columns[1] + "<? AND id>?" + filter + " ORDER BY id LIMIT 500";
        return () -> new Iterator<>() {
            private Iterator<Map<String,Object>> page = Collections.emptyIterator();
            private long after;
            private boolean finished;

            @Override public boolean hasNext() {
                if (page.hasNext()) return true;
                if (finished) return false;
                var records = source.isBlank() ? jdbc.queryForList(query, from, until, after) : jdbc.queryForList(query,from,until,after,source);
                finished = records.size() < 500;
                page = records.iterator();
                if (!page.hasNext() && after == 0) throw new BizException("统计周期内没有可上报数据");
                return page.hasNext();
            }

            @Override public Map<String,Object> next() {
                if (!hasNext()) throw new NoSuchElementException();
                var record = page.next();
                after = ((Number) record.get("id")).longValue();
                validatePeriodRecord(dataset, record);
                return record;
            }
        };
    }

    private void validatePeriodRecord(String dataset, Map<String,Object> record) {
        String businessType = "PATHOLOGY".equals(dataset) ? "PATHOLOGY_CASE" : dataset;
        if ("DIAGNOSIS".equals(dataset)) requireStandard(record);
        Object id = record.get("id");
        Object patientId = "PATIENT".equals(dataset) ? id : record.get("patient_id");
        if (patientId != null && !"PASSED".equals(jdbc.queryForObject("SELECT quality_status FROM patient WHERE id=?", String.class, patientId))) {
            throw new BizException("数据记录 " + id + " 关联的患者未通过质量校验");
        }
        Integer errors = jdbc.queryForObject("""
                SELECT COUNT(*) FROM validation_error
                WHERE ((business_type=? AND business_id=?) OR (business_type='PATIENT' AND business_id=?))
                AND status IN ('PENDING','FAILED','CORRECTED','IGNORED')
                """, Integer.class, businessType, id, patientId);
        if (errors != null && errors > 0) throw new BizException("数据记录 " + id + " 存在未通过的质量校验");
    }

    private void requireStandard(Map<String,Object> row) {
        Integer count=jdbc.queryForObject("""
            SELECT COUNT(*) FROM clean_result r JOIN diagnosis d ON d.id=r.business_id
            WHERE d.id=? AND r.status IN ('PASSED','INVALID')
              AND BINARY d.diagnosis_code=BINARY JSON_UNQUOTE(JSON_EXTRACT(r.output_data,'$.diagnosis_code'))
              AND BINARY d.diagnosis_name=BINARY JSON_UNQUOTE(JSON_EXTRACT(r.output_data,'$.diagnosis_name'))
              AND d.source_system=r.source_code AND d.source_id=JSON_UNQUOTE(JSON_EXTRACT(r.output_data,'$.source_id'))
            """,Integer.class,row.get("id"));
        if(count!=null && count>0) return;
        // Historical originals remain untouched. Only a reviewed projection of this exact version is usable.
        var approved=jdbc.queryForList("""
            SELECT output_data->>'$.diagnosis_code' code,output_data->>'$.diagnosis_name' name
            FROM clean_result WHERE status='LEGACY' AND business_id=?
            AND BINARY (raw_data->>'$.source_system')=BINARY ?
            AND BINARY (raw_data->>'$.source_id')=BINARY ?
            AND BINARY (raw_data->>'$.diagnosis_code')=BINARY ?
            AND BINARY (raw_data->>'$.diagnosis_name')=BINARY ?
            ORDER BY id DESC LIMIT 1
            """,row.get("id"),row.get("source_system"),row.get("source_id"),row.get("diagnosis_code"),row.get("diagnosis_name"));
        if(approved.isEmpty()) throw new BizException("诊断编码转换未核准，请核对来源及标准编码");
        row.put("diagnosis_code",approved.getFirst().get("code"));
        row.put("diagnosis_name",approved.getFirst().get("name"));
    }

    public List<Map<String,Object>> project(List<Map<String,Object>> records, List<Map<String,Object>> fields, String dataset) {
        if ("PATHOLOGY_PACKAGE".equals(dataset)) return records;
        if (fields.isEmpty()) throw new BizException("规范未配置启用的上报字段");
        List<Map<String,Object>> result = new ArrayList<>();
        for (Map<String,Object> record : records) {
            Map<String,Object> source = record;
            if ("PATHOLOGY".equals(dataset) && record.get("pathology") instanceof Map<?,?> nested) {
                source = new LinkedHashMap<>();
                for (var entry : nested.entrySet()) source.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            Map<String,Object> output = new LinkedHashMap<>();
            for (var field : fields) {
                String code = String.valueOf(field.get("field_code"));
                if (!dataset.equals(field.get("dataset_code"))) throw new BizException("字段数据集与上报数据集不符");
                String key = Objects.toString(field.get("source_expression"), code);
                if (!key.matches("[a-z][a-z0-9_]*") || !source.containsKey(key)) {
                    throw new BizException("上报字段 " + code + " 的来源字段无效");
                }
                Object value = source.get(key);
                if (value == null || value.toString().isBlank()) value = field.get("default_value");
                if (value == null || value.toString().isBlank()) {
                    if (numericFlag(field.get("required"))) throw new BizException("上报字段 " + code + " 缺少必填值");
                    output.put(code, null);
                    continue;
                }
                try {
                    Object original=value;
                    value = convertField(value, field);
                    if ("DIAGNOSIS".equals(dataset) && Set.of("diagnosis_code","diagnosis_name").contains(key)
                            && !original.equals(value)) throw new BizException("禁止二次改写诊断编码转换结果");
                } catch (IllegalArgumentException | java.time.DateTimeException | ArithmeticException e) {
                    throw new BizException("上报字段 " + code + " 的值或格式配置无效");
                }
                if (field.get("max_length") instanceof Number max && value.toString().length() > max.intValue()) {
                    throw new BizException("上报字段 " + code + " 超出长度限制");
                }
                output.put(code, value);
            }
            result.add(output);
        }
        return result;
    }

    private Object convertField(Object value, Map<String,Object> field) {
        String text = value.toString();
        text = switch (Objects.toString(field.get("transform_type"), "")) {
            case "", "NONE" -> text;
            case "TRIM" -> text.trim();
            case "UPPERCASE" -> text.toUpperCase(Locale.ROOT);
            case "LOWERCASE" -> text.toLowerCase(Locale.ROOT);
            default -> throw new IllegalArgumentException();
        };
        String dictionary = Objects.toString(field.get("dictionary_type"), "");
        if (dictionary.contains(",")) {
            if (!Arrays.asList(dictionary.split(",")).contains(text)) throw new IllegalArgumentException();
        } else if (field.get("dictionary_snapshot") instanceof Map<?,?> snapshot) {
            if (!(snapshot.get(text) instanceof String translated)) throw new IllegalArgumentException();
            text = translated;
        } else if (!dictionary.isBlank()) {
            List<String> mapped = jdbc.queryForList("""
                    SELECT i.target_value FROM dictionary_item i JOIN dictionary d ON d.id=i.dictionary_id
                    WHERE d.dict_type=? AND i.source_value=? AND d.enabled=1 AND i.enabled=1
                    """, String.class, dictionary, text);
            if (mapped.size() != 1) throw new IllegalArgumentException();
            text = mapped.getFirst();
        }
        String pattern = Objects.toString(field.get("format_pattern"), "");
        return switch (Objects.toString(field.get("data_type"), "STRING")) {
            case "STRING" -> text;
            case "INTEGER" -> new java.math.BigDecimal(text).toBigIntegerExact();
            case "NUMBER", "DECIMAL" -> new java.math.BigDecimal(text);
            case "DATE" -> java.time.LocalDate.parse(text).format(dateFormat(pattern, "uuuu-MM-dd"));
            case "DATETIME" -> java.time.LocalDateTime.parse(text.replace(' ', 'T')).format(dateFormat(pattern, "uuuu-MM-dd'T'HH:mm:ss"));
            default -> throw new IllegalArgumentException();
        };
    }

    private java.time.format.DateTimeFormatter dateFormat(String pattern, String fallback) {
        return java.time.format.DateTimeFormatter.ofPattern(pattern.isBlank() ? fallback : pattern, Locale.ROOT);
    }

    private boolean numericFlag(Object flag) {
        return Boolean.TRUE.equals(flag) || (flag instanceof Number number && number.intValue() == 1);
    }

    public List<Map<String,Object>> build(String reportType,List<Long> selectedIds){
        String type=reportType.toUpperCase(Locale.ROOT);
        if("PATIENT".equals(type))return patients(selectedIds);
        if(!Set.of("PATHOLOGY","PATHOLOGY_PACKAGE").contains(type))throw new BizException("不支持的上报业务类型: "+type);
        List<Long> ids=selectedIds==null?List.of():selectedIds;
        String sql="SELECT c.*,p.quality_status,p.name patient_name FROM pathology_case c LEFT JOIN patient p ON p.id=c.patient_id";
        List<Map<String,Object>> cases;
        if(ids.isEmpty())cases=jdbc.queryForList(sql+" ORDER BY c.id");
        else{String placeholders=String.join(",",Collections.nCopies(ids.size(),"?"));cases=jdbc.queryForList(sql+" WHERE c.id IN ("+placeholders+") ORDER BY c.id",ids.toArray());}
        if(cases.isEmpty())throw new BizException("没有选择可上报的病理病例");
        List<Map<String,Object>> result=new ArrayList<>();
        for(Map<String,Object> pathology:cases){long caseId=((Number)pathology.get("id")).longValue();Long patientId=pathology.get("patient_id") instanceof Number n?n.longValue():null;
            if(patientId!=null&&!"PASSED".equals(pathology.get("quality_status")))throw new BizException("病例 "+pathology.get("pathology_no")+" 的患者质量状态未通过");
            int errors=jdbc.queryForObject("SELECT COUNT(*) FROM validation_error WHERE ((business_type='PATHOLOGY_CASE' AND business_id=?) OR (business_type='PATIENT' AND business_id=?)) AND status IN ('PENDING','FAILED','CORRECTED','IGNORED')",Integer.class,caseId,patientId);
            if(errors>0)throw new BizException("病例 "+pathology.get("pathology_no")+" 存在未处理质量异常");
            List<Map<String,Object>> slides=jdbc.queryForList("SELECT * FROM slide_file WHERE case_id=? AND deleted=0 AND status IN ('READY','ARCHIVED') ORDER BY id",caseId);
            if("PATHOLOGY_PACKAGE".equals(type)&&slides.isEmpty())throw new BizException("病例 "+pathology.get("pathology_no")+" 没有 READY 切片");
            Map<String,Object> item=new LinkedHashMap<>();item.put("id",caseId);item.put("pathology",pathology);item.put("slides",slides);
            item.put("patient",patientId==null?Map.of():one("SELECT * FROM patient WHERE id=?",patientId));
            item.put("visits",patientId==null?List.of():jdbc.queryForList("SELECT * FROM visit WHERE patient_id=? ORDER BY id",patientId));
            var diagnoses=patientId==null?List.<Map<String,Object>>of():jdbc.queryForList("SELECT * FROM diagnosis WHERE patient_id=? ORDER BY id",patientId);
            diagnoses.forEach(row->validatePeriodRecord("DIAGNOSIS",row));
            item.put("diagnoses",diagnoses);result.add(item);}
        return result;
    }

    public List<Map<String,Object>> pendingCases(){return jdbc.queryForList("""
            SELECT c.id,c.pathology_no,c.specimen_name,c.specimen_type_code,c.pathology_diagnosis,p.name patient_name,
              p.quality_status,COUNT(s.id) slide_count,
              CASE WHEN EXISTS(SELECT 1 FROM report_record r JOIN report_batch b ON b.id=r.batch_id WHERE r.business_type IN ('PATHOLOGY','PATHOLOGY_PACKAGE') AND r.business_id=c.id AND b.status='SUCCESS') THEN 'REPORTED' ELSE 'PENDING' END report_status
            FROM pathology_case c LEFT JOIN patient p ON p.id=c.patient_id LEFT JOIN slide_file s ON s.case_id=c.id AND s.deleted=0 AND s.status IN ('READY','ARCHIVED')
            GROUP BY c.id,p.name,p.quality_status ORDER BY c.id DESC
            """);}

    private List<Map<String,Object>> patients(List<Long> selectedIds){
        List<Long> ids=selectedIds==null?List.of():selectedIds;
        String sql="SELECT p.* FROM patient p";
        List<Map<String,Object>> rows;
        if(ids.isEmpty()){
            rows=jdbc.queryForList(sql+" WHERE p.quality_status='PASSED' AND NOT EXISTS\n"+
                    "(SELECT 1 FROM validation_error e WHERE e.business_type='PATIENT' AND e.business_id=p.id AND e.status IN ('PENDING','FAILED','CORRECTED','IGNORED')) ORDER BY p.id");
        }else{
            // The UI selects pathology-case ids. Resolve those to patients so a PATIENT
            // report job honours the user's selection instead of silently reporting all patients.
            String placeholders=String.join(",",Collections.nCopies(ids.size(),"?"));
            rows=jdbc.queryForList(sql+" WHERE p.id IN (SELECT DISTINCT patient_id FROM pathology_case WHERE id IN ("+placeholders+") AND patient_id IS NOT NULL)"+
                    " AND p.quality_status='PASSED' AND NOT EXISTS\n"+
                    "(SELECT 1 FROM validation_error e WHERE e.business_type='PATIENT' AND e.business_id=p.id AND e.status IN ('PENDING','FAILED','CORRECTED','IGNORED')) ORDER BY p.id",ids.toArray());
        }
        if(rows.isEmpty())throw new BizException("没有符合质量要求的待上报数据");
        return rows;
    }
    private Map<String,Object> one(String sql,Object...args){List<Map<String,Object>> rows=jdbc.queryForList(sql,args);return rows.isEmpty()?Map.of():rows.getFirst();}
}
