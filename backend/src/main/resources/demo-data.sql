CREATE DATABASE IF NOT EXISTS mock_hospital CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
CREATE TABLE IF NOT EXISTS mock_hospital.mock_his_patient (
  id BIGINT PRIMARY KEY AUTO_INCREMENT, patient_no VARCHAR(100), patient_name VARCHAR(100), sex_code VARCHAR(10), birthday DATE, age INT,
  id_card VARCHAR(50), phone VARCHAR(50), update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
);
CREATE TABLE IF NOT EXISTS mock_hospital.mock_his_visit (
  id BIGINT PRIMARY KEY AUTO_INCREMENT, patient_id BIGINT, visit_no VARCHAR(100), visit_type VARCHAR(20), department_name VARCHAR(100), doctor_name VARCHAR(100),
  admission_time DATETIME, discharge_time DATETIME, update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
);
CREATE TABLE IF NOT EXISTS mock_hospital.mock_emr_diagnosis (
  id BIGINT PRIMARY KEY AUTO_INCREMENT, patient_id BIGINT, visit_id BIGINT, diagnosis_code VARCHAR(50), diagnosis_name VARCHAR(255), diagnosis_type VARCHAR(30),
  diagnosis_time DATETIME, update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
);
CREATE TABLE IF NOT EXISTS mock_hospital.mock_lis_result (
  id BIGINT PRIMARY KEY AUTO_INCREMENT, patient_id BIGINT, visit_id BIGINT, item_code VARCHAR(50), item_name VARCHAR(255), result_value VARCHAR(100),
  result_unit VARCHAR(50), reference_range VARCHAR(100), abnormal_flag VARCHAR(20), result_time DATETIME,
  update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP
);

INSERT INTO mapping_template(id, name, business_type, source_system, enabled)
SELECT 1, 'Mock HIS 患者映射', 'PATIENT', 'HIS', 1 WHERE NOT EXISTS (SELECT 1 FROM mapping_template WHERE id=1);
INSERT INTO mapping_field(template_id, source_field, target_field, rule_type, rule_config, sort_order)
SELECT 1, 'id', 'source_id', 'DIRECT', NULL, 1 WHERE NOT EXISTS (SELECT 1 FROM mapping_field WHERE template_id=1 AND target_field='source_id');
INSERT INTO mapping_field(template_id, source_field, target_field, rule_type, rule_config, sort_order)
SELECT 1, 'patient_no', 'patient_no', 'TRIM', NULL, 2 WHERE NOT EXISTS (SELECT 1 FROM mapping_field WHERE template_id=1 AND target_field='patient_no');
INSERT INTO mapping_field(template_id, source_field, target_field, rule_type, rule_config, sort_order)
SELECT 1, 'patient_name', 'name', 'TRIM', NULL, 3 WHERE NOT EXISTS (SELECT 1 FROM mapping_field WHERE template_id=1 AND target_field='name');
INSERT INTO mapping_field(template_id, source_field, target_field, rule_type, rule_config, sort_order)
SELECT 1, 'sex_code', 'gender', 'DICTIONARY', 'SEX', 4 WHERE NOT EXISTS (SELECT 1 FROM mapping_field WHERE template_id=1 AND target_field='gender');
INSERT INTO mapping_field(template_id, source_field, target_field, rule_type, rule_config, sort_order)
SELECT 1, 'birthday', 'birthday', 'DATE_FORMAT', 'yyyy-MM-dd', 5 WHERE NOT EXISTS (SELECT 1 FROM mapping_field WHERE template_id=1 AND target_field='birthday');
INSERT INTO mapping_field(template_id, source_field, target_field, rule_type, rule_config, sort_order)
SELECT 1, 'age', 'age', 'NUMBER', NULL, 6 WHERE NOT EXISTS (SELECT 1 FROM mapping_field WHERE template_id=1 AND target_field='age');
INSERT INTO mapping_field(template_id, source_field, target_field, rule_type, rule_config, sort_order)
SELECT 1, 'phone', 'phone', 'TRIM', NULL, 7 WHERE NOT EXISTS (SELECT 1 FROM mapping_field WHERE template_id=1 AND target_field='phone');
INSERT INTO report_template(id, name, report_type, format, sender_type, endpoint, enabled)
SELECT 1, '患者数据 JSON 上报', 'PATIENT', 'JSON', 'HTTP', NULL, 1 WHERE NOT EXISTS (SELECT 1 FROM report_template WHERE id=1);
INSERT INTO report_spec(spec_code,spec_name,authority_name,region_code,business_type,version,file_format,transport_mode,demo,enabled)
SELECT 'DEMO_LOCAL_PATHOLOGY_V1','DEMO本地病理上报规范 V1','DEMO（非正式卫健委规范）','DEMO','PATIENT','1.0','JSON','HTTP',1,1
WHERE NOT EXISTS (SELECT 1 FROM report_spec WHERE spec_code='DEMO_LOCAL_PATHOLOGY_V1' AND version='1.0');
INSERT INTO report_spec_field(spec_id,dataset_code,field_code,field_name,source_expression,data_type,required,dictionary_type,sort_order)
SELECT id,'PATIENT','name','患者姓名','name','STRING',1,NULL,1 FROM report_spec WHERE spec_code='DEMO_LOCAL_PATHOLOGY_V1' AND version='1.0'
AND NOT EXISTS (SELECT 1 FROM report_spec_field f WHERE f.spec_id=report_spec.id AND f.field_code='name');
INSERT INTO report_spec_field(spec_id,dataset_code,field_code,field_name,source_expression,data_type,required,dictionary_type,sort_order)
SELECT id,'PATIENT','gender','性别','gender','STRING',1,'M,F,U',2 FROM report_spec WHERE spec_code='DEMO_LOCAL_PATHOLOGY_V1' AND version='1.0'
AND NOT EXISTS (SELECT 1 FROM report_spec_field f WHERE f.spec_id=report_spec.id AND f.field_code='gender');
INSERT INTO report_precheck_rule(spec_id,dataset_code,field_code,rule_type,rule_config,severity,error_message,suggestion)
SELECT id,'PATIENT','name','REQUIRED',NULL,'ERROR','患者姓名不能为空','请补充患者姓名' FROM report_spec WHERE spec_code='DEMO_LOCAL_PATHOLOGY_V1' AND version='1.0'
AND NOT EXISTS (SELECT 1 FROM report_precheck_rule r WHERE r.spec_id=report_spec.id AND r.field_code='name');
INSERT INTO report_precheck_rule(spec_id,dataset_code,field_code,rule_type,rule_config,severity,error_message,suggestion)
SELECT id,'PATIENT','gender','DICTIONARY','M,F,U','ERROR','性别不符合DEMO字典','请使用 M/F/U' FROM report_spec WHERE spec_code='DEMO_LOCAL_PATHOLOGY_V1' AND version='1.0'
AND NOT EXISTS (SELECT 1 FROM report_precheck_rule r WHERE r.spec_id=report_spec.id AND r.field_code='gender');
INSERT IGNORE INTO mock_hospital.mock_his_patient(id, patient_no, patient_name, sex_code, birthday, age, id_card, phone, update_time) VALUES
(1, 'P20260001', '张三', '1', '1981-03-12', 45, '110101198103120011', '13800000001', NOW()),
(2, 'P20260002', '异常示例', '1', '1991-05-20', 235, NULL, '13800000002', NOW());
INSERT IGNORE INTO mock_hospital.mock_his_visit(id, patient_id, visit_no, visit_type, department_name, doctor_name, admission_time, update_time) VALUES
(1, 1, 'V20260001', 'OUTPATIENT', '病理科', '李医生', NOW(), NOW());
INSERT IGNORE INTO mock_hospital.mock_emr_diagnosis(id, patient_id, visit_id, diagnosis_code, diagnosis_name, diagnosis_type, diagnosis_time, update_time) VALUES
(1, 1, 1, 'D12.1', '结肠良性肿瘤', 'PRIMARY', NOW(), NOW());
INSERT IGNORE INTO mock_hospital.mock_lis_result(id, patient_id, visit_id, item_code, item_name, result_value, result_unit, reference_range, abnormal_flag, result_time, update_time) VALUES
(1, 1, 1, 'WBC', '白细胞计数', '6.8', '10^9/L', '3.5-9.5', 'N', NOW(), NOW());
