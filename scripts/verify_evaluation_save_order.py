"""M1-01.4 S05 preflight with packaged Java and an isolated SQLite save fixture."""

from contextlib import closing, contextmanager
import ctypes
import hashlib
import hmac
import json
import os
from pathlib import Path
import secrets
import sqlite3
import subprocess
import sys
import time
from urllib.parse import urlencode

from verify_checks import SAMPLE
from verify_core import input_frame, request


@contextmanager
def core(build, workspace, *, with_host=False):
    workspace.mkdir(parents=True)
    instance, token = secrets.token_hex(16), secrets.token_hex(32)
    database = workspace / "knowrift.sqlite3"
    environment = dict(os.environ, KNOWRIFT_DEV_WORKSPACE=str(workspace),
                       KNOWRIFT_DEV_CHECK_FIXTURE="1", KNOWRIFT_DEV_EVALUATION_FAULTS="1")
    java = (build / "dev-java.txt").read_text(encoding="utf-8-sig").strip()
    with (workspace / "java.log").open("wb") as log:
        child = subprocess.Popen([java, "-jar", str(build / "knowrift-core.jar"), "--desktop-core"],
                                 env=environment, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                 stderr=log, creationflags=subprocess.CREATE_NO_WINDOW)
        try:
            child.stdin.write(input_frame(instance, token, database,
                                         capabilities=["projects.read", "session.events", "check.host"]))
            child.stdin.flush()
            ready = json.loads(child.stdout.readline())
            assert ready["type"] == "ready", ready
            headers = {"Authorization": f"Bearer {token}", "X-Core-Instance-Id": instance}

            def call(path, status=200, **payload):
                body = {"requestId": secrets.token_hex(8)} | payload if payload else None
                code, response = request(ready["port"], headers, f"/v1/{path}", body)
                assert code == status, (path, code, response)
                return response["data"]

            def host(**payload):
                request_id = secrets.token_hex(16)
                frame = dict(type="check.host", request=request_id, coreInstanceId=instance, payload=payload)
                child.stdin.write(json.dumps(frame).encode() + b"\n")
                child.stdin.flush()
                reply = json.loads(child.stdout.readline())
                assert reply["request"] == request_id and reply["coreInstanceId"] == instance
                return reply["result"]

            yield (call, instance, token, host) if with_host else (call, instance, token)
        finally:
            child.stdin.close()
            try:
                code = child.wait(timeout=12)
            except subprocess.TimeoutExpired:
                child.kill()
                child.wait()
                raise
            child.stdout.close()
            assert code == 0, code


def wait_for(read, check, name, timeout=10):
    deadline = time.monotonic() + timeout
    while True:
        value = read()
        if check(value):
            return value
        if time.monotonic() >= deadline:
            raise AssertionError((name, value))
        time.sleep(.04)


def submit(call, workspace, instance, token, answer="进程各有独立的地址空间。", hint_state=None):
    project = call("projects", 201, name="S05 合成资料", idempotencyKey="project")["projectId"]
    raw = SAMPLE.encode()
    inbox = workspace / "material-inbox" / instance
    inbox.mkdir(parents=True, exist_ok=True)
    reference = secrets.token_hex(16)
    meta = json.dumps(dict(projectId=project, displayName="s05.md", byteCount=len(raw),
                           sha256=hashlib.sha256(raw).hexdigest())).encode()
    (inbox / (reference + ".md")).write_bytes(raw)
    (inbox / (reference + ".json")).write_bytes(meta)
    signature = hmac.digest(bytes.fromhex(token), reference.encode() + b"\0" + meta, "sha256").hex()
    item = call("imports", 202, projectId=project, idempotencyKey="import", preference="LOCAL_MARKDOWN",
                files=[dict(scope="WHOLE_DOCUMENT", fileRef=reference + "." + signature)])["items"][0]
    wait_for(lambda: call(f"tasks/{item['taskId']}?projectId={project}")["state"],
             lambda state: state == "SUCCEEDED", "import")
    scope = call(f"projects/{project}/scope", 201, idempotencyKey="scope", projectId=project,
                 expectedScopeVersion=0, materialRevisionIds=[item["revisionId"]])
    snap = call("sessions", 201, idempotencyKey="start", mode="DAILY", projectId=project,
                scopeRef=scope["scopeRef"], allowExtension=False, allowSearch=False)
    sid, did = snap["sessionId"], snap["draftId"]
    path = f"sessions/{sid}"
    presentation = snap["presentation"]["presentationId"]
    view = call(path + "/visible?" + urlencode(dict(projectId=project, draftId=did,
                presentationId=presentation, contentVersion=0, checkpointVersion=0)))
    identity = dict(projectId=project, draftId=did, expectedContentVersion=0, presentationId=presentation)
    question, segment = view["visibleQuestionId"], view["input"]["segmentId"]
    clock = ctypes.windll.kernel32.GetTickCount64
    clock.restype = ctypes.c_uint64
    call(path + "/presentations", 201, **identity, sessionId=sid, event="TEXT_VISIBLE",
         visibleQuestionId=question, occurredAtTickMs=clock(), idempotencyKey="show")
    if hint_state is not None:
        hint_command = dict(**identity, visibleQuestionId=question, idempotencyKey="hint")
        hint = call(path + "/hints", 201, **hint_command)
        assert hint.get("hintId") and hint.get("text"), hint
        assert call(path + "/hints", 200, **hint_command) == hint
        states = {"GENERATED": [], "UNRESOLVED": ["UNRESOLVED"], "SHOWN": ["UNRESOLVED", "SHOWN"]}
        for stage in states[hint_state]:
            delivery = dict(**identity, visibleQuestionId=question, idempotencyKey="hint-" + stage, hintId=hint["hintId"],
                            state=stage, channel="TEXT", occurredAtTickMs=clock())
            result = call(path + "/hint-deliveries", 201, **delivery)
            assert call(path + "/hint-deliveries", 200, **delivery) == result
            assert call(path + "/hint-deliveries", 200, **(delivery | {"idempotencyKey": "repeat-" + stage})) == result
        with closing(sqlite3.connect(workspace / "knowrift.sqlite3")) as db:
            assert db.execute("SELECT cv FROM draft WHERE state='ACTIVE'").fetchone()[0] == 0
    edit = call(path + "/inputs", 201, **identity, visibleQuestionId=question, action="EDIT_TEXT",
                expectedInputVersion=0, segmentId=segment, idempotencyKey="edit", text=answer)
    started = clock()
    return call(path + "/answers", 201, **identity, idempotencyKey="answer", questionId=question,
                questionSnapshotVersion=view["visibleSnapshotVersion"], inputMode="TEXT", segmentId=segment,
                inputVersion=edit["inputVersion"], confirmedText=answer, answerDurationMs=0,
                submittedAtTickMs=started, deadlineTickMs=started + 60000)


def snapshot(database):
    with closing(sqlite3.connect(database)) as db:
        db.execute("BEGIN")
        draft = db.execute("SELECT cv,cp,state FROM draft").fetchone()
        attempt = db.execute("SELECT state,reason FROM attempt").fetchone()
        event = db.execute("SELECT state,claim_version FROM outbox WHERE kind='EVALUATE'").fetchone()
        counts = {table: db.execute(f"SELECT count(*) FROM {table}").fetchone()[0]
                  for table in ("answer", "evaluation", "adoption", "advancement", "savepoint_record", "summary_task")}
        return dict(draft=draft, attempt=attempt, event=event, counts=counts)


def save_fixture(database, expected, cancel):
    with closing(sqlite3.connect(database, isolation_level=None)) as db:
        db.execute("PRAGMA foreign_keys=ON")
        db.execute("PRAGMA recursive_triggers=ON")
        db.execute("BEGIN IMMEDIATE")
        row = db.execute("SELECT sid,did,cv FROM draft WHERE state='ACTIVE'").fetchone()
        if not row or row[2] != expected:
            db.rollback()
            return False
        sid, did, cv = row
        if cancel:
            db.execute("""UPDATE outbox SET state='CANCELLED', finished_at=max(created_at,?),
                           claimed_at=NULL,lease_until=NULL,worker_id=NULL
                           WHERE sid=? AND did=? AND kind='EVALUATE' AND state='RUNNING'""",
                       (int(time.time() * 1000), sid, did))
            db.execute("""UPDATE attempt SET state='CANCELLED',reason='SAVE_CANCELLED',retryable=1
                           WHERE sid=? AND did=? AND state='RUNNING'""", (sid, did))
        else:
            db.execute("""UPDATE outbox SET state='CANCELLED', finished_at=max(created_at,?),
                           claimed_at=NULL,lease_until=NULL,worker_id=NULL
                           WHERE sid=? AND did=? AND kind='ADVANCE' AND state IN ('PENDING','CLAIMED','RUNNING')""",
                       (int(time.time() * 1000), sid, did))
        committed = int(time.time() * 1000)
        db.execute("INSERT INTO savepoint_record VALUES (?, 'fixture-save', ?, ?, 0)", (sid, did, committed))
        db.execute("INSERT INTO summary_task VALUES ('FULL', ?, 'fixture-save', 'PENDING', NULL)", (sid,))
        db.execute("INSERT INTO op_receipt VALUES (?, 'fixture-close', ?, 'SAVE', 'fixture', ?, NULL, NULL, 'fixture-save', ?)",
                   (sid, did, cv, committed))
        db.execute("UPDATE draft SET state='SAVED' WHERE sid=? AND did=?", (sid, did))
        db.execute("UPDATE session SET head_save_id='fixture-save' WHERE sid=?", (sid,))
        db.commit()
        return True


def exercise(build, root):
    results = {}
    for order in ("save-first", "evaluation-first"):
        workspace = root / order
        database = workspace / "knowrift.sqlite3"
        with core(build, workspace) as (call, instance, token):
            pause = workspace / "evaluation-publication-pause"
            pause.touch(exist_ok=False)
            receipt = submit(call, workspace, instance, token)
            accepted = wait_for(lambda: snapshot(database),
                                lambda value: value["event"] and value["event"][0] == "RUNNING",
                                "paused publication")
            assert accepted["counts"]["evaluation"] == 0, accepted
            expected = accepted["draft"][0]
            if order == "save-first":
                assert save_fixture(database, expected, True)
                pause.unlink()
                marker = workspace / "evaluation-publication-attempted"
                wait_for(marker.exists, bool, "late publication attempted after save")
            else:
                pause.unlink()
                evaluated = wait_for(lambda: snapshot(database),
                                     lambda value: value["counts"]["adoption"] == 1, "evaluation published")
                assert not save_fixture(database, expected, False)
                assert snapshot(database)["counts"]["savepoint_record"] == 0
                assert save_fixture(database, evaluated["draft"][0], False)
        end = snapshot(database)
        assert end["draft"][2] == "SAVED", end
        assert end["counts"]["answer"] == end["counts"]["savepoint_record"] == end["counts"]["summary_task"] == 1, end
        published = int(order == "evaluation-first")
        assert end["counts"]["evaluation"] == end["counts"]["adoption"] == published, end
        assert end["attempt"][0] == ("COMPLETED" if published else "CANCELLED"), end
        assert end["event"][0] == ("SUCCEEDED" if published else "CANCELLED"), end
        results[order] = dict(initialAttemptId=receipt["initialAttemptId"], accepted=accepted, final=end)
    report = json.dumps(dict(saveEntrance="SQLite test fixture", javaExit=0, sequences=results), indent=2, ensure_ascii=False)
    (root / "s05.json").write_text(report + "\n", encoding="utf-8")
    print(report)


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit("usage: verify_evaluation_save_order.py <build-directory> <new-run-directory>")
    exercise(*(Path(argument).resolve() for argument in sys.argv[1:]))
