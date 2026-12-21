package com.medreport.governance;

import com.medreport.auth.RequirePermission;
import com.medreport.common.*;
import com.medreport.medical.MedicalDataService;
import com.medreport.system.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController
@RequestMapping("/api/cleaning")
@RequirePermission("QUALITY_MANAGE")
public class CleaningController {
    private final JdbcTemplate db;
    private final DiagnosisCleaning cleaning;
    private final MedicalDataService medical;
    private final AuditService audit;
    CleaningController(JdbcTemplate db,DiagnosisCleaning cleaning,MedicalDataService medical,AuditService audit) {
        this.db=db; this.cleaning=cleaning; this.medical=medical; this.audit=audit;
    }

    @GetMapping("/rules")
    public ApiResponse<?> rules() {
        return ApiResponse.ok(db.queryForList("SELECT * FROM clean_rule ORDER BY source_code,id"));
    }

    @GetMapping("/rules/{id}/history")
    public ApiResponse<?> history(@PathVariable long id) {
        return ApiResponse.ok(db.queryForList("SELECT * FROM clean_revision WHERE rule_id=? ORDER BY revision DESC",id));
    }

    record Rule(Long id,String source,String kind,String field,String argument,String sourceName,
                String targetCode,String targetName,String version,boolean enabled,int revision) {}

    @PostMapping("/rules")
    @Transactional
    public ApiResponse<?> save(@RequestBody Rule r,HttpServletRequest request) {
        if(r.source==null || r.source.isBlank() || r.source.length()>30 ||
            db.queryForList("SELECT id FROM data_source_config WHERE code=? FOR UPDATE",r.source).isEmpty())
            throw new BizException("请使用已登记的数据源编码，最多30位");
        if(r.kind==null || !Set.of("FIELD","KEY","TRIM","UPPER","LENGTH","FORMAT","REQUIRED","DATETIME","INTEGER","ENUM","ICD-10").contains(r.kind)
            || r.field==null || !medical.definition("DIAGNOSIS").fields().contains(r.field) || "source_system".equals(r.field))
            throw new BizException("无效的处理类型或字段");
        String arg=Objects.toString(r.argument,"");
        if(arg.length()>255 || (Set.of("FIELD","FORMAT","LENGTH","ENUM","DATETIME","ICD-10").contains(r.kind) && arg.isBlank()))
            throw new BizException("规则参数必填且最多255字符");
        if(r.kind.equals("ICD-10")) {
            if(!r.field.equals("diagnosis_code") || blank(r.sourceName,255) || blank(r.targetName,255) || blank(r.version,64)
                    || blank(r.targetCode,50) || !r.targetCode.matches("[A-Z][0-9]{2}([.][A-Z0-9]+)?"))
                throw new BizException("请填写来源名称、标准编码名称及明确的 ICD-10 版本");
            if(r.enabled && !db.queryForList("""
                    SELECT id FROM clean_rule WHERE source_code=? AND kind='ICD-10' AND enabled=1
                    AND argument=? AND id<>?
                    """,r.source,arg,r.id==null?0:r.id).isEmpty()) throw new BizException("该来源编码已有启用映射，请先停用或编辑");
        }
        if(r.kind.equals("ENUM") && !r.field.equals("diagnosis_type")) throw new BizException("枚举纠错仅用于诊断类型");
        if(r.kind.equals("KEY") && r.enabled && !db.queryForList(
            "SELECT id FROM clean_rule WHERE source_code=? AND kind='KEY' AND enabled=1 AND id<>?",r.source,r.id==null?0:r.id).isEmpty())
            throw new BizException("每个来源仅允许一条启用的业务主键规则");
        try {
            if(r.kind.equals("FORMAT")) java.util.regex.Pattern.compile(arg);
            if(r.kind.equals("LENGTH") && Integer.parseInt(arg)<1) throw new IllegalArgumentException();
            if(r.kind.equals("DATETIME")) java.time.format.DateTimeFormatter.ofPattern(arg);
            if(r.kind.equals("ENUM") && cleaning.decode(arg).values().stream().anyMatch(v->!(v instanceof String))) throw new IllegalArgumentException();
        } catch(IllegalArgumentException e) { throw new BizException("规则参数无效"); }
        Object[] values={r.source,r.kind,r.field,arg,Objects.toString(r.sourceName,""),Objects.toString(r.targetCode,""),
                         Objects.toString(r.targetName,""),Objects.toString(r.version,""),r.enabled};
        long id;
        if(r.id==null) {
            db.update("INSERT INTO clean_rule(source_code,kind,field_name,argument,source_name,target_code,target_name,dict_version,enabled) VALUES(?,?,?,?,?,?,?,?,?)",values);
            id=db.queryForObject("SELECT LAST_INSERT_ID()",Long.class);
        } else {
            id=r.id;
            var params=new ArrayList<>(Arrays.asList(values));
            Collections.addAll(params,id,r.revision,r.source,r.kind);
            if(db.update("""
                    UPDATE clean_rule SET source_code=?,kind=?,field_name=?,argument=?,source_name=?,target_code=?,target_name=?,
                    dict_version=?,enabled=?,revision=revision+1 WHERE id=? AND revision=? AND source_code=? AND kind=?
                    """,params.toArray())!=1) throw new BizException("版本已变化或来源、类型被更改，请刷新");
        }
        db.update("INSERT INTO clean_revision(rule_id,revision,definition,actor) SELECT id,revision,?,? FROM clean_rule WHERE id=?",
                cleaning.encode(r),AuditService.username(request),id);
        audit.log(request,"维护清洗与编码规则","数据质量",id,"SUCCESS",r.kind+" enabled="+r.enabled);
        return ApiResponse.ok(Map.of("id",id));
    }

    private boolean blank(String s,int max) { return s==null || s.isBlank() || s.length()>max; }

    @GetMapping("/legacy")
    public ApiResponse<?> legacy(@RequestParam(defaultValue="0") long after) {
        return ApiResponse.ok(db.queryForList("""
            SELECT d.id,d.source_system,d.source_id,d.diagnosis_code,d.diagnosis_name,d.diagnosis_time
            FROM diagnosis d WHERE d.id>? AND NOT EXISTS
              (SELECT 1 FROM clean_result r WHERE r.business_id=d.id AND r.status IN ('PASSED','INVALID','LEGACY'))
            ORDER BY d.id LIMIT 100
            """,after));
    }

    @PostMapping("/legacy/{id}")
    @Transactional
    public ApiResponse<?> approve(@PathVariable long id,@RequestBody Map<String,String> body,HttpServletRequest request) {
        String source=Objects.toString(body.get("source"),"");
        var systems=db.queryForList("SELECT system_type FROM data_source_config WHERE code=? FOR UPDATE",String.class,source);
        if(systems.size()!=1) throw new BizException("请核实并选择已登记的数据源编码");
        var rows=db.queryForList("SELECT * FROM diagnosis WHERE id=? FOR UPDATE",id);
        if(rows.isEmpty() || !db.queryForList("SELECT id FROM clean_result WHERE business_id=? AND status IN ('PASSED','INVALID','LEGACY') FOR UPDATE",id).isEmpty())
            throw new BizException("记录不存在或已有转换依据");
        var raw=rows.getFirst();
        if(raw.get("source_system")==null || raw.get("source_id")==null ||
                !(source.equals(raw.get("source_system")) || systems.getFirst().equals(raw.get("source_system"))))
            throw new BizException("原始来源或主键无法核实");
        var matches=db.queryForList("""
            SELECT * FROM clean_rule WHERE source_code=? AND enabled=1 AND kind='ICD-10'
            AND BINARY argument=BINARY ? AND BINARY source_name=BINARY ?
            """,source,raw.get("diagnosis_code"),raw.get("diagnosis_name"));
        if(matches.size()!=1) throw new BizException("请先核准唯一的历史编码及名称映射");
        var rule=matches.getFirst();
        var output=new LinkedHashMap<>(raw);
        output.put("diagnosis_code",rule.get("target_code"));
        output.put("diagnosis_name",rule.get("target_name"));
        db.update("""
            INSERT INTO clean_result(log_id,source_code,system_type,raw_data,output_data,hit_rules,reason,status,business_id)
            VALUES(0,?,?,?,?,?,'历史诊断人工核准','LEGACY',?)
            """,source,systems.getFirst(),cleaning.encode(raw),cleaning.encode(output),
            cleaning.encode(List.of(rule.get("id")+"@"+rule.get("revision")+" ICD-10 "+rule.get("dict_version"))),id);
        audit.log(request,"核准历史诊断映射","数据质量",id,"SUCCESS","规则 "+rule.get("id")+"@"+rule.get("revision"));
        return ApiResponse.ok();
    }

    @GetMapping("/results")
    public ApiResponse<?> results(@RequestParam(defaultValue="") String source,@RequestParam(defaultValue="") String status,
                                  @RequestParam(defaultValue="0") long before) {
        return ApiResponse.ok(db.queryForList("""
            SELECT r.*,n.id next_id FROM clean_result r LEFT JOIN clean_result n ON n.previous_id=r.id
            WHERE (?='' OR r.source_code=?) AND (?='' OR r.status=?) AND (?=0 OR r.id<?)
            ORDER BY r.id DESC LIMIT 100
            """,source,source,status,status,before,before));
    }

    @PostMapping("/results/{id}/retry")
    @Transactional
    public ApiResponse<?> retry(@PathVariable long id,HttpServletRequest request) {
        var rows=db.queryForList("SELECT * FROM clean_result WHERE id=? AND status='PENDING' FOR UPDATE",id);
        if(rows.isEmpty()) throw new BizException("只能重处理待处理记录");
        var previous=db.queryForList("SELECT status FROM clean_result WHERE previous_id=? FOR UPDATE",String.class,id);
        if(!previous.isEmpty()) return ApiResponse.ok(previous.getFirst());
        var row=rows.getFirst();
        var original=cleaning.decode(row.get("raw_data"));
        if(row.get("raw_types")!=null) DiagnosisInput.restore(original,cleaning.decode(row.get("raw_types")));
        String result=cleaning.process(row.get("source_code").toString(),row.get("system_type").toString(),
                ((Number)row.get("log_id")).longValue(),original,id);
        audit.log(request,"重处理诊断","数据质量",id,result,"原始批次 "+row.get("log_id"));
        return ApiResponse.ok(result);
    }
}
