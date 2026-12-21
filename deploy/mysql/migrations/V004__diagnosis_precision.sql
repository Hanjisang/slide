-- Apply once to V003 databases while collection is stopped. Startup also checks both changes.
ALTER TABLE diagnosis MODIFY diagnosis_time DATETIME(6) NULL;
ALTER TABLE clean_result ADD COLUMN raw_types JSON NULL;
