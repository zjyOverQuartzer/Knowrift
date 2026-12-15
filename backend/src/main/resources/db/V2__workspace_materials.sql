-- knowrift:statement
CREATE TABLE material_command_receipt (
  operation TEXT NOT NULL,
  project_key TEXT NOT NULL,
  operation_key TEXT NOT NULL,
  request_hash TEXT NOT NULL,
  response_json TEXT NOT NULL,
  PRIMARY KEY(operation, project_key, operation_key)
);
-- knowrift:statement
CREATE TABLE material_import_task (
  task_id TEXT PRIMARY KEY NOT NULL,
  project_id TEXT NOT NULL REFERENCES project,
  file_ref TEXT NOT NULL UNIQUE,
  revision_id TEXT NOT NULL UNIQUE,
  display_name TEXT NOT NULL,
  byte_count INTEGER NOT NULL CHECK(byte_count BETWEEN 1 AND 10000000),
  source_hash TEXT NOT NULL,
  state TEXT NOT NULL CHECK(state IN ('QUEUED','SUCCEEDED','PARTIAL','FAILED')),
  reason TEXT
);
-- knowrift:statement
CREATE INDEX ix_material_import_pending ON material_import_task(state, task_id);
-- knowrift:statement
CREATE TABLE material_fragment_text (
  project_id TEXT NOT NULL,
  revision_id TEXT NOT NULL,
  fragment_id TEXT NOT NULL,
  ordinal INTEGER NOT NULL,
  heading_path TEXT NOT NULL,
  line_start INTEGER NOT NULL CHECK(line_start > 0),
  line_end INTEGER NOT NULL CHECK(line_end >= line_start),
  body TEXT NOT NULL,
  PRIMARY KEY(project_id, revision_id, fragment_id),
  UNIQUE(project_id, revision_id, ordinal),
  FOREIGN KEY(project_id, revision_id, fragment_id) REFERENCES material_fragment
);
-- knowrift:statement
CREATE TABLE material_project_scope (
  project_id TEXT NOT NULL REFERENCES project,
  scope_version INTEGER NOT NULL CHECK(scope_version >= 0),
  scope_ref TEXT NOT NULL UNIQUE,
  PRIMARY KEY(project_id, scope_version)
);
-- knowrift:statement
CREATE TABLE material_project_scope_current (
  project_id TEXT PRIMARY KEY NOT NULL,
  scope_version INTEGER NOT NULL,
  FOREIGN KEY(project_id, scope_version) REFERENCES material_project_scope
);
-- knowrift:statement
CREATE TABLE material_project_scope_member (
  project_id TEXT NOT NULL,
  scope_version INTEGER NOT NULL,
  revision_id TEXT NOT NULL,
  ordinal INTEGER NOT NULL,
  PRIMARY KEY(project_id, scope_version, revision_id),
  UNIQUE(project_id, scope_version, ordinal),
  FOREIGN KEY(project_id, scope_version) REFERENCES material_project_scope,
  FOREIGN KEY(project_id, revision_id) REFERENCES material_revision
);
-- knowrift:statement
INSERT INTO material_project_scope
SELECT project_id, 0, lower(hex(randomblob(16))) FROM project;
-- knowrift:statement
INSERT INTO material_project_scope_current
SELECT project_id, 0 FROM project;
-- knowrift:statement
CREATE TRIGGER material_initialize_project_scope AFTER INSERT ON project BEGIN
  INSERT INTO material_project_scope VALUES (NEW.project_id, 0, lower(hex(randomblob(16))));
  INSERT INTO material_project_scope_current VALUES (NEW.project_id, 0);
END;
