package com.medreport.governance;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medreport.common.BizException;
import com.medreport.medical.MedicalDataService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.*;
import java.time.format.*;
import java.util.*;

@Service
public class DiagnosisCleaning {
    private final JdbcTemplate db;
    private final MedicalDataService medical;
    private final ValidationService validation;
    private final MappingEngine mapping;
    private final ObjectMapper json;

    DiagnosisCleaning(JdbcTemplate db, MedicalDataService medical, ValidationService validation,
                      MappingEngine mapping, ObjectMapper json) {
        this.db=db;
        this.medical=medical;
        this.validation=validation;
        this.mapping=mapping;
        this.json=json;
    }

    String encode(Object data) {
        try { return json.writeValueAsString(data); }
        catch (Exception ex) { throw new BizException("无法保存转换记录"); }
    }

    @SuppressWarnings("unchecked")
    Map<String,Object> decode(Object data) {
        try { return json.readValue(data.toString(), LinkedHashMap.class); }
        catch (Exception ex) { throw new BizException("无法读取原始记录"); }
    }

    @Transactional
    public String process(String source, String system, long log, Map<String,Object> raw, Long previous) {
        // Serialize duplicate checks and mapping changes for this particular source.
        if (db.queryForList("SELECT id FROM data_source_config WHERE code=? FOR UPDATE",source).isEmpty())
            throw new BizException("来源系统已变更");
        var rules=db.queryForList("SELECT * FROM clean_rule WHERE source_code=? AND enabled=1 ORDER BY id",source);
        var hits=new ArrayList<String>();
        var row=new LinkedHashMap<String,Object>();
        String status="PENDING", reason="";
        Long business=null;
        try {
            row.putAll(mapping.transform("DIAGNOSIS",system,raw));
            row.keySet().retainAll(medical.definition("DIAGNOSIS").fields());
            row.put("source_system",source);
            if (source.length()>30) throw new BizException("数据源编码超过30位");
            String key="source_id";
            for (var rule:rules) {
                String kind=rule.get("kind").toString();
                if (kind.equals("ICD-10")) continue;
                String field=rule.get("field_name").toString();
                String arg=rule.get("argument").toString();
                hits.add(rule.get("id")+"@"+rule.get("revision"));
                if (kind.equals("KEY")) { key=field; continue; }
                if (kind.equals("FIELD")) { row.put(field,raw.get(arg)); continue; }
                String value=Objects.toString(row.get(field),"");
                if (kind.equals("REQUIRED") && value.isBlank()) throw new BizException(field+" 不能为空");
                if (value.isBlank()) continue;
                switch(kind) {
                    case "TRIM" -> row.put(field,value.strip());
                    case "UPPER" -> row.put(field,value.toUpperCase(Locale.ROOT));
                    case "LENGTH" -> { if(value.length()>Integer.parseInt(arg)) throw new BizException(field+" 超长"); }
                    case "INTEGER" -> row.put(field,Long.parseLong(value));
                    case "FORMAT" -> { if(!value.matches(arg)) throw new BizException(field+" 格式不符"); }
                    case "DATETIME" -> {
                        var fmt=DateTimeFormatter.ofPattern(arg.replace("yyyy","uuuu")).withResolverStyle(ResolverStyle.STRICT);
                        var parsed=fmt.parseBest(value,LocalDateTime::from,LocalDate::from);
                        var time=parsed instanceof LocalDate date ? date.atStartOfDay() : (LocalDateTime)parsed;
                        row.put(field,time.format(DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")));
                    }
                    case "ENUM" -> {
                        String replacement=decode(arg).getOrDefault(value,"").toString();
                        if(replacement.isBlank()) throw new BizException(field+" 枚举未匹配");
                        row.put(field,replacement);
                    }
                }
            }
            String local=Objects.toString(row.get("diagnosis_code"),"");
            String name=Objects.toString(row.get("diagnosis_name"),"");
            String identity=Objects.toString(row.get(key),"");
            if(identity.isBlank() || identity.length()>100 || local.isBlank() || name.isBlank())
                throw new BizException("业务主键、诊断编码或名称无效");
            var matches=rules.stream().filter(r->"ICD-10".equals(r.get("kind")) && local.equals(r.get("argument"))).toList();
            if(matches.isEmpty()) throw new BizException("编码未匹配");
            if(matches.size()!=1 || !name.equals(matches.getFirst().get("source_name"))) throw new BizException("编码映射冲突或名称不一致");
            var match=matches.getFirst();
            hits.add(match.get("id")+"@"+match.get("revision")+" ICD-10 "+match.get("dict_version"));
            row.put("diagnosis_code",match.get("target_code"));
            row.put("diagnosis_name",match.get("target_name"));
            if(!"source_id".equals(key) && row.get("source_id")!=null && !identity.equals(row.get("source_id").toString()))
                throw new BizException("配置主键与来源记录标识冲突，需人工核对");
            row.put("source_id",identity);
            String time=Objects.toString(row.get("diagnosis_time"),"").replace('T',' ');
            row.put("diagnosis_time",LocalDateTime.parse(time.replace(' ','T'))
                    .format(DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")));
            for(String field:List.of("patient_id","visit_id")) {
                if(row.get(field)!=null) row.put(field,Long.valueOf(row.get(field).toString()));
            }
            if(Objects.toString(row.get("diagnosis_type"),"").length()>30) throw new BizException("诊断类型超长");
            var existing=db.queryForList("SELECT * FROM diagnosis WHERE source_system=? AND source_id=? FOR UPDATE",source,identity);
            if(!existing.isEmpty()) {
                var stored=existing.getFirst();
                for(String field:medical.definition("DIAGNOSIS").fields()) {
                    String old=Objects.toString(stored.get(field),"");
                    if(field.equals("diagnosis_time")) old=old.replace('T',' ').replaceFirst("[.]0$","");
                    if(!old.equals(Objects.toString(row.get(field),""))) throw new BizException("同来源主键内容冲突，需人工核对");
                }
                business=((Number)stored.get("id")).longValue();
                status="DUPLICATE";
            }
        } catch(BizException ex) { reason=ex.getMessage(); }
        catch(IllegalArgumentException | DateTimeException ex) { reason="日期、类型或规则参数无效"; }
        if(reason.isEmpty() && business==null) {
            business=medical.create("DIAGNOSIS",row);
            status=validation.validate("DIAGNOSIS",business) ? "PASSED" : "INVALID";
            if(status.equals("INVALID")) reason="请到异常数据修正并重新校验";
        }
        db.update("""
            INSERT INTO clean_result(log_id,source_code,system_type,raw_data,output_data,hit_rules,reason,status,business_id,previous_id)
            VALUES(?,?,?,?,?,?,?,?,?,?)
            """,log,source,system,encode(raw),encode(row),encode(hits),reason,status,business,previous);
        return status;
    }
}
