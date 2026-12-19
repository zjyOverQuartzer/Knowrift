CREATE TABLE model_profile (
 profile_id TEXT PRIMARY KEY, name TEXT NOT NULL, revision INTEGER NOT NULL CHECK(revision>0),
 provider TEXT NOT NULL, endpoint TEXT NOT NULL, model TEXT NOT NULL,
 credential_ref TEXT, credential_version INTEGER NOT NULL CHECK(credential_version>=0)
);
-- knowrift:statement
CREATE TABLE model_profile_snapshot (
 service_id TEXT NOT NULL, config_version INTEGER NOT NULL, profile_id TEXT NOT NULL REFERENCES model_profile(profile_id),
 PRIMARY KEY(service_id,config_version),
 FOREIGN KEY(service_id,config_version) REFERENCES service_config_version(service_id,version)
);
-- knowrift:statement
INSERT INTO model_profile
SELECT 'legacy',provider || ' · ' || model_name,1,provider,endpoint,model_name,credential_ref,credential_version
FROM service_config_version WHERE service_id='dialogue' AND active=1;
-- knowrift:statement
INSERT INTO model_profile_snapshot
SELECT service_id,version,'legacy' FROM service_config_version
WHERE service_id='dialogue' AND EXISTS(SELECT 1 FROM model_profile WHERE profile_id='legacy');
