-- 知隙详细设计 V0.6 附件。仅用于空白、隔离的 SQLite 设计验证库。
-- 标识为 TEXT，时间及耗时单位为毫秒。sid 在库内全局唯一。
PRAGMA foreign_keys = ON;
BEGIN;
CREATE TABLE project (
  project_id TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL
);
CREATE TABLE session (
  sid TEXT PRIMARY KEY NOT NULL, project_id TEXT NOT NULL REFERENCES project,
  mode TEXT NOT NULL CHECK(mode IN ('DAILY','INTERVIEW')),
  topic TEXT NOT NULL, head_save_id TEXT,
  UNIQUE(project_id,sid),
  FOREIGN KEY(sid,head_save_id) REFERENCES savepoint_record(sid,save_id)
);
CREATE INDEX ix_session_project ON session(project_id,topic);
CREATE TABLE draft (
  sid TEXT NOT NULL REFERENCES session, did TEXT NOT NULL, base_save_id TEXT,
  state TEXT NOT NULL CHECK(state IN ('ACTIVE','SAVED','DISCARDED')),
  cv INTEGER NOT NULL CHECK(cv>=0), cp INTEGER NOT NULL CHECK(cp>=0),
  elapsed_ms INTEGER NOT NULL CHECK(elapsed_ms>=0), position_json TEXT NOT NULL,
  PRIMARY KEY(sid,did),
  FOREIGN KEY(sid,base_save_id) REFERENCES savepoint_record(sid,save_id)
);
CREATE UNIQUE INDEX uq_active_draft ON draft(sid) WHERE state='ACTIVE';
CREATE TABLE savepoint_record (
  sid TEXT NOT NULL, save_id TEXT NOT NULL, did TEXT NOT NULL,
  committed_at INTEGER NOT NULL, PRIMARY KEY(sid,save_id), UNIQUE(sid,did),
  FOREIGN KEY(sid,did) REFERENCES draft(sid,did)
);
CREATE TABLE op_receipt (
  sid TEXT NOT NULL, op_key TEXT NOT NULL, did TEXT NOT NULL,
  kind TEXT NOT NULL CHECK(kind IN ('SAVE','DISCARD','RESTORE')),
  digest TEXT NOT NULL, cv INTEGER NOT NULL, source_cp INTEGER, result_cp INTEGER,
  result_save_id TEXT, committed_at INTEGER NOT NULL, PRIMARY KEY(sid,op_key),
  FOREIGN KEY(sid,did) REFERENCES draft(sid,did),
  FOREIGN KEY(sid,result_save_id) REFERENCES savepoint_record(sid,save_id),
  CHECK((kind='RESTORE' AND source_cp IS NOT NULL AND result_cp IS NOT NULL
    AND result_cp=source_cp+1 AND result_save_id IS NULL)
    OR (kind IN ('SAVE','DISCARD') AND source_cp IS NULL AND result_cp IS NULL
    AND (kind='SAVE')=(result_save_id IS NOT NULL)))
);
CREATE UNIQUE INDEX uq_restore_source ON op_receipt(sid,did,source_cp) WHERE kind='RESTORE';
CREATE UNIQUE INDEX uq_close ON op_receipt(sid,did) WHERE kind IN ('SAVE','DISCARD');
CREATE TABLE check_item (
  sid TEXT NOT NULL, item_id TEXT NOT NULL, did TEXT NOT NULL,
  concept_id TEXT NOT NULL, retest_of TEXT,
  PRIMARY KEY(sid,item_id), FOREIGN KEY(sid,did) REFERENCES draft(sid,did),
  FOREIGN KEY(sid,retest_of) REFERENCES check_item(sid,item_id)
);
CREATE TABLE rubric (
  sid TEXT NOT NULL, item_id TEXT NOT NULL, point_id TEXT NOT NULL,
  requirement TEXT NOT NULL, PRIMARY KEY(sid,item_id,point_id),
  FOREIGN KEY(sid,item_id) REFERENCES check_item(sid,item_id)
);
CREATE TABLE question (
  sid TEXT NOT NULL, qid TEXT NOT NULL, item_id TEXT NOT NULL, did TEXT NOT NULL,
  ordinal INTEGER NOT NULL CHECK(ordinal IN (0,1,2)), snapshot_version INTEGER NOT NULL,
  prompt TEXT NOT NULL, origin TEXT NOT NULL CHECK(origin IN ('LOCAL','EXTENDED','INTERVIEW')),
  source_status TEXT NOT NULL CHECK(source_status IN ('VERIFIED','MISSING')),
  PRIMARY KEY(sid,qid), UNIQUE(sid,item_id,ordinal), UNIQUE(sid,item_id,qid),
  FOREIGN KEY(sid,did) REFERENCES draft(sid,did),
  FOREIGN KEY(sid,item_id) REFERENCES check_item(sid,item_id)
);
CREATE TABLE question_source (
  sid TEXT NOT NULL, qid TEXT NOT NULL, source_id TEXT NOT NULL,
  revision_id TEXT, fragment_id TEXT, title TEXT, url TEXT, support TEXT, accessed_at INTEGER,
  PRIMARY KEY(sid,qid,source_id), FOREIGN KEY(sid,qid) REFERENCES question(sid,qid),
  CHECK((revision_id IS NOT NULL AND fragment_id IS NOT NULL AND title IS NULL AND url IS NULL
    AND support IS NULL AND accessed_at IS NULL) OR
    (revision_id IS NULL AND fragment_id IS NULL AND title IS NOT NULL AND url IS NOT NULL
    AND support IS NOT NULL AND accessed_at IS NOT NULL))
);
CREATE TABLE recording (
  sid TEXT NOT NULL, rid TEXT NOT NULL, qid TEXT NOT NULL, did TEXT NOT NULL,
  input_version INTEGER NOT NULL, state TEXT NOT NULL, started_at INTEGER NOT NULL, ended_at INTEGER,
  PRIMARY KEY(sid,rid), UNIQUE(sid,qid,rid),
  FOREIGN KEY(sid,qid) REFERENCES question(sid,qid),
  FOREIGN KEY(sid,did) REFERENCES draft(sid,did)
);
CREATE TABLE retained_media (
  sid TEXT NOT NULL, rid TEXT NOT NULL, kind TEXT NOT NULL CHECK(kind IN ('AUDIO','TRANSCRIPT')),
  file_ref TEXT NOT NULL, expires_at INTEGER NOT NULL, state TEXT NOT NULL,
  PRIMARY KEY(sid,rid,kind), FOREIGN KEY(sid,rid) REFERENCES recording(sid,rid)
);
CREATE INDEX ix_media_expiry ON retained_media(state,expires_at);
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
CREATE TABLE attempt (
  sid TEXT NOT NULL, tid TEXT NOT NULL, aid TEXT NOT NULL, did TEXT NOT NULL, previous_tid TEXT,
  state TEXT NOT NULL CHECK(state IN ('QUEUED','RUNNING','FAILED','TIMED_OUT','CANCELLED','COMPLETED')),
  reason TEXT, retryable INTEGER NOT NULL CHECK(retryable IN (0,1)),
  start_tick INTEGER NOT NULL, deadline_tick INTEGER NOT NULL CHECK(deadline_tick>=start_tick),
  PRIMARY KEY(sid,tid), UNIQUE(sid,aid,tid), UNIQUE(sid,aid,previous_tid),
  FOREIGN KEY(sid,aid) REFERENCES answer(sid,aid),
  FOREIGN KEY(sid,did) REFERENCES draft(sid,did),
  FOREIGN KEY(sid,aid,previous_tid) REFERENCES attempt(sid,aid,tid),
  CHECK(previous_tid IS NULL OR previous_tid<>tid)
);
CREATE UNIQUE INDEX uq_initial ON attempt(sid,aid) WHERE previous_tid IS NULL;
CREATE UNIQUE INDEX uq_running ON attempt(sid,aid) WHERE state IN ('QUEUED','RUNNING');
CREATE TABLE answer_receipt (
  sid TEXT NOT NULL, submit_key TEXT NOT NULL, did TEXT NOT NULL,
  aid TEXT, initial_tid TEXT, digest TEXT, accepted_cv INTEGER NOT NULL,
  PRIMARY KEY(sid,submit_key), UNIQUE(sid,aid),
  FOREIGN KEY(sid,did) REFERENCES draft(sid,did),
  FOREIGN KEY(sid,aid,initial_tid) REFERENCES attempt(sid,aid,tid),
  CHECK((aid IS NULL AND initial_tid IS NULL AND digest IS NULL) OR
        (aid IS NOT NULL AND initial_tid IS NOT NULL AND digest IS NOT NULL))
);
CREATE TABLE retry_receipt (
  sid TEXT NOT NULL, aid TEXT NOT NULL, retry_key TEXT NOT NULL, did TEXT NOT NULL,
  tid TEXT, digest TEXT, accepted_cv INTEGER NOT NULL,
  PRIMARY KEY(sid,aid,retry_key), UNIQUE(sid,tid),
  FOREIGN KEY(sid,did) REFERENCES draft(sid,did),
  FOREIGN KEY(sid,aid,tid) REFERENCES attempt(sid,aid,tid),
  CHECK((tid IS NULL)=(digest IS NULL))
);
CREATE TABLE evaluation (
  sid TEXT NOT NULL, eid TEXT NOT NULL, aid TEXT NOT NULL, did TEXT NOT NULL,
  tid TEXT, reviewed_eid TEXT, review_reason TEXT, conclusion TEXT NOT NULL, gap_reason TEXT,
  PRIMARY KEY(sid,eid), UNIQUE(sid,aid,eid), UNIQUE(sid,tid),
  FOREIGN KEY(sid,did) REFERENCES draft(sid,did),
  FOREIGN KEY(sid,aid) REFERENCES answer(sid,aid),
  FOREIGN KEY(sid,aid,tid) REFERENCES attempt(sid,aid,tid),
  FOREIGN KEY(sid,aid,reviewed_eid) REFERENCES evaluation(sid,aid,eid),
  CHECK((tid IS NOT NULL AND reviewed_eid IS NULL) OR
    (tid IS NULL AND reviewed_eid IS NOT NULL AND reviewed_eid<>eid AND review_reason IS NOT NULL))
);
CREATE TABLE finding (
  sid TEXT NOT NULL, eid TEXT NOT NULL, point_id TEXT NOT NULL, item_id TEXT NOT NULL,
  judgement TEXT NOT NULL, answer_quote TEXT, independent INTEGER NOT NULL CHECK(independent IN (0,1)),
  reason TEXT NOT NULL, PRIMARY KEY(sid,eid,point_id),
  FOREIGN KEY(sid,eid) REFERENCES evaluation(sid,eid),
  FOREIGN KEY(sid,item_id,point_id) REFERENCES rubric(sid,item_id,point_id)
);
CREATE TABLE citation (
  sid TEXT NOT NULL, eid TEXT NOT NULL, point_id TEXT NOT NULL, seq INTEGER NOT NULL,
  source_snapshot TEXT NOT NULL, PRIMARY KEY(sid,eid,point_id,seq),
  FOREIGN KEY(sid,eid,point_id) REFERENCES finding(sid,eid,point_id)
);
CREATE TABLE adoption (
  sid TEXT NOT NULL, did TEXT NOT NULL, aid TEXT NOT NULL, eid TEXT NOT NULL,
  PRIMARY KEY(sid,did,aid), FOREIGN KEY(sid,did) REFERENCES draft(sid,did),
  FOREIGN KEY(sid,aid,eid) REFERENCES evaluation(sid,aid,eid)
);
CREATE TABLE progress (
  sid TEXT NOT NULL, did TEXT NOT NULL, item_id TEXT NOT NULL, mastery TEXT NOT NULL,
  followups INTEGER NOT NULL CHECK(followups IN (0,1,2)), elapsed_ms INTEGER NOT NULL CHECK(elapsed_ms>=0),
  PRIMARY KEY(sid,did,item_id), FOREIGN KEY(sid,did) REFERENCES draft(sid,did),
  FOREIGN KEY(sid,item_id) REFERENCES check_item(sid,item_id)
);
CREATE TABLE advancement (
  sid TEXT NOT NULL, qid TEXT NOT NULL, item_id TEXT NOT NULL, did TEXT NOT NULL,
  aid TEXT NOT NULL, eid TEXT NOT NULL, decision TEXT NOT NULL, next_qid TEXT,
  PRIMARY KEY(sid,item_id,qid), FOREIGN KEY(sid,item_id,qid) REFERENCES question(sid,item_id,qid),
  FOREIGN KEY(sid,did) REFERENCES draft(sid,did),
  FOREIGN KEY(sid,qid,aid) REFERENCES answer(sid,qid,aid),
  FOREIGN KEY(sid,aid,eid) REFERENCES evaluation(sid,aid,eid),
  FOREIGN KEY(sid,next_qid) REFERENCES question(sid,qid)
);
CREATE TABLE interaction (
  sid TEXT NOT NULL, item_id TEXT NOT NULL, seq INTEGER NOT NULL, qid TEXT NOT NULL, did TEXT NOT NULL,
  event_key TEXT NOT NULL, kind TEXT NOT NULL, occurred_at INTEGER NOT NULL, payload_json TEXT NOT NULL,
  PRIMARY KEY(sid,item_id,seq), UNIQUE(sid,event_key),
  FOREIGN KEY(sid,did) REFERENCES draft(sid,did),
  FOREIGN KEY(sid,item_id,qid) REFERENCES question(sid,item_id,qid)
);
CREATE TABLE outbox (
  sid TEXT NOT NULL, event_id TEXT NOT NULL, did TEXT NOT NULL, kind TEXT NOT NULL,
  dedup_key TEXT NOT NULL, state TEXT NOT NULL, created_at INTEGER NOT NULL, body_ref TEXT NOT NULL,
  PRIMARY KEY(sid,event_id), UNIQUE(sid,kind,dedup_key),
  FOREIGN KEY(sid,did) REFERENCES draft(sid,did)
);
CREATE INDEX ix_pending ON outbox(state,created_at,event_id);
CREATE TABLE summary_task (
  sid TEXT NOT NULL, save_id TEXT NOT NULL, state TEXT NOT NULL, file_ref TEXT,
  PRIMARY KEY(sid,save_id), FOREIGN KEY(sid,save_id) REFERENCES savepoint_record(sid,save_id)
);
CREATE INDEX ix_attempt_draft ON attempt(sid,did,state);
CREATE INDEX ix_answer_draft ON answer(sid,did);
CREATE INDEX ix_eval_draft ON evaluation(sid,did);
COMMIT;
