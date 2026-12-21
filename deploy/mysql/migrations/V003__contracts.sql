CREATE TABLE IF NOT EXISTS clean_rule (
 id BIGINT PRIMARY KEY AUTO_INCREMENT, source_code VARCHAR(50) NOT NULL, kind VARCHAR(24) NOT NULL,
 field_name VARCHAR(64) NOT NULL, argument VARCHAR(255) NOT NULL, source_name VARCHAR(255) NOT NULL,
 target_code VARCHAR(64) NOT NULL, target_name VARCHAR(255) NOT NULL, dict_version VARCHAR(64) NOT NULL,
 enabled TINYINT NOT NULL, revision INT NOT NULL DEFAULT 1, KEY ix_rules(source_code,enabled,kind)
);
CREATE TABLE IF NOT EXISTS clean_revision (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,rule_id BIGINT NOT NULL,revision INT NOT NULL,definition JSON NOT NULL,
 actor VARCHAR(100) NOT NULL,created_at DATETIME DEFAULT CURRENT_TIMESTAMP, UNIQUE KEY uq_revision(rule_id,revision)
);
CREATE TABLE IF NOT EXISTS clean_result (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,log_id BIGINT NOT NULL,source_code VARCHAR(50) NOT NULL,system_type VARCHAR(30) NOT NULL,
 raw_data JSON NOT NULL,output_data JSON NOT NULL,hit_rules JSON NOT NULL,reason VARCHAR(255) NOT NULL,
 status VARCHAR(20) NOT NULL,business_id BIGINT,previous_id BIGINT UNIQUE,created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
 KEY ix_result(source_code,status,id),KEY ix_business(business_id,id)
);
CREATE TABLE IF NOT EXISTS report_scope (
 spec_id BIGINT PRIMARY KEY,source_code VARCHAR(50) NOT NULL
);
CREATE TABLE IF NOT EXISTS report_event (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,job_id BIGINT,batch_id BIGINT,stage VARCHAR(32) NOT NULL,
 result VARCHAR(32) NOT NULL,reason_code VARCHAR(40) NOT NULL,detail VARCHAR(255) NOT NULL,
 quantity BIGINT NOT NULL,actor VARCHAR(100) NOT NULL,created_at DATETIME(3) DEFAULT CURRENT_TIMESTAMP(3),
 KEY ix_job(job_id,id), KEY ix_event_batch(batch_id,id)
);
