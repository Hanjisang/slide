SELECT id,username,display_name,role,enabled FROM sys_user
WHERE username IN ('admin','operator','viewer')
ORDER BY id;
SELECT id,code,name,enabled FROM data_source_config WHERE code='MOCK_HIS';
SELECT t.id,t.task_name,t.enabled FROM collect_task t JOIN data_source_config d ON d.id=t.data_source_id WHERE d.code='MOCK_HIS';
SELECT id,spec_code,version,enabled FROM report_spec WHERE demo=1;
SELECT p.id,p.name,p.enabled FROM report_plan p
LEFT JOIN report_spec s ON s.id=p.spec_id LEFT JOIN report_template t ON t.id=p.template_id
WHERE s.demo=1 OR t.endpoint LIKE '%/api/mock-report/%' OR t.endpoint LIKE '%/api/mock-resumable%';
SELECT id,pathology_no,case_status FROM pathology_case WHERE pathology_no='CASE000001';
SELECT id,source_system,source_id,patient_no FROM patient
WHERE patient_no IN ('P20260001','P20260002') OR source_system IN ('MOCK_HIS','MOCK');
SELECT TABLE_SCHEMA,TABLE_NAME FROM information_schema.TABLES WHERE TABLE_SCHEMA='mock_hospital';
