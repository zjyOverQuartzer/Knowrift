-- Derived from the frozen V1.0 database attachment. Transaction and PRAGMAs are owned by Java.
CREATE TABLE project (
  project_id TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL
);
-- knowrift:statement
CREATE TABLE session (
  sid TEXT PRIMARY KEY NOT NULL, project_id TEXT NOT NULL REFERENCES project,
  mode TEXT NOT NULL CHECK(mode IN ('DAILY','INTERVIEW')),
  topic TEXT NOT NULL, head_save_id TEXT,
  UNIQUE(project_id,sid),
  FOREIGN KEY(sid,head_save_id) REFERENCES savepoint_record(sid,save_id)
);
-- knowrift:statement
CREATE INDEX ix_session_project ON session(project_id,topic);
-- knowrift:statement
CREATE TABLE draft (
  sid TEXT NOT NULL REFERENCES session, did TEXT NOT NULL, base_save_id TEXT,
  state TEXT NOT NULL CHECK(state IN ('ACTIVE','SAVED','DISCARDED')),
  cv INTEGER NOT NULL CHECK(cv>=0), cp INTEGER NOT NULL CHECK(cp>=0),
  elapsed_ms INTEGER NOT NULL CHECK(elapsed_ms>=0), position_json TEXT NOT NULL,
  PRIMARY KEY(sid,did),
  FOREIGN KEY(sid,base_save_id) REFERENCES savepoint_record(sid,save_id)
);
-- knowrift:statement
CREATE UNIQUE INDEX uq_active_draft ON draft(sid) WHERE state='ACTIVE';
-- knowrift:statement
CREATE TABLE savepoint_record (
  sid TEXT NOT NULL, save_id TEXT NOT NULL, did TEXT NOT NULL,
  committed_at INTEGER NOT NULL, finished INTEGER NOT NULL CHECK(finished IN (0,1)), PRIMARY KEY(sid,save_id), UNIQUE(sid,did), UNIQUE(sid,did,save_id),
  FOREIGN KEY(sid,did) REFERENCES draft(sid,did)
);
-- knowrift:statement
CREATE TABLE op_receipt (
  sid TEXT NOT NULL, op_key TEXT NOT NULL, did TEXT NOT NULL,
  kind TEXT NOT NULL CHECK(kind IN ('SAVE','DISCARD','RESTORE')),
  digest TEXT NOT NULL, cv INTEGER NOT NULL, source_cp INTEGER, result_cp INTEGER,
  result_save_id TEXT, committed_at INTEGER NOT NULL, PRIMARY KEY(sid,op_key),
  FOREIGN KEY(sid,did) REFERENCES draft(sid,did),
  FOREIGN KEY(sid,did,result_save_id) REFERENCES savepoint_record(sid,did,save_id),
  CHECK((kind='RESTORE' AND source_cp IS NOT NULL AND result_cp IS NOT NULL
    AND result_cp=source_cp+1 AND result_save_id IS NULL)
    OR (kind IN ('SAVE','DISCARD') AND source_cp IS NULL AND result_cp IS NULL
    AND (kind='SAVE')=(result_save_id IS NOT NULL)))
);
-- knowrift:statement
CREATE UNIQUE INDEX uq_restore_source ON op_receipt(sid,did,source_cp) WHERE kind='RESTORE';
-- knowrift:statement
CREATE UNIQUE INDEX uq_close ON op_receipt(sid,did) WHERE kind IN ('SAVE','DISCARD');
-- knowrift:statement
CREATE TABLE check_item (
  sid TEXT NOT NULL, item_id TEXT NOT NULL, did TEXT NOT NULL,
  concept_id TEXT NOT NULL, retest_of TEXT,
  PRIMARY KEY(sid,item_id), FOREIGN KEY(sid,did) REFERENCES draft(sid,did),
  FOREIGN KEY(sid,retest_of) REFERENCES check_item(sid,item_id)
);
-- knowrift:statement
CREATE TABLE rubric (
  sid TEXT NOT NULL, item_id TEXT NOT NULL, point_id TEXT NOT NULL,
  requirement TEXT NOT NULL, PRIMARY KEY(sid,item_id,point_id),
  FOREIGN KEY(sid,item_id) REFERENCES check_item(sid,item_id)
);
-- knowrift:statement
CREATE TABLE question (
  sid TEXT NOT NULL, qid TEXT NOT NULL, item_id TEXT NOT NULL, did TEXT NOT NULL,
  ordinal INTEGER NOT NULL CHECK(ordinal IN (0,1,2)), snapshot_version INTEGER NOT NULL,
  prompt TEXT NOT NULL, origin TEXT NOT NULL CHECK(origin IN ('LOCAL','EXTENDED','INTERVIEW')),
  source_status TEXT NOT NULL CHECK(source_status IN ('VERIFIED','MISSING')),
  PRIMARY KEY(sid,qid), UNIQUE(sid,item_id,ordinal), UNIQUE(sid,item_id,qid),
  FOREIGN KEY(sid,did) REFERENCES draft(sid,did),
  FOREIGN KEY(sid,item_id) REFERENCES check_item(sid,item_id)
);
-- knowrift:statement
CREATE TABLE question_source (
  sid TEXT NOT NULL, qid TEXT NOT NULL, source_id TEXT NOT NULL,
  revision_id TEXT, fragment_id TEXT, title TEXT, url TEXT, support TEXT, accessed_at INTEGER,
  PRIMARY KEY(sid,qid,source_id), FOREIGN KEY(sid,qid) REFERENCES question(sid,qid),
  CHECK((revision_id IS NOT NULL AND fragment_id IS NOT NULL AND title IS NULL AND url IS NULL
    AND support IS NULL AND accessed_at IS NULL) OR
    (revision_id IS NULL AND fragment_id IS NULL AND title IS NOT NULL AND url IS NOT NULL
    AND support IS NOT NULL AND accessed_at IS NOT NULL))
);
-- knowrift:statement
CREATE TABLE recording (
  sid TEXT NOT NULL, rid TEXT NOT NULL, qid TEXT NOT NULL, did TEXT NOT NULL,
  input_version INTEGER NOT NULL, state TEXT NOT NULL, started_at INTEGER NOT NULL, ended_at INTEGER,
  PRIMARY KEY(sid,rid), UNIQUE(sid,qid,rid),
  FOREIGN KEY(sid,qid) REFERENCES question(sid,qid),
  FOREIGN KEY(sid,did) REFERENCES draft(sid,did)
);
-- knowrift:statement
CREATE TABLE retained_media (
  sid TEXT NOT NULL, rid TEXT NOT NULL, kind TEXT NOT NULL CHECK(kind IN ('AUDIO','TRANSCRIPT')),
  file_ref TEXT NOT NULL, expires_at INTEGER NOT NULL, state TEXT NOT NULL,
  PRIMARY KEY(sid,rid,kind), FOREIGN KEY(sid,rid) REFERENCES recording(sid,rid)
);
-- knowrift:statement
CREATE INDEX ix_media_expiry ON retained_media(state,expires_at);
-- knowrift:statement
CREATE TABLE answer (
  sid TEXT NOT NULL, aid TEXT NOT NULL, qid TEXT NOT NULL, did TEXT NOT NULL,
  input_version INTEGER NOT NULL, input_mode TEXT NOT NULL, rid TEXT,
  keep_audio INTEGER NOT NULL CHECK(keep_audio IN (0,1)),
  keep_transcript INTEGER NOT NULL CHECK(keep_transcript IN (0,1)),
  confirmed_text TEXT NOT NULL, duration_ms INTEGER NOT NULL CHECK(duration_ms>=0),
  accepted_at INTEGER NOT NULL, edited_at INTEGER,
  PRIMARY KEY(sid,aid), UNIQUE(sid,qid), UNIQUE(sid,rid), UNIQUE(sid,qid,aid),
  FOREIGN KEY(sid,did) REFERENCES draft(sid,did),
  FOREIGN KEY(sid,qid) REFERENCES question(sid,qid),
  FOREIGN KEY(sid,qid,rid) REFERENCES recording(sid,qid,rid),
  CHECK((input_mode='VOICE' AND rid IS NOT NULL) OR
    (input_mode='TEXT' AND rid IS NULL AND keep_audio=0 AND keep_transcript=0))
);
-- knowrift:statement
CREATE TABLE attempt (
  sid TEXT NOT NULL, tid TEXT NOT NULL, aid TEXT NOT NULL, did TEXT NOT NULL, previous_tid TEXT,
  state TEXT NOT NULL CHECK(state IN ('QUEUED','RUNNING','FAILED','TIMED_OUT','CANCELLED','COMPLETED')),
  reason TEXT, retryable INTEGER NOT NULL CHECK(retryable IN (0,1)),
  start_tick INTEGER NOT NULL, deadline_tick INTEGER NOT NULL CHECK(deadline_tick>=start_tick),
  -- 成功尝试与正式评价必须在同一事务提交。放弃时允许先清评价再清尝试。
  completed_tid TEXT GENERATED ALWAYS AS (CASE WHEN state='COMPLETED' THEN tid END) VIRTUAL,
  FOREIGN KEY(sid,aid,completed_tid) REFERENCES evaluation(sid,aid,tid) DEFERRABLE INITIALLY DEFERRED,
  UNIQUE(sid,did,aid,tid),
  PRIMARY KEY(sid,tid), UNIQUE(sid,aid,tid), UNIQUE(sid,aid,previous_tid),
  FOREIGN KEY(sid,aid) REFERENCES answer(sid,aid),
  FOREIGN KEY(sid,did) REFERENCES draft(sid,did),
  FOREIGN KEY(sid,aid,previous_tid) REFERENCES attempt(sid,aid,tid),
  CHECK(previous_tid IS NULL OR previous_tid<>tid)
);
-- knowrift:statement
CREATE UNIQUE INDEX uq_initial ON attempt(sid,aid) WHERE previous_tid IS NULL;
-- knowrift:statement
CREATE UNIQUE INDEX uq_running ON attempt(sid,aid) WHERE state IN ('QUEUED','RUNNING');
-- knowrift:statement
CREATE TABLE answer_receipt (
  sid TEXT NOT NULL, submit_key TEXT NOT NULL, did TEXT NOT NULL,
  aid TEXT, initial_tid TEXT, digest TEXT, accepted_cv INTEGER NOT NULL,
  PRIMARY KEY(sid,submit_key), UNIQUE(sid,aid),
  FOREIGN KEY(sid,did) REFERENCES draft(sid,did),
  FOREIGN KEY(sid,did,aid,initial_tid) REFERENCES attempt(sid,did,aid,tid),
  CHECK((aid IS NULL AND initial_tid IS NULL AND digest IS NULL) OR
        (aid IS NOT NULL AND initial_tid IS NOT NULL AND digest IS NOT NULL))
);
-- knowrift:statement
CREATE TABLE retry_receipt (
  sid TEXT NOT NULL, aid TEXT NOT NULL, retry_key TEXT NOT NULL, did TEXT NOT NULL,
  tid TEXT, digest TEXT, accepted_cv INTEGER NOT NULL,
  PRIMARY KEY(sid,aid,retry_key), UNIQUE(sid,tid),
  FOREIGN KEY(sid,did) REFERENCES draft(sid,did),
  FOREIGN KEY(sid,did,aid,tid) REFERENCES attempt(sid,did,aid,tid),
  CHECK((tid IS NULL)=(digest IS NULL))
);
-- knowrift:statement
CREATE TABLE evaluation (
  sid TEXT NOT NULL, eid TEXT NOT NULL, aid TEXT NOT NULL, did TEXT NOT NULL,
  tid TEXT, reviewed_eid TEXT, review_reason TEXT, conclusion TEXT NOT NULL, gap_reason TEXT,
  PRIMARY KEY(sid,eid), UNIQUE(sid,aid,eid), UNIQUE(sid,tid), UNIQUE(sid,aid,tid),
  FOREIGN KEY(sid,did) REFERENCES draft(sid,did),
  FOREIGN KEY(sid,aid) REFERENCES answer(sid,aid),
  FOREIGN KEY(sid,did,aid,tid) REFERENCES attempt(sid,did,aid,tid),
  FOREIGN KEY(sid,aid,reviewed_eid) REFERENCES evaluation(sid,aid,eid),
  CHECK((tid IS NOT NULL AND reviewed_eid IS NULL) OR
    (tid IS NULL AND reviewed_eid IS NOT NULL AND reviewed_eid<>eid AND length(trim(coalesce(review_reason,'')))>0))
);
-- knowrift:statement
CREATE TABLE finding (
  sid TEXT NOT NULL, eid TEXT NOT NULL, point_id TEXT NOT NULL, item_id TEXT NOT NULL,
  judgement TEXT NOT NULL, answer_quote TEXT, independent INTEGER NOT NULL CHECK(independent IN (0,1)),
  reason TEXT NOT NULL, PRIMARY KEY(sid,eid,point_id),
  FOREIGN KEY(sid,eid) REFERENCES evaluation(sid,eid),
  FOREIGN KEY(sid,item_id,point_id) REFERENCES rubric(sid,item_id,point_id)
);
-- knowrift:statement
CREATE TABLE citation (
  sid TEXT NOT NULL, eid TEXT NOT NULL, point_id TEXT NOT NULL, seq INTEGER NOT NULL,
  source_snapshot TEXT NOT NULL, PRIMARY KEY(sid,eid,point_id,seq),
  FOREIGN KEY(sid,eid,point_id) REFERENCES finding(sid,eid,point_id)
);
-- knowrift:statement
CREATE TABLE adoption (
  sid TEXT NOT NULL, did TEXT NOT NULL, aid TEXT NOT NULL, eid TEXT NOT NULL,
  PRIMARY KEY(sid,did,aid), FOREIGN KEY(sid,did) REFERENCES draft(sid,did),
  FOREIGN KEY(sid,aid,eid) REFERENCES evaluation(sid,aid,eid)
);
-- knowrift:statement
CREATE TABLE progress (
  sid TEXT NOT NULL, did TEXT NOT NULL, item_id TEXT NOT NULL, mastery TEXT NOT NULL,
  followups INTEGER NOT NULL CHECK(followups IN (0,1,2)), elapsed_ms INTEGER NOT NULL CHECK(elapsed_ms>=0),
  PRIMARY KEY(sid,did,item_id), FOREIGN KEY(sid,did) REFERENCES draft(sid,did),
  FOREIGN KEY(sid,item_id) REFERENCES check_item(sid,item_id)
);
-- knowrift:statement
CREATE TABLE advancement (
  sid TEXT NOT NULL, qid TEXT NOT NULL, item_id TEXT NOT NULL, did TEXT NOT NULL,
  aid TEXT NOT NULL, eid TEXT NOT NULL, decision TEXT NOT NULL, next_qid TEXT,
  PRIMARY KEY(sid,item_id,qid), FOREIGN KEY(sid,item_id,qid) REFERENCES question(sid,item_id,qid),
  FOREIGN KEY(sid,did) REFERENCES draft(sid,did),
  FOREIGN KEY(sid,qid,aid) REFERENCES answer(sid,qid,aid),
  FOREIGN KEY(sid,aid,eid) REFERENCES evaluation(sid,aid,eid),
  FOREIGN KEY(sid,next_qid) REFERENCES question(sid,qid)
);
-- knowrift:statement
CREATE TABLE interaction (
  sid TEXT NOT NULL, item_id TEXT NOT NULL, seq INTEGER NOT NULL, qid TEXT NOT NULL, did TEXT NOT NULL,
  event_key TEXT NOT NULL, kind TEXT NOT NULL, occurred_at INTEGER NOT NULL, payload_json TEXT NOT NULL,
  PRIMARY KEY(sid,item_id,seq), UNIQUE(sid,event_key),
  FOREIGN KEY(sid,did) REFERENCES draft(sid,did),
  FOREIGN KEY(sid,item_id,qid) REFERENCES question(sid,item_id,qid)
);
-- knowrift:statement
CREATE TABLE outbox (
  sid TEXT NOT NULL, event_id TEXT NOT NULL, did TEXT NOT NULL,
  kind TEXT NOT NULL CHECK(kind IN ('EVALUATE','ADVANCE','NOTICE','SUMMARY')),
  dedup_key TEXT NOT NULL, body_ref TEXT NOT NULL,
  state TEXT NOT NULL DEFAULT 'PENDING'
    CHECK(state IN ('PENDING','CLAIMED','RUNNING','RETRY_WAIT','SUCCEEDED','FAILED','UNKNOWN','CANCELLED')),
  created_at INTEGER NOT NULL CHECK(created_at>=0),
  attempt_count INTEGER NOT NULL DEFAULT 0, max_attempts INTEGER NOT NULL,
  claim_version INTEGER NOT NULL DEFAULT 0,
  next_retry_at INTEGER, claimed_at INTEGER, lease_until INTEGER, worker_id TEXT,
  last_error_code TEXT, finished_at INTEGER,
  PRIMARY KEY(sid,event_id), UNIQUE(sid,kind,dedup_key),
  FOREIGN KEY(sid,did) REFERENCES draft(sid,did),
  CHECK(typeof(created_at)='integer' AND typeof(claim_version)='integer'
        AND typeof(next_retry_at) IN ('null','integer') AND typeof(claimed_at) IN ('null','integer')
        AND typeof(lease_until) IN ('null','integer') AND typeof(finished_at) IN ('null','integer')),
  CHECK(typeof(attempt_count)='integer' AND typeof(max_attempts)='integer'
        AND max_attempts>0 AND attempt_count BETWEEN 0 AND max_attempts
        AND claim_version=attempt_count AND (kind<>'EVALUATE' OR max_attempts=1)),
  CHECK((state IN ('CLAIMED','RUNNING') AND worker_id IS NOT NULL AND length(trim(worker_id))>0
         AND claimed_at IS NOT NULL AND lease_until IS NOT NULL
         AND claimed_at>=created_at AND lease_until>claimed_at)
     OR (state NOT IN ('CLAIMED','RUNNING') AND worker_id IS NULL AND claimed_at IS NULL AND lease_until IS NULL)),
  CHECK((state='RETRY_WAIT' AND next_retry_at IS NOT NULL AND next_retry_at>created_at
          AND attempt_count<max_attempts AND kind<>'EVALUATE')
     OR (state<>'RETRY_WAIT' AND next_retry_at IS NULL)),
  CHECK((state IN ('SUCCEEDED','FAILED','UNKNOWN','CANCELLED') AND finished_at IS NOT NULL AND finished_at>=created_at)
     OR (state IN ('PENDING','CLAIMED','RUNNING','RETRY_WAIT') AND finished_at IS NULL)),
  CHECK(state NOT IN ('RETRY_WAIT','FAILED','UNKNOWN') OR
        (last_error_code IS NOT NULL AND length(trim(last_error_code))>0)),
  CHECK(state<>'UNKNOWN' OR kind='EVALUATE')
);
-- knowrift:statement
CREATE INDEX ix_pending ON outbox(state,created_at,event_id);
-- knowrift:statement
CREATE INDEX ix_retry ON outbox(next_retry_at) WHERE state='RETRY_WAIT';
-- knowrift:statement
CREATE INDEX ix_lease ON outbox(lease_until) WHERE state IN ('CLAIMED','RUNNING');
-- knowrift:statement
CREATE TABLE summary_task (
  audience TEXT NOT NULL CHECK(audience IN ('PROGRESS','FULL')),
  sid TEXT NOT NULL, save_id TEXT NOT NULL, state TEXT NOT NULL, file_ref TEXT,
  PRIMARY KEY(sid,save_id), FOREIGN KEY(sid,save_id) REFERENCES savepoint_record(sid,save_id)
);
-- knowrift:statement
CREATE INDEX ix_attempt_draft ON attempt(sid,did,state);
-- knowrift:statement
CREATE INDEX ix_answer_draft ON answer(sid,did);
-- knowrift:statement
CREATE INDEX ix_eval_draft ON evaluation(sid,did);
-- knowrift:statement
CREATE TRIGGER draft_start BEFORE INSERT ON draft
WHEN NEW.state<>'ACTIVE' OR EXISTS(SELECT 1 FROM savepoint_record WHERE sid=NEW.sid AND save_id=NEW.base_save_id AND finished=1)
 OR NOT EXISTS (
  SELECT 1 FROM session WHERE sid=NEW.sid AND head_save_id IS NEW.base_save_id)
BEGIN SELECT RAISE(ABORT,'INVALID_DRAFT_BASE'); END;
-- knowrift:statement
CREATE TRIGGER draft_guard BEFORE UPDATE ON draft
WHEN OLD.state<>'ACTIVE' OR NEW.sid<>OLD.sid OR NEW.did<>OLD.did
  OR NEW.base_save_id IS NOT OLD.base_save_id
  OR (NEW.state<>'ACTIVE' AND EXISTS (
    SELECT 1 FROM attempt WHERE sid=OLD.sid AND did=OLD.did AND state IN ('QUEUED','RUNNING')))
  OR (NEW.state='SAVED' AND NOT EXISTS (
    SELECT 1 FROM savepoint_record WHERE sid=OLD.sid AND did=OLD.did))
  OR (NEW.state='DISCARDED' AND EXISTS (
    SELECT 1 FROM savepoint_record WHERE sid=OLD.sid AND did=OLD.did))
BEGIN SELECT RAISE(ABORT,'INVALID_DRAFT_TRANSITION'); END;
-- knowrift:statement
CREATE TRIGGER draft_no_delete BEFORE DELETE ON draft
BEGIN SELECT RAISE(ABORT,'DRAFT_ID_RETAINED'); END;
-- knowrift:statement
CREATE TRIGGER check_item_ins BEFORE INSERT ON check_item
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=NEW.sid AND did=NEW.did AND state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER check_item_upd BEFORE UPDATE ON check_item
WHEN 1
BEGIN SELECT RAISE(ABORT,'IMMUTABLE_RECORD'); END;
-- knowrift:statement
CREATE TRIGGER check_item_del BEFORE DELETE ON check_item
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=OLD.sid AND did=OLD.did AND state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER question_ins BEFORE INSERT ON question
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=NEW.sid AND did=NEW.did AND state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER question_upd BEFORE UPDATE ON question
WHEN 1
BEGIN SELECT RAISE(ABORT,'IMMUTABLE_RECORD'); END;
-- knowrift:statement
CREATE TRIGGER question_del BEFORE DELETE ON question
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=OLD.sid AND did=OLD.did AND state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER recording_ins BEFORE INSERT ON recording
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=NEW.sid AND did=NEW.did AND state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER recording_upd BEFORE UPDATE ON recording
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=NEW.sid AND did=NEW.did AND state='ACTIVE')
  OR OLD.sid IS NOT NEW.sid OR OLD.did IS NOT NEW.did OR OLD.qid IS NOT NEW.qid OR OLD.rid IS NOT NEW.rid
BEGIN SELECT RAISE(ABORT,'INVALID_DRAFT_WRITE'); END;
-- knowrift:statement
CREATE TRIGGER recording_del BEFORE DELETE ON recording
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=OLD.sid AND did=OLD.did AND state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER answer_ins BEFORE INSERT ON answer
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=NEW.sid AND did=NEW.did AND state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER answer_upd BEFORE UPDATE ON answer
WHEN 1
BEGIN SELECT RAISE(ABORT,'IMMUTABLE_RECORD'); END;
-- knowrift:statement
CREATE TRIGGER answer_del BEFORE DELETE ON answer
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=OLD.sid AND did=OLD.did AND state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER attempt_ins BEFORE INSERT ON attempt
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=NEW.sid AND did=NEW.did AND state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER attempt_upd BEFORE UPDATE ON attempt
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=NEW.sid AND did=NEW.did AND state='ACTIVE')
  OR OLD.sid IS NOT NEW.sid OR OLD.did IS NOT NEW.did OR OLD.aid IS NOT NEW.aid OR OLD.tid IS NOT NEW.tid OR OLD.previous_tid IS NOT NEW.previous_tid OR OLD.start_tick IS NOT NEW.start_tick OR OLD.deadline_tick IS NOT NEW.deadline_tick
BEGIN SELECT RAISE(ABORT,'INVALID_DRAFT_WRITE'); END;
-- knowrift:statement
CREATE TRIGGER attempt_del BEFORE DELETE ON attempt
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=OLD.sid AND did=OLD.did AND state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER evaluation_ins BEFORE INSERT ON evaluation
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=NEW.sid AND did=NEW.did AND state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER evaluation_upd BEFORE UPDATE ON evaluation
WHEN 1
BEGIN SELECT RAISE(ABORT,'IMMUTABLE_RECORD'); END;
-- knowrift:statement
CREATE TRIGGER evaluation_del BEFORE DELETE ON evaluation
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=OLD.sid AND did=OLD.did AND state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER adoption_ins BEFORE INSERT ON adoption
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=NEW.sid AND did=NEW.did AND state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER adoption_upd BEFORE UPDATE ON adoption
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=NEW.sid AND did=NEW.did AND state='ACTIVE')
  OR OLD.sid IS NOT NEW.sid OR OLD.did IS NOT NEW.did OR OLD.aid IS NOT NEW.aid
BEGIN SELECT RAISE(ABORT,'INVALID_DRAFT_WRITE'); END;
-- knowrift:statement
CREATE TRIGGER adoption_del BEFORE DELETE ON adoption
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=OLD.sid AND did=OLD.did AND state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER progress_ins BEFORE INSERT ON progress
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=NEW.sid AND did=NEW.did AND state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER progress_upd BEFORE UPDATE ON progress
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=NEW.sid AND did=NEW.did AND state='ACTIVE')
  OR OLD.sid IS NOT NEW.sid OR OLD.did IS NOT NEW.did OR OLD.item_id IS NOT NEW.item_id
BEGIN SELECT RAISE(ABORT,'INVALID_DRAFT_WRITE'); END;
-- knowrift:statement
CREATE TRIGGER progress_del BEFORE DELETE ON progress
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=OLD.sid AND did=OLD.did AND state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER advancement_ins BEFORE INSERT ON advancement
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=NEW.sid AND did=NEW.did AND state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER advancement_upd BEFORE UPDATE ON advancement
WHEN 1
BEGIN SELECT RAISE(ABORT,'IMMUTABLE_RECORD'); END;
-- knowrift:statement
CREATE TRIGGER advancement_del BEFORE DELETE ON advancement
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=OLD.sid AND did=OLD.did AND state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER interaction_ins BEFORE INSERT ON interaction
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=NEW.sid AND did=NEW.did AND state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER interaction_upd BEFORE UPDATE ON interaction
WHEN 1
BEGIN SELECT RAISE(ABORT,'IMMUTABLE_RECORD'); END;
-- knowrift:statement
CREATE TRIGGER interaction_del BEFORE DELETE ON interaction
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=OLD.sid AND did=OLD.did AND state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER answer_receipt_ins BEFORE INSERT ON answer_receipt
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=NEW.sid AND did=NEW.did AND state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER answer_receipt_upd BEFORE UPDATE ON answer_receipt
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=NEW.sid AND did=NEW.did AND state='ACTIVE')
  OR OLD.sid IS NOT NEW.sid OR OLD.did IS NOT NEW.did OR OLD.submit_key IS NOT NEW.submit_key OR OLD.accepted_cv IS NOT NEW.accepted_cv
  OR NEW.aid IS NOT NULL OR NEW.initial_tid IS NOT NULL OR NEW.digest IS NOT NULL
BEGIN SELECT RAISE(ABORT,'INVALID_DRAFT_WRITE'); END;
-- knowrift:statement
CREATE TRIGGER answer_receipt_del BEFORE DELETE ON answer_receipt
WHEN 1
BEGIN SELECT RAISE(ABORT,'RECORD_RETAINED'); END;
-- knowrift:statement
CREATE TRIGGER retry_receipt_ins BEFORE INSERT ON retry_receipt
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=NEW.sid AND did=NEW.did AND state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER retry_receipt_upd BEFORE UPDATE ON retry_receipt
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=NEW.sid AND did=NEW.did AND state='ACTIVE')
  OR OLD.sid IS NOT NEW.sid OR OLD.did IS NOT NEW.did OR OLD.aid IS NOT NEW.aid OR OLD.retry_key IS NOT NEW.retry_key OR OLD.accepted_cv IS NOT NEW.accepted_cv
  OR NEW.tid IS NOT NULL OR NEW.digest IS NOT NULL
BEGIN SELECT RAISE(ABORT,'INVALID_DRAFT_WRITE'); END;
-- knowrift:statement
CREATE TRIGGER retry_receipt_del BEFORE DELETE ON retry_receipt
WHEN 1
BEGIN SELECT RAISE(ABORT,'RECORD_RETAINED'); END;
-- knowrift:statement
CREATE TRIGGER savepoint_record_ins BEFORE INSERT ON savepoint_record
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=NEW.sid AND did=NEW.did AND state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER savepoint_record_upd BEFORE UPDATE ON savepoint_record
WHEN 1
BEGIN SELECT RAISE(ABORT,'IMMUTABLE_RECORD'); END;
-- knowrift:statement
CREATE TRIGGER savepoint_record_del BEFORE DELETE ON savepoint_record
WHEN 1
BEGIN SELECT RAISE(ABORT,'RECORD_RETAINED'); END;
-- knowrift:statement
CREATE TRIGGER op_receipt_ins BEFORE INSERT ON op_receipt
WHEN NOT EXISTS (SELECT 1 FROM draft WHERE sid=NEW.sid AND did=NEW.did AND state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER op_receipt_upd BEFORE UPDATE ON op_receipt
WHEN 1
BEGIN SELECT RAISE(ABORT,'IMMUTABLE_RECORD'); END;
-- knowrift:statement
CREATE TRIGGER op_receipt_del BEFORE DELETE ON op_receipt
WHEN 1
BEGIN SELECT RAISE(ABORT,'RECORD_RETAINED'); END;
-- knowrift:statement
CREATE TRIGGER rubric_ins BEFORE INSERT ON rubric
WHEN NOT EXISTS (SELECT 1 FROM check_item p JOIN draft d USING(sid,did)
  WHERE p.sid=NEW.sid AND p.item_id=NEW.item_id AND d.state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER rubric_upd BEFORE UPDATE ON rubric
WHEN 1
BEGIN SELECT RAISE(ABORT,'IMMUTABLE_RECORD'); END;
-- knowrift:statement
CREATE TRIGGER rubric_del BEFORE DELETE ON rubric
WHEN NOT EXISTS (SELECT 1 FROM check_item p JOIN draft d USING(sid,did)
  WHERE p.sid=OLD.sid AND p.item_id=OLD.item_id AND d.state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER question_source_ins BEFORE INSERT ON question_source
WHEN NOT EXISTS (SELECT 1 FROM question p JOIN draft d USING(sid,did)
  WHERE p.sid=NEW.sid AND p.qid=NEW.qid AND d.state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER question_source_upd BEFORE UPDATE ON question_source
WHEN 1
BEGIN SELECT RAISE(ABORT,'IMMUTABLE_RECORD'); END;
-- knowrift:statement
CREATE TRIGGER question_source_del BEFORE DELETE ON question_source
WHEN NOT EXISTS (SELECT 1 FROM question p JOIN draft d USING(sid,did)
  WHERE p.sid=OLD.sid AND p.qid=OLD.qid AND d.state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER finding_ins BEFORE INSERT ON finding
WHEN NOT EXISTS (SELECT 1 FROM evaluation p JOIN draft d USING(sid,did)
  WHERE p.sid=NEW.sid AND p.eid=NEW.eid AND d.state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER finding_upd BEFORE UPDATE ON finding
WHEN 1
BEGIN SELECT RAISE(ABORT,'IMMUTABLE_RECORD'); END;
-- knowrift:statement
CREATE TRIGGER finding_del BEFORE DELETE ON finding
WHEN NOT EXISTS (SELECT 1 FROM evaluation p JOIN draft d USING(sid,did)
  WHERE p.sid=OLD.sid AND p.eid=OLD.eid AND d.state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER citation_ins BEFORE INSERT ON citation
WHEN NOT EXISTS (SELECT 1 FROM evaluation p JOIN draft d USING(sid,did)
  WHERE p.sid=NEW.sid AND p.eid=NEW.eid AND d.state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER citation_upd BEFORE UPDATE ON citation
WHEN 1
BEGIN SELECT RAISE(ABORT,'IMMUTABLE_RECORD'); END;
-- knowrift:statement
CREATE TRIGGER citation_del BEFORE DELETE ON citation
WHEN NOT EXISTS (SELECT 1 FROM evaluation p JOIN draft d USING(sid,did)
  WHERE p.sid=OLD.sid AND p.eid=OLD.eid AND d.state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'DRAFT_NOT_ACTIVE'); END;
-- knowrift:statement
CREATE TRIGGER finding_scope BEFORE INSERT ON finding
WHEN NOT EXISTS (
  SELECT 1 FROM evaluation e JOIN answer a USING(sid,aid) JOIN question q USING(sid,qid)
  WHERE e.sid=NEW.sid AND e.eid=NEW.eid AND q.item_id=NEW.item_id)
BEGIN SELECT RAISE(ABORT,'FINDING_ITEM_MISMATCH'); END;
-- knowrift:statement
CREATE TRIGGER attempt_start BEFORE INSERT ON attempt
WHEN NEW.state<>'QUEUED' OR NEW.retryable<>0 OR
  (NEW.previous_tid IS NULL AND NOT EXISTS (
    SELECT 1 FROM answer WHERE sid=NEW.sid AND aid=NEW.aid AND did=NEW.did)) OR
  (NEW.previous_tid IS NOT NULL AND NOT EXISTS (
    SELECT 1 FROM attempt WHERE sid=NEW.sid AND aid=NEW.aid AND tid=NEW.previous_tid
      AND state IN ('FAILED','TIMED_OUT','CANCELLED') AND retryable=1))
BEGIN SELECT RAISE(ABORT,'INVALID_ATTEMPT_START'); END;
-- knowrift:statement
CREATE TRIGGER attempt_transition BEFORE UPDATE ON attempt
WHEN NOT ((OLD.state='QUEUED' AND NEW.state='RUNNING') OR
  (OLD.state IN ('QUEUED','RUNNING') AND NEW.state IN ('FAILED','TIMED_OUT','CANCELLED','COMPLETED')))
  OR (NEW.state IN ('RUNNING','COMPLETED') AND NEW.retryable<>0)
BEGIN SELECT RAISE(ABORT,'INVALID_ATTEMPT_TRANSITION'); END;
-- knowrift:statement
CREATE TRIGGER evaluation_completed BEFORE INSERT ON evaluation
WHEN NEW.tid IS NOT NULL AND NOT EXISTS (
  SELECT 1 FROM attempt WHERE sid=NEW.sid AND did=NEW.did AND aid=NEW.aid
    AND tid=NEW.tid AND state='COMPLETED')
BEGIN SELECT RAISE(ABORT,'ATTEMPT_NOT_COMPLETED'); END;
-- knowrift:statement
CREATE TRIGGER evaluation_review BEFORE INSERT ON evaluation
WHEN NEW.tid IS NULL AND NEW.reviewed_eid IS NOT (
  WITH RECURSIVE layers(did,depth) AS (
    SELECT NEW.did,0
    UNION ALL
    SELECT p.did,l.depth+1 FROM layers l
      JOIN draft d ON d.sid=NEW.sid AND d.did=l.did
      JOIN savepoint_record p ON p.sid=d.sid AND p.save_id=d.base_save_id
  )
  SELECT a.eid FROM layers l JOIN adoption a ON a.sid=NEW.sid AND a.did=l.did
    WHERE a.aid=NEW.aid ORDER BY l.depth LIMIT 1)
BEGIN SELECT RAISE(ABORT,'STALE_REVIEW_BASE'); END;
-- knowrift:statement
CREATE TRIGGER media_guard BEFORE INSERT ON retained_media
WHEN NOT EXISTS (
  SELECT 1 FROM answer a JOIN draft d USING(sid,did)
  WHERE a.sid=NEW.sid AND a.rid=NEW.rid AND d.state='ACTIVE'
    AND ((NEW.kind='AUDIO' AND a.keep_audio=1) OR (NEW.kind='TRANSCRIPT' AND a.keep_transcript=1)))
BEGIN SELECT RAISE(ABORT,'MEDIA_NOT_SELECTED'); END;
-- knowrift:statement
CREATE TRIGGER media_status_only BEFORE UPDATE ON retained_media
WHEN OLD.sid<>NEW.sid OR OLD.rid<>NEW.rid OR OLD.kind<>NEW.kind
  OR OLD.file_ref<>NEW.file_ref OR OLD.expires_at<>NEW.expires_at
BEGIN SELECT RAISE(ABORT,'MEDIA_POLICY_IMMUTABLE'); END;
-- knowrift:statement
CREATE TRIGGER session_new BEFORE INSERT ON session
WHEN NEW.head_save_id IS NOT NULL
BEGIN SELECT RAISE(ABORT,'SESSION_STARTS_EMPTY'); END;
-- knowrift:statement
CREATE TRIGGER session_head BEFORE UPDATE ON session
WHEN OLD.sid<>NEW.sid OR OLD.project_id<>NEW.project_id OR NEW.mode<>OLD.mode OR
 (NEW.head_save_id IS NOT OLD.head_save_id AND NOT EXISTS (
   SELECT 1 FROM savepoint_record p JOIN draft d USING(sid,did)
    WHERE p.sid=OLD.sid AND p.save_id=NEW.head_save_id AND d.state='SAVED'
      AND d.base_save_id IS OLD.head_save_id))
BEGIN SELECT RAISE(ABORT,'INVALID_SESSION_HEAD'); END;
-- knowrift:statement
CREATE TRIGGER outbox_new BEFORE INSERT ON outbox
WHEN NEW.state<>'PENDING' OR NEW.attempt_count<>0 OR NEW.last_error_code IS NOT NULL
  OR (NEW.kind<>'SUMMARY' AND NOT EXISTS (
    SELECT 1 FROM draft WHERE sid=NEW.sid AND did=NEW.did AND state='ACTIVE'))
  OR (NEW.kind='SUMMARY' AND NOT EXISTS (
    SELECT 1 FROM savepoint_record p JOIN draft d USING(sid,did)
    WHERE p.sid=NEW.sid AND p.did=NEW.did AND p.save_id=NEW.body_ref AND d.state IN ('ACTIVE','SAVED')))
BEGIN SELECT RAISE(ABORT,'INVALID_OUTBOX_START'); END;
-- knowrift:statement
CREATE TRIGGER outbox_status_only BEFORE UPDATE ON outbox
WHEN OLD.sid<>NEW.sid OR OLD.did<>NEW.did OR OLD.event_id<>NEW.event_id
  OR OLD.kind<>NEW.kind OR OLD.dedup_key<>NEW.dedup_key OR OLD.body_ref<>NEW.body_ref
  OR OLD.created_at<>NEW.created_at OR OLD.max_attempts<>NEW.max_attempts
BEGIN SELECT RAISE(ABORT,'OUTBOX_ID_IMMUTABLE'); END;
-- knowrift:statement
CREATE TRIGGER outbox_transition BEFORE UPDATE ON outbox
WHEN NOT (
    (OLD.state='PENDING' AND NEW.state IN ('CLAIMED','CANCELLED','FAILED'))
 OR (OLD.state='CLAIMED' AND NEW.state IN ('RUNNING','RETRY_WAIT','FAILED','CANCELLED'))
 OR (OLD.state='RUNNING' AND NEW.state IN ('SUCCEEDED','RETRY_WAIT','FAILED','CANCELLED','UNKNOWN'))
 OR (OLD.state='RETRY_WAIT' AND NEW.state IN ('PENDING','CANCELLED','FAILED'))
 OR (OLD.state IN ('CLAIMED','RUNNING') AND NEW.state=OLD.state AND NEW.lease_until>OLD.lease_until))
 OR NEW.attempt_count<>OLD.attempt_count+(OLD.state='PENDING' AND NEW.state='CLAIMED')
 OR (OLD.state IN ('CLAIMED','RUNNING') AND NEW.state IN ('CLAIMED','RUNNING')
     AND (NEW.worker_id<>OLD.worker_id OR NEW.claimed_at<>OLD.claimed_at OR NEW.lease_until<OLD.lease_until))
 OR (NEW.kind='SUMMARY' AND NOT EXISTS (
    SELECT 1 FROM draft WHERE sid=NEW.sid AND did=NEW.did AND state='SAVED'))
 OR (NEW.kind<>'SUMMARY' AND NOT EXISTS (
    SELECT 1 FROM draft WHERE sid=NEW.sid AND did=NEW.did AND state='ACTIVE'))
BEGIN SELECT RAISE(ABORT,'INVALID_OUTBOX_TRANSITION'); END;
-- knowrift:statement
CREATE TRIGGER outbox_close BEFORE UPDATE OF state ON draft
WHEN NEW.state IN ('SAVED','DISCARDED') AND EXISTS (
  SELECT 1 FROM outbox WHERE sid=OLD.sid AND did=OLD.did
    AND (NEW.state='DISCARDED' OR kind<>'SUMMARY')
    AND state IN ('PENDING','CLAIMED','RUNNING','RETRY_WAIT'))
BEGIN SELECT RAISE(ABORT,'OPEN_OUTBOX_EVENT'); END;
-- knowrift:statement
CREATE TRIGGER answer_receipt_source BEFORE INSERT ON answer_receipt
WHEN NOT EXISTS (SELECT 1 FROM attempt WHERE sid=NEW.sid AND tid=NEW.initial_tid
  AND aid=NEW.aid AND did=NEW.did AND previous_tid IS NULL)
BEGIN SELECT RAISE(ABORT,'EXPECTED_INITIAL_ATTEMPT'); END;
-- knowrift:statement
CREATE TRIGGER retry_receipt_source BEFORE INSERT ON retry_receipt
WHEN NOT EXISTS (SELECT 1 FROM attempt WHERE sid=NEW.sid AND tid=NEW.tid
  AND aid=NEW.aid AND did=NEW.did AND previous_tid IS NOT NULL)
BEGIN SELECT RAISE(ABORT,'EXPECTED_RETRY_ATTEMPT'); END;
-- knowrift:statement
CREATE TABLE answer_evidence (
  sid TEXT NOT NULL, eid TEXT NOT NULL, point_id TEXT NOT NULL, item_id TEXT NOT NULL,
  aid TEXT NOT NULL, qid TEXT NOT NULL, interaction_seq INTEGER NOT NULL,
  start_offset INTEGER NOT NULL, end_offset INTEGER NOT NULL, quote TEXT NOT NULL,
  independent INTEGER NOT NULL CHECK(independent IN (0,1)),
  verification_reason TEXT NOT NULL CHECK(length(trim(verification_reason))>0),
  PRIMARY KEY(sid,eid,point_id,aid,start_offset,end_offset),
  FOREIGN KEY(sid,eid,point_id) REFERENCES finding(sid,eid,point_id) ON DELETE CASCADE,
  FOREIGN KEY(sid,qid,aid) REFERENCES answer(sid,qid,aid),
  FOREIGN KEY(sid,item_id,interaction_seq) REFERENCES interaction(sid,item_id,seq),
  CHECK(typeof(start_offset)='integer' AND typeof(end_offset)='integer'
    AND start_offset>=0 AND end_offset>start_offset AND length(quote)=end_offset-start_offset)
);
-- knowrift:statement
CREATE INDEX ix_evidence_answer ON answer_evidence(sid,aid);
-- knowrift:statement
CREATE TRIGGER evidence_source BEFORE INSERT ON answer_evidence
WHEN NOT EXISTS (
  SELECT 1 FROM finding f
    JOIN evaluation e USING(sid,eid)
    JOIN draft d ON d.sid=e.sid AND d.did=e.did
    JOIN answer target ON target.sid=e.sid AND target.aid=e.aid
    JOIN question tq ON tq.sid=e.sid AND tq.qid=target.qid
    JOIN answer a ON a.sid=e.sid AND a.aid=NEW.aid AND a.qid=NEW.qid
    JOIN question sq ON sq.sid=a.sid AND sq.qid=a.qid
    JOIN interaction i ON i.sid=a.sid AND i.item_id=sq.item_id AND i.qid=a.qid AND i.did=a.did
  WHERE f.sid=NEW.sid AND f.eid=NEW.eid AND f.point_id=NEW.point_id AND f.item_id=NEW.item_id
    AND d.state='ACTIVE' AND sq.item_id=f.item_id AND tq.item_id=sq.item_id AND sq.ordinal<=tq.ordinal
    AND i.seq=NEW.interaction_seq AND i.kind='ANSWER'
    AND json_extract(i.payload_json,'$.answerId')=a.aid
    AND instr(a.confirmed_text,char(0))=0
    AND substr(a.confirmed_text,NEW.start_offset+1,NEW.end_offset-NEW.start_offset)=NEW.quote)
BEGIN SELECT RAISE(ABORT,'INVALID_ANSWER_EVIDENCE'); END;
-- knowrift:statement
CREATE TRIGGER evidence_no_update BEFORE UPDATE ON answer_evidence
BEGIN SELECT RAISE(ABORT,'IMMUTABLE_EVIDENCE'); END;
-- knowrift:statement
CREATE TRIGGER evidence_parent_delete BEFORE DELETE ON answer_evidence
WHEN EXISTS (SELECT 1 FROM finding WHERE sid=OLD.sid AND eid=OLD.eid AND point_id=OLD.point_id)
BEGIN SELECT RAISE(ABORT,'DELETE_WITH_FINDING'); END;
-- knowrift:statement
CREATE TABLE model_call (
  sid TEXT NOT NULL, tid TEXT NOT NULL, call_id TEXT NOT NULL CHECK(length(trim(call_id))>0),
  provider_id TEXT NOT NULL, model_version TEXT NOT NULL,
  input_tokens INTEGER CHECK(input_tokens IS NULL OR (typeof(input_tokens)='integer' AND input_tokens>=0)),
  output_tokens INTEGER CHECK(output_tokens IS NULL OR (typeof(output_tokens)='integer' AND output_tokens>=0)),
  request_digest TEXT NOT NULL CHECK(length(request_digest)>0), auth_version TEXT NOT NULL,
  state TEXT NOT NULL DEFAULT 'RESERVED' CHECK(state IN ('RESERVED','DISPATCHING','SUCCEEDED','FAILED','CANCELLED','UNKNOWN')),
  reserved_at INTEGER NOT NULL, started_at INTEGER, finished_at INTEGER,
  elapsed_ms INTEGER, result_ref TEXT, error_code TEXT,
  PRIMARY KEY(sid,tid,call_id),
  FOREIGN KEY(sid,tid) REFERENCES attempt(sid,tid) ON DELETE CASCADE,
  CHECK(typeof(reserved_at)='integer' AND reserved_at>=0
    AND typeof(started_at) IN ('null','integer') AND typeof(finished_at) IN ('null','integer')
    AND typeof(elapsed_ms) IN ('null','integer') AND (elapsed_ms IS NULL OR elapsed_ms>=0)),
  CHECK(length(trim(auth_version))>0 AND (state NOT IN ('RESERVED','DISPATCHING') OR error_code IS NULL)),
  CHECK((state IN ('RESERVED','CANCELLED') AND started_at IS NULL) OR
    (state NOT IN ('RESERVED','CANCELLED') AND started_at IS NOT NULL AND started_at>=reserved_at)),
  CHECK((state IN ('RESERVED','DISPATCHING') AND finished_at IS NULL AND elapsed_ms IS NULL)
    OR (state NOT IN ('RESERVED','DISPATCHING') AND finished_at IS NOT NULL
      AND finished_at>=coalesce(started_at,reserved_at))),
  CHECK((state='SUCCEEDED' AND result_ref IS NOT NULL AND length(trim(result_ref))>0 AND error_code IS NULL)
    OR (state<>'SUCCEEDED' AND result_ref IS NULL)),
  CHECK(state NOT IN ('FAILED','UNKNOWN','CANCELLED') OR (error_code IS NOT NULL AND length(trim(error_code))>0))
);
-- knowrift:statement
CREATE TRIGGER model_call_reserve BEFORE INSERT ON model_call
WHEN NEW.state<>'RESERVED' OR NOT EXISTS (
    SELECT 1 FROM attempt a JOIN draft d USING(sid,did)
     WHERE a.sid=NEW.sid AND a.tid=NEW.tid AND a.state='RUNNING' AND d.state='ACTIVE')
  OR EXISTS (SELECT 1 FROM model_call WHERE sid=NEW.sid AND tid=NEW.tid AND state='UNKNOWN')
  OR EXISTS (SELECT 1 FROM tool_call WHERE sid=NEW.sid AND tid=NEW.tid AND state='UNKNOWN')
  OR (SELECT count(*) FROM model_call WHERE sid=NEW.sid AND tid=NEW.tid)>=4
BEGIN SELECT RAISE(ABORT,'CALL_NOT_ADMISSIBLE'); END;
-- knowrift:statement
CREATE TRIGGER model_call_transition BEFORE UPDATE ON model_call
WHEN NEW.sid<>OLD.sid OR NEW.tid<>OLD.tid OR NEW.call_id<>OLD.call_id
  OR NEW.request_digest<>OLD.request_digest OR NEW.auth_version<>OLD.auth_version
  OR NEW.reserved_at<>OLD.reserved_at OR NEW.provider_id<>OLD.provider_id OR NEW.model_version<>OLD.model_version
  OR NOT ((OLD.state='RESERVED' AND NEW.state IN ('DISPATCHING','CANCELLED'))
    OR (OLD.state='DISPATCHING' AND NEW.state IN ('SUCCEEDED','FAILED','UNKNOWN')
      AND NEW.started_at=OLD.started_at))
  OR (NEW.state='DISPATCHING' AND (
    EXISTS (SELECT 1 FROM model_call WHERE sid=NEW.sid AND tid=NEW.tid AND state='UNKNOWN')
    OR EXISTS (SELECT 1 FROM tool_call WHERE sid=NEW.sid AND tid=NEW.tid AND state='UNKNOWN')))
  OR NOT EXISTS (SELECT 1 FROM attempt a JOIN draft d USING(sid,did)
    WHERE a.sid=OLD.sid AND a.tid=OLD.tid AND a.state='RUNNING' AND d.state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'INVALID_CALL_TRANSITION'); END;
-- knowrift:statement
CREATE TRIGGER model_call_parent_delete BEFORE DELETE ON model_call
WHEN EXISTS (SELECT 1 FROM attempt WHERE sid=OLD.sid AND tid=OLD.tid)
BEGIN SELECT RAISE(ABORT,'DELETE_WITH_ATTEMPT'); END;
-- knowrift:statement
CREATE TABLE tool_call (
  sid TEXT NOT NULL, tid TEXT NOT NULL, call_id TEXT NOT NULL CHECK(length(trim(call_id))>0),
  tool_name TEXT NOT NULL CHECK(tool_name IN ('readFragment','retrieveEvidence','searchWeb','readPage')),
  tool_version TEXT NOT NULL,
  request_digest TEXT NOT NULL CHECK(length(request_digest)>0), auth_version TEXT NOT NULL,
  state TEXT NOT NULL DEFAULT 'RESERVED' CHECK(state IN ('RESERVED','DISPATCHING','SUCCEEDED','FAILED','CANCELLED','UNKNOWN')),
  reserved_at INTEGER NOT NULL, started_at INTEGER, finished_at INTEGER,
  elapsed_ms INTEGER, result_ref TEXT, error_code TEXT,
  PRIMARY KEY(sid,tid,call_id),
  FOREIGN KEY(sid,tid) REFERENCES attempt(sid,tid) ON DELETE CASCADE,
  CHECK(typeof(reserved_at)='integer' AND reserved_at>=0
    AND typeof(started_at) IN ('null','integer') AND typeof(finished_at) IN ('null','integer')
    AND typeof(elapsed_ms) IN ('null','integer') AND (elapsed_ms IS NULL OR elapsed_ms>=0)),
  CHECK(length(trim(auth_version))>0 AND (state NOT IN ('RESERVED','DISPATCHING') OR error_code IS NULL)),
  CHECK((state IN ('RESERVED','CANCELLED') AND started_at IS NULL) OR
    (state NOT IN ('RESERVED','CANCELLED') AND started_at IS NOT NULL AND started_at>=reserved_at)),
  CHECK((state IN ('RESERVED','DISPATCHING') AND finished_at IS NULL AND elapsed_ms IS NULL)
    OR (state NOT IN ('RESERVED','DISPATCHING') AND finished_at IS NOT NULL
      AND finished_at>=coalesce(started_at,reserved_at))),
  CHECK((state='SUCCEEDED' AND result_ref IS NOT NULL AND length(trim(result_ref))>0 AND error_code IS NULL)
    OR (state<>'SUCCEEDED' AND result_ref IS NULL)),
  CHECK(state NOT IN ('FAILED','UNKNOWN','CANCELLED') OR (error_code IS NOT NULL AND length(trim(error_code))>0))
);
-- knowrift:statement
CREATE TRIGGER tool_call_reserve BEFORE INSERT ON tool_call
WHEN NEW.state<>'RESERVED' OR NOT EXISTS (
    SELECT 1 FROM attempt a JOIN draft d USING(sid,did)
     WHERE a.sid=NEW.sid AND a.tid=NEW.tid AND a.state='RUNNING' AND d.state='ACTIVE')
  OR EXISTS (SELECT 1 FROM model_call WHERE sid=NEW.sid AND tid=NEW.tid AND state='UNKNOWN')
  OR EXISTS (SELECT 1 FROM tool_call WHERE sid=NEW.sid AND tid=NEW.tid AND state='UNKNOWN')
  OR (SELECT count(*) FROM tool_call WHERE sid=NEW.sid AND tid=NEW.tid)>=5
  OR (NEW.tool_name='searchWeb' AND
    (SELECT count(*) FROM tool_call WHERE sid=NEW.sid AND tid=NEW.tid AND tool_name='searchWeb')>=2)
BEGIN SELECT RAISE(ABORT,'CALL_NOT_ADMISSIBLE'); END;
-- knowrift:statement
CREATE TRIGGER tool_call_transition BEFORE UPDATE ON tool_call
WHEN NEW.sid<>OLD.sid OR NEW.tid<>OLD.tid OR NEW.call_id<>OLD.call_id
  OR NEW.request_digest<>OLD.request_digest OR NEW.auth_version<>OLD.auth_version
  OR NEW.reserved_at<>OLD.reserved_at OR NEW.tool_name<>OLD.tool_name OR NEW.tool_version<>OLD.tool_version
  OR NOT ((OLD.state='RESERVED' AND NEW.state IN ('DISPATCHING','CANCELLED'))
    OR (OLD.state='DISPATCHING' AND NEW.state IN ('SUCCEEDED','FAILED','UNKNOWN')
      AND NEW.started_at=OLD.started_at))
  OR (NEW.state='DISPATCHING' AND (
    EXISTS (SELECT 1 FROM model_call WHERE sid=NEW.sid AND tid=NEW.tid AND state='UNKNOWN')
    OR EXISTS (SELECT 1 FROM tool_call WHERE sid=NEW.sid AND tid=NEW.tid AND state='UNKNOWN')))
  OR NOT EXISTS (SELECT 1 FROM attempt a JOIN draft d USING(sid,did)
    WHERE a.sid=OLD.sid AND a.tid=OLD.tid AND a.state='RUNNING' AND d.state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'INVALID_CALL_TRANSITION'); END;
-- knowrift:statement
CREATE TRIGGER tool_call_parent_delete BEFORE DELETE ON tool_call
WHEN EXISTS (SELECT 1 FROM attempt WHERE sid=OLD.sid AND tid=OLD.tid)
BEGIN SELECT RAISE(ABORT,'DELETE_WITH_ATTEMPT'); END;
-- knowrift:statement
CREATE TRIGGER attempt_calls_closed BEFORE UPDATE OF state ON attempt
WHEN OLD.state='RUNNING' AND NEW.state<>'RUNNING' AND (
  EXISTS (SELECT 1 FROM model_call WHERE sid=OLD.sid AND tid=OLD.tid
    AND (state IN ('RESERVED','DISPATCHING') OR (state='UNKNOWN' AND NEW.state='COMPLETED')))
  OR EXISTS (SELECT 1 FROM tool_call WHERE sid=OLD.sid AND tid=OLD.tid
    AND (state IN ('RESERVED','DISPATCHING') OR (state='UNKNOWN' AND NEW.state='COMPLETED'))))
BEGIN SELECT RAISE(ABORT,'UNRESOLVED_CALLS'); END;
-- knowrift:statement
CREATE TABLE material_revision (
  project_id TEXT NOT NULL REFERENCES project, revision_id TEXT NOT NULL, document_id TEXT NOT NULL,
  source_version TEXT NOT NULL, parse_version TEXT NOT NULL, chunk_version TEXT NOT NULL,
  scope_hash TEXT NOT NULL, fragment_count INTEGER NOT NULL CHECK(fragment_count>0),
  state TEXT NOT NULL DEFAULT 'STAGING' CHECK(state IN ('STAGING','READY')),
  PRIMARY KEY(project_id,revision_id), UNIQUE(project_id,document_id,revision_id)
);
-- knowrift:statement
CREATE TABLE material_fragment (
  project_id TEXT NOT NULL, revision_id TEXT NOT NULL, fragment_id TEXT NOT NULL,
  locator TEXT NOT NULL CHECK(length(trim(locator))>0), content_hash TEXT NOT NULL, body_ref TEXT NOT NULL,
  PRIMARY KEY(project_id,revision_id,fragment_id),
  FOREIGN KEY(project_id,revision_id) REFERENCES material_revision ON DELETE CASCADE
);
-- knowrift:statement
CREATE TRIGGER material_start BEFORE INSERT ON material_revision WHEN NEW.state<>'STAGING'
BEGIN SELECT RAISE(ABORT,'STAGE_FIRST'); END;
-- knowrift:statement
CREATE TRIGGER material_ready BEFORE UPDATE ON material_revision
WHEN OLD.state<>'STAGING' OR NEW.state<>'READY'
  OR (NEW.project_id,NEW.revision_id,NEW.document_id,NEW.source_version,NEW.parse_version,
      NEW.chunk_version,NEW.scope_hash,NEW.fragment_count) <>
     (OLD.project_id,OLD.revision_id,OLD.document_id,OLD.source_version,OLD.parse_version,
      OLD.chunk_version,OLD.scope_hash,OLD.fragment_count)
  OR NEW.fragment_count<>(SELECT count(*) FROM material_fragment
    WHERE project_id=OLD.project_id AND revision_id=OLD.revision_id)
BEGIN SELECT RAISE(ABORT,'INVALID_MATERIAL_PUBLICATION'); END;
-- knowrift:statement
CREATE TRIGGER fragment_stage BEFORE INSERT ON material_fragment
WHEN NOT EXISTS(SELECT 1 FROM material_revision WHERE project_id=NEW.project_id
  AND revision_id=NEW.revision_id AND state='STAGING')
BEGIN SELECT RAISE(ABORT,'MATERIAL_NOT_STAGING'); END;
-- knowrift:statement
CREATE TRIGGER fragment_delete BEFORE DELETE ON material_fragment
WHEN EXISTS(SELECT 1 FROM material_revision WHERE project_id=OLD.project_id
  AND revision_id=OLD.revision_id AND state='READY')
BEGIN SELECT RAISE(ABORT,'FROZEN_FRAGMENT'); END;
-- knowrift:statement
CREATE TRIGGER local_question_source BEFORE INSERT ON question_source
WHEN NEW.revision_id IS NOT NULL AND NOT EXISTS (
  SELECT 1 FROM session s JOIN material_revision m USING(project_id)
  JOIN material_fragment f USING(project_id,revision_id)
  WHERE s.sid=NEW.sid AND m.revision_id=NEW.revision_id AND f.fragment_id=NEW.fragment_id AND m.state='READY')
BEGIN SELECT RAISE(ABORT,'INVALID_LOCAL_SOURCE'); END;
-- knowrift:statement
CREATE TRIGGER retained_material BEFORE DELETE ON material_revision
WHEN EXISTS (SELECT 1 FROM question_source q JOIN session s USING(sid)
  WHERE s.project_id=OLD.project_id AND q.revision_id=OLD.revision_id)
BEGIN SELECT RAISE(ABORT,'MATERIAL_IN_USE'); END;
-- knowrift:statement
CREATE INDEX ix_question_revision ON question_source(revision_id,sid);
-- knowrift:statement
CREATE TABLE model_release (
  release_id TEXT PRIMARY KEY NOT NULL, model_id TEXT NOT NULL, model_version TEXT NOT NULL,
  backend TEXT NOT NULL, runtime_hash TEXT NOT NULL, config_hash TEXT NOT NULL,
  artifact_hash TEXT NOT NULL, dim INTEGER, verified_at INTEGER NOT NULL,
  CHECK((model_id='BGE-M3' AND typeof(dim)='integer' AND dim>0) OR
        (model_id<>'BGE-M3' AND dim IS NULL)),
  UNIQUE(model_id,backend,release_id)
);
-- knowrift:statement
CREATE TRIGGER immutable_model_release BEFORE UPDATE ON model_release
BEGIN SELECT RAISE(ABORT,'RELEASE_IMMUTABLE'); END;
-- knowrift:statement
CREATE TABLE model_head (
  model_id TEXT NOT NULL CHECK(model_id<>'BGE-M3'), backend TEXT NOT NULL, release_id TEXT NOT NULL,
  generation INTEGER NOT NULL DEFAULT 1 CHECK(typeof(generation)='integer' AND generation>0),
  PRIMARY KEY(model_id,backend),
  FOREIGN KEY(model_id,backend,release_id) REFERENCES model_release(model_id,backend,release_id)
);
-- knowrift:statement
CREATE TRIGGER head_start BEFORE INSERT ON model_head WHEN NEW.generation<>1
BEGIN SELECT RAISE(ABORT,'INVALID_GENERATION'); END;
-- knowrift:statement
CREATE TRIGGER head_next BEFORE UPDATE ON model_head
WHEN NEW.model_id<>OLD.model_id OR NEW.backend<>OLD.backend OR OLD.release_id=NEW.release_id
  OR NEW.generation<>OLD.generation+1
BEGIN SELECT RAISE(ABORT,'INVALID_RELEASE_SWITCH'); END;
-- knowrift:statement
CREATE TABLE resource_sample (
  sample_id TEXT PRIMARY KEY NOT NULL, release_id TEXT NOT NULL REFERENCES model_release ON DELETE CASCADE,
  device_profile TEXT NOT NULL, input_profile TEXT NOT NULL, phase TEXT NOT NULL,
  peak_ram INTEGER NOT NULL, peak_vram INTEGER, commit_peak INTEGER,
  load_ms INTEGER, warmup_ms INTEGER, measured_at INTEGER NOT NULL,
  CHECK(phase IN ('STARTUP','RESIDENT','WORKSPACE')),
  CHECK(typeof(peak_ram)='integer' AND peak_ram>=0),
  CHECK(peak_vram IS NULL OR (typeof(peak_vram)='integer' AND peak_vram>=0)),
  CHECK(commit_peak IS NULL OR (typeof(commit_peak)='integer' AND commit_peak>=0)),
  CHECK(load_ms IS NULL OR (typeof(load_ms)='integer' AND load_ms>=0)),
  CHECK(warmup_ms IS NULL OR (typeof(warmup_ms)='integer' AND warmup_ms>=0)),
  CHECK(phase='STARTUP' OR (load_ms IS NULL AND warmup_ms IS NULL))
);
-- knowrift:statement
CREATE INDEX ix_profile_window ON resource_sample(release_id,device_profile,input_profile,phase,measured_at DESC,sample_id);
-- knowrift:statement
CREATE TRIGGER sample_immutable BEFORE UPDATE ON resource_sample
BEGIN SELECT RAISE(ABORT,'SAMPLE_IMMUTABLE'); END;
-- knowrift:statement
CREATE TABLE model_change (
  change_id TEXT PRIMARY KEY NOT NULL, scope_key TEXT NOT NULL, old_ref TEXT NOT NULL,
  new_ref TEXT NOT NULL, expected_generation INTEGER NOT NULL,
  state TEXT NOT NULL, reason TEXT, CHECK(old_ref<>new_ref),
  CHECK(typeof(expected_generation)='integer' AND expected_generation>=1),
  CHECK(state IN ('PREPARED','OBSERVING','ACCEPTED','ABORTED','ROLLED_BACK','BLOCKED')),
  CHECK(state NOT IN ('ABORTED','ROLLED_BACK','BLOCKED') OR length(trim(coalesce(reason,'')))>0)
);
-- knowrift:statement
CREATE UNIQUE INDEX uq_change_owner ON model_change(scope_key)
  WHERE state IN ('PREPARED','OBSERVING','BLOCKED');
-- knowrift:statement
CREATE TRIGGER change_start BEFORE INSERT ON model_change WHEN NEW.state<>'PREPARED'
BEGIN SELECT RAISE(ABORT,'INVALID_CHANGE_START'); END;
-- knowrift:statement
CREATE TRIGGER change_step BEFORE UPDATE ON model_change
WHEN (OLD.change_id,OLD.scope_key,OLD.old_ref,OLD.new_ref,OLD.expected_generation)<>
     (NEW.change_id,NEW.scope_key,NEW.old_ref,NEW.new_ref,NEW.expected_generation)
  OR NOT ((OLD.state='PREPARED' AND NEW.state IN ('OBSERVING','ABORTED'))
    OR (OLD.state='OBSERVING' AND NEW.state IN ('ACCEPTED','ROLLED_BACK','BLOCKED'))
    OR (OLD.state='BLOCKED' AND NEW.state='ROLLED_BACK'))
BEGIN SELECT RAISE(ABORT,'INVALID_CHANGE_STEP'); END;
-- knowrift:statement
CREATE TRIGGER change_keep BEFORE DELETE ON model_change
WHEN OLD.state IN ('PREPARED','OBSERVING','BLOCKED')
BEGIN SELECT RAISE(ABORT,'UNFINISHED_CHANGE'); END;
-- knowrift:statement
CREATE TABLE index_manifest (
  project_id TEXT NOT NULL, revision_id TEXT NOT NULL, engine TEXT NOT NULL CHECK(engine IN ('BM25','BGE-M3')),
  build_id TEXT NOT NULL, config_hash TEXT NOT NULL, model_version TEXT, dim INTEGER,
  fragment_count INTEGER NOT NULL, file_hash TEXT NOT NULL, file_ref TEXT NOT NULL,
  release_id TEXT REFERENCES model_release,
  PRIMARY KEY(project_id,revision_id,engine,build_id), UNIQUE(project_id,build_id),
  FOREIGN KEY(project_id,revision_id) REFERENCES material_revision,
  CHECK((engine='BM25' AND release_id IS NULL AND model_version IS NULL AND dim IS NULL)
    OR (engine='BGE-M3' AND release_id IS NOT NULL AND model_version IS NOT NULL AND typeof(dim)='integer' AND dim>0))
);
-- knowrift:statement
CREATE TRIGGER embedding_compatible BEFORE INSERT ON index_manifest
WHEN NEW.engine='BGE-M3' AND NOT EXISTS(
  SELECT 1 FROM model_release m WHERE m.release_id=NEW.release_id AND m.model_id='BGE-M3'
    AND m.model_version=NEW.model_version AND m.dim=NEW.dim AND m.config_hash=NEW.config_hash)
BEGIN SELECT RAISE(ABORT,'INCOMPATIBLE_EMBEDDING'); END;
-- knowrift:statement
CREATE TRIGGER index_complete BEFORE INSERT ON index_manifest
WHEN NOT EXISTS(SELECT 1 FROM material_revision WHERE project_id=NEW.project_id
    AND revision_id=NEW.revision_id AND fragment_count=NEW.fragment_count AND state='READY')
BEGIN SELECT RAISE(ABORT,'INDEX_SCOPE_MISMATCH'); END;
-- knowrift:statement
CREATE TABLE index_slot (
  project_id TEXT NOT NULL, revision_id TEXT NOT NULL, engine TEXT NOT NULL, build_id TEXT NOT NULL,
  generation INTEGER NOT NULL DEFAULT 1 CHECK(typeof(generation)='integer' AND generation>0),
  PRIMARY KEY(project_id,revision_id,engine),
  FOREIGN KEY(project_id,revision_id,engine,build_id) REFERENCES index_manifest
);
-- knowrift:statement
CREATE TRIGGER slot_start BEFORE INSERT ON index_slot WHEN NEW.generation<>1
BEGIN SELECT RAISE(ABORT,'INVALID_GENERATION'); END;
-- knowrift:statement
CREATE TRIGGER slot_identity BEFORE UPDATE ON index_slot
WHEN NEW.generation<>OLD.generation+1 OR NEW.build_id=OLD.build_id
  OR (NEW.project_id,NEW.revision_id,NEW.engine)<>(OLD.project_id,OLD.revision_id,OLD.engine)
BEGIN SELECT RAISE(ABORT,'INDEX_SLOT_REBIND'); END;
-- knowrift:statement
CREATE TABLE graph_revision (
  project_id TEXT NOT NULL REFERENCES project, gid TEXT NOT NULL, parent_gid TEXT,
  editor TEXT NOT NULL, reason TEXT NOT NULL, created_at INTEGER NOT NULL,
  sealed INTEGER NOT NULL DEFAULT 0 CHECK(sealed IN (0,1)),
  PRIMARY KEY(project_id,gid), CHECK(parent_gid IS NULL OR parent_gid<>gid)
);
-- knowrift:statement
CREATE TABLE graph_scope (
  project_id TEXT NOT NULL, gid TEXT NOT NULL, document_id TEXT NOT NULL, revision_id TEXT NOT NULL,
  PRIMARY KEY(project_id,gid,document_id), UNIQUE(project_id,gid,revision_id),
  FOREIGN KEY(project_id,gid) REFERENCES graph_revision ON DELETE CASCADE,
  FOREIGN KEY(project_id,document_id,revision_id) REFERENCES material_revision(project_id,document_id,revision_id)
);
-- knowrift:statement
CREATE INDEX ix_scope_revision ON graph_scope(project_id,revision_id);
-- knowrift:statement
CREATE TABLE knowledge_node (
  project_id TEXT NOT NULL, gid TEXT NOT NULL, node_id TEXT NOT NULL, label TEXT NOT NULL,
  importance INTEGER NOT NULL, origin TEXT NOT NULL CHECK(origin IN ('USER','EXTRACTED')),
  PRIMARY KEY(project_id,gid,node_id), FOREIGN KEY(project_id,gid) REFERENCES graph_revision ON DELETE CASCADE
);
-- knowrift:statement
CREATE TABLE knowledge_edge (
  project_id TEXT NOT NULL, gid TEXT NOT NULL, edge_id TEXT NOT NULL, src TEXT NOT NULL, dst TEXT NOT NULL,
  kind TEXT NOT NULL CHECK(kind IN ('PREREQUISITE','RELATED')),
  status TEXT NOT NULL CHECK(status IN ('VALID','PENDING','REVOKED')),
  origin TEXT NOT NULL CHECK(origin IN ('USER','EXTRACTED')),
  PRIMARY KEY(project_id,gid,edge_id), UNIQUE(project_id,gid,src,dst,kind),
  FOREIGN KEY(project_id,gid,src) REFERENCES knowledge_node ON DELETE CASCADE,
  FOREIGN KEY(project_id,gid,dst) REFERENCES knowledge_node ON DELETE CASCADE,
  CHECK(src<>dst AND (kind<>'RELATED' OR src<dst))
);
-- knowrift:statement
CREATE INDEX ix_predecessors ON knowledge_edge(project_id,gid,dst)
  WHERE kind='PREREQUISITE' AND status='VALID';
-- knowrift:statement
CREATE TABLE node_evidence (
  project_id TEXT NOT NULL, gid TEXT NOT NULL, node_id TEXT NOT NULL,
  revision_id TEXT NOT NULL, fragment_id TEXT NOT NULL, rationale TEXT NOT NULL CHECK(length(trim(rationale))>0),
  PRIMARY KEY(project_id,gid,node_id,revision_id,fragment_id),
  FOREIGN KEY(project_id,gid,node_id) REFERENCES knowledge_node ON DELETE CASCADE,
  FOREIGN KEY(project_id,gid,revision_id) REFERENCES graph_scope(project_id,gid,revision_id) ON DELETE CASCADE,
  FOREIGN KEY(project_id,revision_id,fragment_id) REFERENCES material_fragment
);
-- knowrift:statement
CREATE TABLE edge_evidence (
  project_id TEXT NOT NULL, gid TEXT NOT NULL, edge_id TEXT NOT NULL,
  revision_id TEXT NOT NULL, fragment_id TEXT NOT NULL, rationale TEXT NOT NULL CHECK(length(trim(rationale))>0),
  PRIMARY KEY(project_id,gid,edge_id,revision_id,fragment_id),
  FOREIGN KEY(project_id,gid,edge_id) REFERENCES knowledge_edge ON DELETE CASCADE,
  FOREIGN KEY(project_id,gid,revision_id) REFERENCES graph_scope(project_id,gid,revision_id) ON DELETE CASCADE,
  FOREIGN KEY(project_id,revision_id,fragment_id) REFERENCES material_fragment
);
-- knowrift:statement
CREATE TABLE graph_head (
  project_id TEXT PRIMARY KEY NOT NULL, gid TEXT NOT NULL,
  FOREIGN KEY(project_id,gid) REFERENCES graph_revision
);
-- knowrift:statement
CREATE TRIGGER graph_start BEFORE INSERT ON graph_revision
WHEN NEW.sealed<>0 OR NEW.parent_gid IS NOT (SELECT gid FROM graph_head WHERE project_id=NEW.project_id)
BEGIN SELECT RAISE(ABORT,'INVALID_GRAPH_BASE'); END;
-- knowrift:statement
CREATE TRIGGER graph_seal BEFORE UPDATE ON graph_revision
WHEN OLD.sealed<>0 OR NEW.sealed<>1 OR NEW.parent_gid IS NOT OLD.parent_gid
  OR (NEW.project_id,NEW.gid,NEW.editor,NEW.reason,NEW.created_at)<>
     (OLD.project_id,OLD.gid,OLD.editor,OLD.reason,OLD.created_at)
  OR EXISTS (SELECT 1 FROM graph_scope s JOIN material_revision m USING(project_id,revision_id)
             WHERE s.project_id=OLD.project_id AND s.gid=OLD.gid AND m.state<>'READY')
  OR EXISTS (SELECT 1 FROM knowledge_edge e WHERE e.project_id=OLD.project_id AND e.gid=OLD.gid
    AND e.status='VALID' AND NOT EXISTS (SELECT 1 FROM edge_evidence b
      WHERE b.project_id=e.project_id AND b.gid=e.gid AND b.edge_id=e.edge_id))
BEGIN SELECT RAISE(ABORT,'INVALID_GRAPH_SEAL'); END;
-- knowrift:statement
CREATE TRIGGER graph_first BEFORE INSERT ON graph_head
WHEN NOT EXISTS(SELECT 1 FROM graph_revision WHERE project_id=NEW.project_id AND gid=NEW.gid
    AND parent_gid IS NULL AND sealed=1)
BEGIN SELECT RAISE(ABORT,'INVALID_GRAPH_HEAD'); END;
-- knowrift:statement
CREATE TRIGGER graph_publish BEFORE UPDATE ON graph_head
WHEN NEW.project_id<>OLD.project_id OR NOT EXISTS(SELECT 1 FROM graph_revision WHERE project_id=NEW.project_id
    AND gid=NEW.gid AND parent_gid=OLD.gid AND sealed=1)
BEGIN SELECT RAISE(ABORT,'STALE_OR_OPEN_GRAPH'); END;
-- knowrift:statement
CREATE TRIGGER graph_keep_head BEFORE DELETE ON graph_head
BEGIN SELECT RAISE(ABORT,'HEAD_REQUIRED'); END;
-- knowrift:statement
CREATE TRIGGER graph_scope_immutable BEFORE UPDATE ON graph_scope
BEGIN SELECT RAISE(ABORT,'IMMUTABLE_SNAPSHOT'); END;
-- knowrift:statement
CREATE TRIGGER knowledge_node_immutable BEFORE UPDATE ON knowledge_node
BEGIN SELECT RAISE(ABORT,'IMMUTABLE_SNAPSHOT'); END;
-- knowrift:statement
CREATE TRIGGER knowledge_edge_immutable BEFORE UPDATE ON knowledge_edge
BEGIN SELECT RAISE(ABORT,'IMMUTABLE_SNAPSHOT'); END;
-- knowrift:statement
CREATE TRIGGER node_evidence_immutable BEFORE UPDATE ON node_evidence
BEGIN SELECT RAISE(ABORT,'IMMUTABLE_SNAPSHOT'); END;
-- knowrift:statement
CREATE TRIGGER edge_evidence_immutable BEFORE UPDATE ON edge_evidence
BEGIN SELECT RAISE(ABORT,'IMMUTABLE_SNAPSHOT'); END;
-- knowrift:statement
CREATE TRIGGER material_fragment_immutable BEFORE UPDATE ON material_fragment
BEGIN SELECT RAISE(ABORT,'IMMUTABLE_SNAPSHOT'); END;
-- knowrift:statement
CREATE TRIGGER index_manifest_immutable BEFORE UPDATE ON index_manifest
BEGIN SELECT RAISE(ABORT,'IMMUTABLE_SNAPSHOT'); END;
-- knowrift:statement
CREATE TRIGGER graph_scope_insert BEFORE INSERT ON graph_scope
WHEN EXISTS(SELECT 1 FROM graph_revision WHERE project_id=NEW.project_id AND gid=NEW.gid AND sealed=1)
BEGIN SELECT RAISE(ABORT,'GRAPH_SEALED'); END;
-- knowrift:statement
CREATE TRIGGER graph_scope_delete BEFORE DELETE ON graph_scope
WHEN EXISTS(SELECT 1 FROM graph_revision WHERE project_id=OLD.project_id AND gid=OLD.gid AND sealed=1)
BEGIN SELECT RAISE(ABORT,'GRAPH_SEALED'); END;
-- knowrift:statement
CREATE TRIGGER knowledge_node_insert BEFORE INSERT ON knowledge_node
WHEN EXISTS(SELECT 1 FROM graph_revision WHERE project_id=NEW.project_id AND gid=NEW.gid AND sealed=1)
BEGIN SELECT RAISE(ABORT,'GRAPH_SEALED'); END;
-- knowrift:statement
CREATE TRIGGER knowledge_node_delete BEFORE DELETE ON knowledge_node
WHEN EXISTS(SELECT 1 FROM graph_revision WHERE project_id=OLD.project_id AND gid=OLD.gid AND sealed=1)
BEGIN SELECT RAISE(ABORT,'GRAPH_SEALED'); END;
-- knowrift:statement
CREATE TRIGGER knowledge_edge_insert BEFORE INSERT ON knowledge_edge
WHEN EXISTS(SELECT 1 FROM graph_revision WHERE project_id=NEW.project_id AND gid=NEW.gid AND sealed=1)
BEGIN SELECT RAISE(ABORT,'GRAPH_SEALED'); END;
-- knowrift:statement
CREATE TRIGGER knowledge_edge_delete BEFORE DELETE ON knowledge_edge
WHEN EXISTS(SELECT 1 FROM graph_revision WHERE project_id=OLD.project_id AND gid=OLD.gid AND sealed=1)
BEGIN SELECT RAISE(ABORT,'GRAPH_SEALED'); END;
-- knowrift:statement
CREATE TRIGGER node_evidence_insert BEFORE INSERT ON node_evidence
WHEN EXISTS(SELECT 1 FROM graph_revision WHERE project_id=NEW.project_id AND gid=NEW.gid AND sealed=1)
BEGIN SELECT RAISE(ABORT,'GRAPH_SEALED'); END;
-- knowrift:statement
CREATE TRIGGER node_evidence_delete BEFORE DELETE ON node_evidence
WHEN EXISTS(SELECT 1 FROM graph_revision WHERE project_id=OLD.project_id AND gid=OLD.gid AND sealed=1)
BEGIN SELECT RAISE(ABORT,'GRAPH_SEALED'); END;
-- knowrift:statement
CREATE TRIGGER edge_evidence_insert BEFORE INSERT ON edge_evidence
WHEN EXISTS(SELECT 1 FROM graph_revision WHERE project_id=NEW.project_id AND gid=NEW.gid AND sealed=1)
BEGIN SELECT RAISE(ABORT,'GRAPH_SEALED'); END;
-- knowrift:statement
CREATE TRIGGER edge_evidence_delete BEFORE DELETE ON edge_evidence
WHEN EXISTS(SELECT 1 FROM graph_revision WHERE project_id=OLD.project_id AND gid=OLD.gid AND sealed=1)
BEGIN SELECT RAISE(ABORT,'GRAPH_SEALED'); END;
-- knowrift:statement
CREATE UNIQUE INDEX uq_recording_live ON recording(sid,qid)
  WHERE state IN ('CAPTURING','READY','REVIEW','CONFIRMED');
-- knowrift:statement
CREATE TABLE transcription_task (
  sid TEXT NOT NULL, transcription_id TEXT NOT NULL, rid TEXT NOT NULL,
  input_version INTEGER NOT NULL CHECK(input_version>=0),
  engine TEXT NOT NULL, request_digest TEXT NOT NULL,
  grant_id TEXT, state TEXT NOT NULL DEFAULT 'QUEUED',
  PRIMARY KEY(sid,transcription_id), FOREIGN KEY(sid,rid) REFERENCES recording ON DELETE CASCADE,
  CHECK(state IN ('QUEUED','RUNNING','SUCCEEDED','FAILED','CANCELLED','UNKNOWN')),
  CHECK(engine IN ('LOCAL','EXTERNAL')),
  CHECK((engine='LOCAL' AND grant_id IS NULL) OR
        (engine='EXTERNAL' AND grant_id IS NOT NULL AND length(trim(grant_id))>0))
);
-- knowrift:statement
CREATE UNIQUE INDEX uq_live_transcription ON transcription_task(sid,rid)
  WHERE state IN ('QUEUED','RUNNING');
-- knowrift:statement
CREATE UNIQUE INDEX uq_transcription_grant ON transcription_task(grant_id) WHERE grant_id IS NOT NULL;
-- knowrift:statement
CREATE TABLE voice_temp (
  sid TEXT NOT NULL, rid TEXT NOT NULL,
  kind TEXT NOT NULL CHECK(kind IN ('AUDIO','TRANSCRIPT','EDIT')),
  file_key TEXT NOT NULL UNIQUE CHECK(length(trim(file_key))>0),
  digest TEXT NOT NULL, input_version INTEGER NOT NULL CHECK(input_version>=0),
  last_active_at INTEGER NOT NULL, expires_at INTEGER NOT NULL CHECK(expires_at>last_active_at),
  PRIMARY KEY(sid,rid,kind), FOREIGN KEY(sid,rid) REFERENCES recording ON DELETE CASCADE
);
-- knowrift:statement
CREATE INDEX ix_voice_expiry ON voice_temp(expires_at);
-- knowrift:statement
CREATE TABLE voice_cleanup (
  file_key TEXT PRIMARY KEY NOT NULL, retries INTEGER NOT NULL DEFAULT 0 CHECK(retries>=0),
  next_retry_at INTEGER NOT NULL DEFAULT 0, last_error TEXT
);
-- knowrift:statement
CREATE TRIGGER voice_temp_open BEFORE INSERT ON voice_temp
WHEN NOT EXISTS (SELECT 1 FROM recording r JOIN draft d USING(sid,did)
  WHERE r.sid=NEW.sid AND r.rid=NEW.rid AND d.state='ACTIVE' AND r.input_version=NEW.input_version
    AND ((NEW.kind='AUDIO' AND r.state='READY') OR (NEW.kind<>'AUDIO' AND r.state='REVIEW')))
  OR EXISTS (SELECT 1 FROM voice_cleanup WHERE file_key=NEW.file_key)
BEGIN SELECT RAISE(ABORT,'INVALID_TEMP_OWNER'); END;
-- knowrift:statement
CREATE TRIGGER voice_temp_touch BEFORE UPDATE ON voice_temp
WHEN (NEW.sid,NEW.rid,NEW.kind,NEW.file_key,NEW.digest,NEW.input_version)<>
     (OLD.sid,OLD.rid,OLD.kind,OLD.file_key,OLD.digest,OLD.input_version)
  OR NEW.last_active_at<OLD.last_active_at OR NEW.expires_at<OLD.expires_at
  OR NOT EXISTS (SELECT 1 FROM recording r JOIN draft d USING(sid,did)
    WHERE r.sid=NEW.sid AND r.rid=NEW.rid AND r.state IN ('READY','REVIEW') AND d.state='ACTIVE')
BEGIN SELECT RAISE(ABORT,'INVALID_TEMP_TOUCH'); END;
-- knowrift:statement
CREATE TRIGGER voice_temp_remove AFTER DELETE ON voice_temp
BEGIN INSERT INTO voice_cleanup(file_key) VALUES(OLD.file_key); END;
-- knowrift:statement
CREATE TRIGGER recording_cancel_first BEFORE DELETE ON recording
WHEN OLD.state IN ('CAPTURING','READY','REVIEW')
BEGIN SELECT RAISE(ABORT,'CANCEL_INPUT_FIRST'); END;
-- knowrift:statement
CREATE TRIGGER recording_begin BEFORE INSERT ON recording
WHEN NEW.state<>'CAPTURING' OR NEW.ended_at IS NOT NULL OR NEW.input_version<0
  OR EXISTS(SELECT 1 FROM answer WHERE sid=NEW.sid AND qid=NEW.qid)
BEGIN SELECT RAISE(ABORT,'INVALID_RECORDING_START'); END;
-- knowrift:statement
CREATE TRIGGER recording_transition BEFORE UPDATE ON recording
WHEN OLD.started_at<>NEW.started_at OR (OLD.ended_at IS NOT NULL AND OLD.ended_at IS NOT NEW.ended_at)
  OR (NEW.state<>'INVALID' AND (NEW.ended_at IS NULL OR NEW.ended_at<NEW.started_at))
  OR NOT (
    (OLD.state='CAPTURING' AND NEW.state IN ('READY','INVALID') AND NEW.input_version=OLD.input_version)
    OR (OLD.state IN ('READY','REVIEW') AND NEW.state='INVALID' AND NEW.input_version=OLD.input_version)
    OR (OLD.state='READY' AND NEW.state='REVIEW' AND NEW.input_version=OLD.input_version AND EXISTS(
      SELECT 1 FROM transcription_task t WHERE t.sid=OLD.sid AND t.rid=OLD.rid
      AND t.input_version=OLD.input_version AND t.state='SUCCEEDED'))
    OR (OLD.state='REVIEW' AND NEW.state='REVIEW' AND NEW.input_version=OLD.input_version+1)
    OR (OLD.state='REVIEW' AND NEW.state='CONFIRMED' AND NEW.input_version=OLD.input_version))
  OR EXISTS(SELECT 1 FROM transcription_task t WHERE t.sid=OLD.sid AND t.rid=OLD.rid
    AND t.state IN ('QUEUED','RUNNING'))
BEGIN SELECT RAISE(ABORT,'INVALID_RECORDING_TRANSITION'); END;
-- knowrift:statement
CREATE TRIGGER recording_retire AFTER UPDATE OF state ON recording
WHEN NEW.state IN ('INVALID','CONFIRMED')
BEGIN DELETE FROM voice_temp WHERE sid=NEW.sid AND rid=NEW.rid; END;
-- knowrift:statement
CREATE TRIGGER recording_close BEFORE UPDATE OF state ON draft
WHEN NEW.state<>'ACTIVE' AND EXISTS(SELECT 1 FROM recording r WHERE r.sid=OLD.sid AND r.did=OLD.did
  AND (r.state IN ('CAPTURING','READY','REVIEW') OR
      (r.state='CONFIRMED' AND NOT EXISTS(SELECT 1 FROM answer a WHERE a.sid=r.sid AND a.rid=r.rid))))
BEGIN SELECT RAISE(ABORT,'OPEN_VOICE_INPUT'); END;
-- knowrift:statement
CREATE TRIGGER recording_answer BEFORE INSERT ON answer
WHEN (NEW.input_mode='VOICE' AND NOT EXISTS(
    SELECT 1 FROM recording r WHERE r.sid=NEW.sid AND r.did=NEW.did AND r.qid=NEW.qid
    AND r.rid=NEW.rid AND r.input_version=NEW.input_version AND r.state='CONFIRMED'))
  OR (NEW.input_mode='TEXT' AND EXISTS(
    SELECT 1 FROM recording r WHERE r.sid=NEW.sid AND r.qid=NEW.qid AND r.state<>'INVALID'))
BEGIN SELECT RAISE(ABORT,'VOICE_INPUT_MISMATCH'); END;
-- knowrift:statement
CREATE TRIGGER transcription_begin BEFORE INSERT ON transcription_task
WHEN NEW.state<>'QUEUED' OR NOT EXISTS(
    SELECT 1 FROM recording r JOIN draft d USING(sid,did) JOIN voice_temp v USING(sid,rid)
    WHERE r.sid=NEW.sid AND r.rid=NEW.rid AND r.input_version=NEW.input_version AND r.state='READY'
      AND d.state='ACTIVE' AND v.kind='AUDIO')
BEGIN SELECT RAISE(ABORT,'TRANSCRIPTION_NOT_READY'); END;
-- knowrift:statement
CREATE TRIGGER transcription_transition BEFORE UPDATE ON transcription_task
WHEN (NEW.sid,NEW.rid,NEW.transcription_id,NEW.input_version,NEW.engine,NEW.request_digest)<>
     (OLD.sid,OLD.rid,OLD.transcription_id,OLD.input_version,OLD.engine,OLD.request_digest)
  OR NEW.grant_id IS NOT OLD.grant_id
  OR NOT ((OLD.state='QUEUED' AND NEW.state IN ('RUNNING','CANCELLED','FAILED'))
    OR (OLD.state='RUNNING' AND NEW.state IN ('SUCCEEDED','FAILED','CANCELLED'))
    OR (OLD.state='RUNNING' AND NEW.engine='EXTERNAL' AND NEW.state='UNKNOWN'))
  OR NOT EXISTS (SELECT 1 FROM recording r JOIN draft d USING(sid,did)
    WHERE r.sid=OLD.sid AND r.rid=OLD.rid AND r.input_version=OLD.input_version
      AND r.state='READY' AND d.state='ACTIVE')
  OR (NEW.state IN ('RUNNING','SUCCEEDED') AND NOT EXISTS(
    SELECT 1 FROM voice_temp WHERE sid=OLD.sid AND rid=OLD.rid AND kind='AUDIO'))
BEGIN SELECT RAISE(ABORT,'STALE_TRANSCRIPTION'); END;
-- knowrift:statement
CREATE TRIGGER transcription_result AFTER UPDATE OF state ON transcription_task
WHEN NEW.state='SUCCEEDED'
BEGIN UPDATE recording SET state='REVIEW' WHERE sid=NEW.sid AND rid=NEW.rid; END;
-- knowrift:statement
CREATE TRIGGER transcription_retained BEFORE DELETE ON transcription_task
WHEN EXISTS(SELECT 1 FROM recording WHERE sid=OLD.sid AND rid=OLD.rid)
BEGIN SELECT RAISE(ABORT,'DELETE_WITH_RECORDING'); END;
-- knowrift:statement
/* BEGIN_DRAFT_CAS
UPDATE draft
   SET cv=cv+1, cp=cp+1, position_json=:position, elapsed_ms=:elapsed
 WHERE sid=:sid AND did=:did AND state='ACTIVE' AND cv=:expected
   AND cp=:read_cp AND base_save_id IS :base AND elapsed_ms<=:elapsed;
END_DRAFT_CAS */
CREATE TRIGGER draft_checkpoint_guard BEFORE UPDATE ON draft
WHEN NEW.state='ACTIVE' AND (
 NEW.cv NOT IN (OLD.cv,OLD.cv+1) OR NEW.cp<>OLD.cp+1 OR NEW.elapsed_ms<OLD.elapsed_ms)
BEGIN SELECT RAISE(ABORT,'CHECKPOINT_ORDER'); END;
-- knowrift:statement
CREATE TABLE presentation_receipt (
 sid TEXT NOT NULL, did TEXT NOT NULL, op_key TEXT NOT NULL, digest TEXT NOT NULL,
 presentation_id TEXT NOT NULL, visible_qid TEXT NOT NULL,
 event TEXT NOT NULL CHECK(event IN ('CONTINUE','TEXT_VISIBLE','PLAYBACK_ENDED')),
 result_cp INTEGER NOT NULL CHECK(result_cp>0),
 PRIMARY KEY(sid,did,op_key), UNIQUE(sid,did,presentation_id),
 FOREIGN KEY(sid,did) REFERENCES draft(sid,did)
);
-- knowrift:statement
CREATE TRIGGER presentation_active BEFORE INSERT ON presentation_receipt
WHEN NOT EXISTS(SELECT 1 FROM draft WHERE sid=NEW.sid AND did=NEW.did
 AND state='ACTIVE' AND cp=NEW.result_cp)
BEGIN SELECT RAISE(ABORT,'PRESENTATION_STALE'); END;
-- knowrift:statement
CREATE TABLE continue_receipt (
 sid TEXT NOT NULL, op_key TEXT NOT NULL, digest TEXT NOT NULL,
 base_save_id TEXT NOT NULL, did TEXT NOT NULL, created_at INTEGER NOT NULL,
 PRIMARY KEY(sid,op_key), UNIQUE(sid,did),
 FOREIGN KEY(sid,did) REFERENCES draft(sid,did),
 FOREIGN KEY(sid,base_save_id) REFERENCES savepoint_record(sid,save_id)
);
-- knowrift:statement
CREATE TRIGGER continuation_active BEFORE INSERT ON continue_receipt
WHEN NOT EXISTS(
 SELECT 1 FROM draft d JOIN session s USING(sid)
 JOIN savepoint_record p ON p.sid=d.sid AND p.save_id=d.base_save_id
 JOIN draft b ON b.sid=p.sid AND b.did=p.did
 WHERE d.sid=NEW.sid AND d.did=NEW.did AND d.state='ACTIVE'
 AND d.base_save_id=NEW.base_save_id AND s.head_save_id=p.save_id
 AND b.state='SAVED' AND p.finished=0)
BEGIN SELECT RAISE(ABORT,'CONTINUATION_STALE'); END;
-- knowrift:statement
CREATE TRIGGER summary_audience BEFORE INSERT ON summary_task
WHEN NOT EXISTS(
 SELECT 1 FROM savepoint_record p JOIN session s USING(sid)
 WHERE p.sid=NEW.sid AND p.save_id=NEW.save_id AND NEW.audience=
 CASE WHEN s.mode='INTERVIEW' AND p.finished=0 THEN 'PROGRESS' ELSE 'FULL' END)
BEGIN SELECT RAISE(ABORT,'INVALID_SUMMARY_AUDIENCE'); END;
-- knowrift:statement
CREATE TRIGGER summary_identity BEFORE UPDATE ON summary_task
WHEN NEW.sid<>OLD.sid OR NEW.save_id<>OLD.save_id OR NEW.audience<>OLD.audience
BEGIN SELECT RAISE(ABORT,'IMMUTABLE_SUMMARY_AUDIENCE'); END;
-- knowrift:statement
CREATE TABLE service_config_version (
 service_id TEXT NOT NULL, version INTEGER NOT NULL CHECK(version>0),
 provider TEXT NOT NULL, endpoint TEXT NOT NULL, model_name TEXT,
 credential_ref TEXT, credential_version INTEGER NOT NULL CHECK(credential_version>=0),
 active INTEGER NOT NULL CHECK(active IN (0,1)), PRIMARY KEY(service_id,version)
);
-- knowrift:statement
CREATE UNIQUE INDEX uq_service_active ON service_config_version(service_id) WHERE active=1;
-- knowrift:statement
CREATE TRIGGER config_append BEFORE INSERT ON service_config_version
WHEN NEW.active<>1 OR EXISTS(SELECT 1 FROM service_config_version WHERE service_id=NEW.service_id AND version>=NEW.version)
BEGIN SELECT RAISE(ABORT,'STALE_CONFIG'); END;
-- knowrift:statement
CREATE TRIGGER config_retire BEFORE UPDATE ON service_config_version
WHEN OLD.active<>1 OR NEW.active<>0 OR
 (NEW.service_id,NEW.version,NEW.provider,NEW.endpoint,NEW.model_name,NEW.credential_ref,NEW.credential_version)
 IS NOT (OLD.service_id,OLD.version,OLD.provider,OLD.endpoint,OLD.model_name,OLD.credential_ref,OLD.credential_version)
BEGIN SELECT RAISE(ABORT,'IMMUTABLE_CONFIG'); END;
-- knowrift:statement
CREATE TABLE external_grant (
 grant_id TEXT NOT NULL, version INTEGER NOT NULL CHECK(version>0),
 project_id TEXT REFERENCES project(project_id), purpose TEXT NOT NULL,
 provider TEXT NOT NULL, endpoint TEXT NOT NULL, scope_digest TEXT NOT NULL,
 kind TEXT NOT NULL CHECK(kind IN ('ONCE','SESSION','BATCH','PERSISTENT')),
 valid_until INTEGER, revoked INTEGER NOT NULL DEFAULT 0 CHECK(revoked IN (0,1)),
 PRIMARY KEY(grant_id,version)
);
-- knowrift:statement
CREATE UNIQUE INDEX uq_live_grant ON external_grant(grant_id) WHERE revoked=0;
-- knowrift:statement
CREATE TRIGGER grant_version BEFORE INSERT ON external_grant
WHEN NEW.revoked<>0 OR EXISTS(SELECT 1 FROM external_grant WHERE grant_id=NEW.grant_id AND version>=NEW.version)
BEGIN SELECT RAISE(ABORT,'STALE_GRANT'); END;
-- knowrift:statement
CREATE TRIGGER grant_revoke BEFORE UPDATE ON external_grant
WHEN OLD.revoked<>0 OR NEW.revoked<>1 OR
 (NEW.grant_id,NEW.version,NEW.project_id,NEW.purpose,NEW.provider,NEW.endpoint,NEW.scope_digest,NEW.kind,NEW.valid_until)
 IS NOT (OLD.grant_id,OLD.version,OLD.project_id,OLD.purpose,OLD.provider,OLD.endpoint,OLD.scope_digest,OLD.kind,OLD.valid_until)
BEGIN SELECT RAISE(ABORT,'IMMUTABLE_GRANT'); END;
-- knowrift:statement
CREATE TABLE external_dispatch (
 dispatch_id TEXT NOT NULL PRIMARY KEY, intent_key TEXT NOT NULL UNIQUE,
 grant_id TEXT NOT NULL, grant_version INTEGER NOT NULL,
 service_id TEXT NOT NULL, config_version INTEGER NOT NULL,
 project_id TEXT REFERENCES project(project_id), purpose TEXT NOT NULL,
 scope_digest TEXT NOT NULL, input_digest TEXT NOT NULL, reserved_at INTEGER NOT NULL,
 state TEXT NOT NULL CHECK(state IN ('DISPATCHING','ACCEPTED','REJECTED','UNKNOWN','NOT_SENT')),
 FOREIGN KEY(grant_id,grant_version) REFERENCES external_grant(grant_id,version),
 FOREIGN KEY(service_id,config_version) REFERENCES service_config_version(service_id,version)
);
-- knowrift:statement
CREATE INDEX ix_grant_dispatch ON external_dispatch(grant_id,grant_version);
-- knowrift:statement
CREATE TRIGGER dispatch_guard BEFORE INSERT ON external_dispatch
WHEN NEW.state<>'DISPATCHING' OR NOT EXISTS(
 SELECT 1 FROM external_grant g JOIN service_config_version c
 ON g.provider=c.provider AND g.endpoint=c.endpoint
 WHERE g.grant_id=NEW.grant_id AND g.version=NEW.grant_version AND g.revoked=0
 AND (g.valid_until IS NULL OR g.valid_until>NEW.reserved_at)
 AND g.project_id IS NEW.project_id AND g.purpose=NEW.purpose AND g.scope_digest=NEW.scope_digest
 AND c.service_id=NEW.service_id AND c.version=NEW.config_version AND c.active=1
 AND (g.kind<>'ONCE' OR NOT EXISTS(SELECT 1 FROM external_dispatch d
 WHERE d.grant_id=g.grant_id AND d.grant_version=g.version)))
BEGIN SELECT RAISE(ABORT,'DISPATCH_NOT_ALLOWED'); END;
-- knowrift:statement
CREATE TRIGGER dispatch_result BEFORE UPDATE ON external_dispatch
WHEN OLD.state<>'DISPATCHING' OR NEW.state='DISPATCHING' OR
 (NEW.dispatch_id,NEW.intent_key,NEW.grant_id,NEW.grant_version,NEW.service_id,NEW.config_version,
 NEW.project_id,NEW.purpose,NEW.scope_digest,NEW.input_digest,NEW.reserved_at)
 IS NOT (OLD.dispatch_id,OLD.intent_key,OLD.grant_id,OLD.grant_version,OLD.service_id,OLD.config_version,
 OLD.project_id,OLD.purpose,OLD.scope_digest,OLD.input_digest,OLD.reserved_at)
 OR (NEW.state='ACCEPTED' AND NOT EXISTS(SELECT 1 FROM external_grant
 WHERE grant_id=OLD.grant_id AND version=OLD.grant_version AND revoked=0))
BEGIN SELECT RAISE(ABORT,'DISPATCH_NOT_CURRENT'); END;
-- knowrift:statement
CREATE TABLE restore_publication (
 restore_id TEXT PRIMARY KEY NOT NULL, package_digest TEXT NOT NULL, decision_digest TEXT NOT NULL,
 project_id TEXT NOT NULL REFERENCES project(project_id), published_version INTEGER NOT NULL CHECK(published_version>0),
 committed_at INTEGER NOT NULL, UNIQUE(project_id,published_version)
);
-- knowrift:statement
CREATE TRIGGER presentation_receipt_no_update BEFORE UPDATE ON presentation_receipt
BEGIN SELECT RAISE(ABORT,'RETAIN_IDENTITY'); END;
-- knowrift:statement
CREATE TRIGGER presentation_receipt_no_delete BEFORE DELETE ON presentation_receipt
BEGIN SELECT RAISE(ABORT,'RETAIN_IDENTITY'); END;
-- knowrift:statement
CREATE TRIGGER continue_receipt_no_update BEFORE UPDATE ON continue_receipt
BEGIN SELECT RAISE(ABORT,'RETAIN_IDENTITY'); END;
-- knowrift:statement
CREATE TRIGGER continue_receipt_no_delete BEFORE DELETE ON continue_receipt
BEGIN SELECT RAISE(ABORT,'RETAIN_IDENTITY'); END;
-- knowrift:statement
CREATE TRIGGER restore_publication_no_update BEFORE UPDATE ON restore_publication
BEGIN SELECT RAISE(ABORT,'RETAIN_IDENTITY'); END;
-- knowrift:statement
CREATE TRIGGER restore_publication_no_delete BEFORE DELETE ON restore_publication
BEGIN SELECT RAISE(ABORT,'RETAIN_IDENTITY'); END;
-- knowrift:statement
CREATE TRIGGER external_dispatch_no_delete BEFORE DELETE ON external_dispatch
BEGIN SELECT RAISE(ABORT,'RETAIN_IDENTITY'); END;
-- knowrift:statement
CREATE TRIGGER external_grant_no_delete BEFORE DELETE ON external_grant
BEGIN SELECT RAISE(ABORT,'RETAIN_IDENTITY'); END;
-- knowrift:statement
CREATE TRIGGER service_config_version_no_delete BEFORE DELETE ON service_config_version
BEGIN SELECT RAISE(ABORT,'RETAIN_IDENTITY'); END;
