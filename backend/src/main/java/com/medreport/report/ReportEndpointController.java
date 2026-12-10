package com.medreport.report;
import com.medreport.auth.RequirePermission;import com.medreport.common.ApiResponse;import org.springframework.jdbc.core.JdbcTemplate;import org.springframework.web.bind.annotation.*;import java.util.*;
import com.medreport.common.BizException;
import com.medreport.system.AuditService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.transaction.annotation.Transactional;
@RestController @RequestMapping("/api/report-endpoints") @RequirePermission("REPORT_ENDPOINT_MANAGE")
public class ReportEndpointController{
 private final JdbcTemplate jdbc;
 private final AuditService audit;
 public ReportEndpointController(JdbcTemplate jdbc, AuditService audit){this.jdbc=jdbc;this.audit=audit;}
 @GetMapping public ApiResponse<List<Map<String,Object>>> list(){List<Map<String,Object>> rows=jdbc.queryForList("SELECT id,name,endpoint_url,transport_mode,auth_type,username,client_cert_path,trust_store_path,tls_verify,enabled,credential_status,created_at,updated_at FROM report_endpoint ORDER BY id DESC");return ApiResponse.ok(rows);}
 @PostMapping public ApiResponse<Map<String,Object>> create(@RequestBody Map<String,Object>b){jdbc.update("INSERT INTO report_endpoint(name,endpoint_url,transport_mode,auth_type,username,password_encrypted,token_encrypted,client_cert_path,client_key_path,trust_store_path,tls_verify,enabled,credential_status) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",b.get("name"),b.get("endpointUrl"),b.getOrDefault("transportMode","HTTP"),b.getOrDefault("authType","NONE"),b.get("username"),b.get("passwordRef"),b.get("tokenRef"),b.get("clientCertPath"),b.get("clientKeyPath"),b.get("trustStorePath"),bool(b.getOrDefault("tlsVerify",true))?1:0,bool(b.getOrDefault("enabled",true))?1:0,endpointStatus(b));long id=jdbc.queryForObject("SELECT LAST_INSERT_ID()",Long.class);return ApiResponse.ok(Map.of("id",id,"secretsStoredAsReference",true));}
 @PostMapping("/{id}")
 @Transactional
 public ApiResponse<Void> update(@PathVariable long id, @RequestBody Map<String,Object> body, HttpServletRequest request) {
  boolean clearReferences = bool(body.get("clearCredentialReferences"));
  int changed = jdbc.update("""
      UPDATE report_endpoint SET password_encrypted=IF(?,NULL,password_encrypted),
        token_encrypted=IF(?,NULL,token_encrypted),name=COALESCE(?,name),endpoint_url=COALESCE(?,endpoint_url),
        transport_mode=COALESCE(?,transport_mode),auth_type=COALESCE(?,auth_type),tls_verify=COALESCE(?,tls_verify),
        enabled=COALESCE(?,enabled) WHERE id=?
      """, clearReferences, clearReferences, body.get("name"), body.get("endpointUrl"),
      body.get("transportMode"), body.get("authType"),
      body.containsKey("tlsVerify") ? (bool(body.get("tlsVerify")) ? 1 : 0) : null,
      body.containsKey("enabled") ? (bool(body.get("enabled")) ? 1 : 0) : null, id);
  if (changed == 0) throw new BizException("上报接收端不存在");
  jdbc.update("""
      UPDATE report_endpoint
      SET credential_status=IF(auth_type='NONE' AND COALESCE(password_encrypted,'')='' AND COALESCE(token_encrypted,'')='',
        'READY','RECONFIGURE_REQUIRED') WHERE id=?
      """, id);
  var saved = jdbc.queryForMap("SELECT enabled,tls_verify,credential_status FROM report_endpoint WHERE id=?", id);
  audit.log(request, "修改上报接收端", "数据上报", id, "SUCCESS",
      "enabled=" + bool(saved.get("enabled")) + ", TLS校验=" + bool(saved.get("tls_verify"))
          + ", 凭据状态=" + saved.get("credential_status"));
  return ApiResponse.ok();
 }
 @PostMapping("/{id}/test") public ApiResponse<Map<String,Object>> test(@PathVariable long id){Map<String,Object>e=jdbc.queryForMap("SELECT endpoint_url,tls_verify,enabled,credential_status FROM report_endpoint WHERE id=?",id);return ApiResponse.ok(Map.of("configured",true,"tlsVerify",e.get("tls_verify"),"enabled",e.get("enabled"),"credentialStatus",e.get("credential_status")));}
 private String endpointStatus(Map<String,Object> body){
  return "NONE".equalsIgnoreCase(String.valueOf(body.getOrDefault("authType","NONE")))
      && body.get("passwordRef")==null && body.get("tokenRef")==null ? "READY" : "RECONFIGURE_REQUIRED";
 }
 private boolean bool(Object v){return v instanceof Boolean b?b:v instanceof Number n?n.intValue()!=0:Boolean.parseBoolean(String.valueOf(v));}
}
