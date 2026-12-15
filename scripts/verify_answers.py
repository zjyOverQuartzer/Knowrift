"""M1-01.3. A real packaged core, an isolated SQL starting position and one-shot process interruptions."""
import ctypes
from contextlib import closing, contextmanager
from concurrent.futures import ThreadPoolExecutor
import http.client
import json
import os
from pathlib import Path
import secrets
import sqlite3
import subprocess
import sys

from verify_core import input_frame, request


def evidence(file):
    with closing(sqlite3.connect(file.resolve().as_uri() + "?mode=ro", uri=True)) as db:
        db.row_factory = sqlite3.Row
        counts = {table: db.execute(f"SELECT count(*) FROM {table}").fetchone()[0]
                  for table in ("answer", "attempt", "answer_receipt", "outbox")}
        row = db.execute("""SELECT d.cv,d.cp,d.elapsed_ms,a.duration_ms,a.confirmed_text,
                            t.start_tick,t.deadline_tick,t.state,o.kind,o.state AS outbox_state,
                            r.accepted_cv,r.submit_key,r.aid,r.initial_tid
                            FROM draft d LEFT JOIN answer a USING(sid,did)
                            LEFT JOIN answer_receipt r USING(sid,did,aid)
                            LEFT JOIN attempt t USING(sid,did,aid)
                            LEFT JOIN outbox o ON o.sid=t.sid AND o.did=t.did AND o.dedup_key=t.tid
                            ORDER BY d.rowid LIMIT 1""").fetchone()
        return counts | (dict(row) if row else {})


@contextmanager
def running(build, root, stage=None):
    instance = secrets.token_hex(16)
    token = secrets.token_hex(32)
    process = subprocess.Popen([(build / "dev-java.txt").read_text(encoding="utf-8-sig").strip(),
                                "-jar", str(build / "knowrift-core.jar"), "--desktop-core"],
                               stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                               env=dict(os.environ, KNOWRIFT_DEV_WORKSPACE=str(root),
                                        KNOWRIFT_DEV_CHECK_FIXTURE="1", KNOWRIFT_DEV_ANSWER_FAULTS="1"),
                               creationflags=subprocess.CREATE_NO_WINDOW)
    try:
        process.stdin.write(input_frame(instance, token, root / "knowrift.sqlite3"))
        process.stdin.flush()
        ready = json.loads(process.stdout.readline())
        assert ready["type"] == "ready", ready
        headers = {"Authorization": "Bearer " + token, "X-Core-Instance-Id": instance}
        if stage:
            (root / ("answer-stop-" + stage)).touch(exist_ok=False)

        def call(path, body=None):
            return request(ready["port"], headers, "/v1/sessions/S/" + path,
                           (dict(requestId=secrets.token_hex(8)) | body) if body else None)
        yield call
    finally:
        process.stdin.close()
        status = process.wait(timeout=12)
        if sys.exc_info()[0] is None:
            assert status == (83 if stage else 0), status


def prepare(file):
    position = dict(questionId="Q", presentation=dict(presentationId="P", visibleQuestionId="Q",
                    phase="ANSWERING", channel="TEXT", elapsedMs=7900, canContinue=False),
                    input=dict(kind="TEXT", inputVersion=5, segmentId="G", text="  原稿 5/8  "))
    with closing(sqlite3.connect(file)) as db:
        db.execute("PRAGMA foreign_keys=ON")
        db.execute("INSERT INTO project VALUES('A','synthetic')")
        db.execute("INSERT INTO session VALUES('S','A','DAILY','synthetic',NULL)")
        db.execute("INSERT INTO draft VALUES('S','D',NULL,'ACTIVE',7,12,7900,?)", (json.dumps(position),))
        db.execute("INSERT INTO check_item VALUES('S','I','D','C',NULL)")
        db.execute("INSERT INTO rubric VALUES('S','I','R','synthetic')")
        db.execute("INSERT INTO question VALUES('S','Q','I','D',0,3,'synthetic','LOCAL','VERIFIED')")
        db.execute("INSERT INTO presentation_receipt VALUES('S','D','press','h','P','Q','TEXT_VISIBLE',12)")
        db.commit()


def exercise(build, root):
    root.mkdir(parents=True)
    file = root / "knowrift.sqlite3"
    with running(build, root) as call:
        prepare(file)
        ctypes.windll.kernel32.GetTickCount64.restype = ctypes.c_uint64
        now = ctypes.windll.kernel32.GetTickCount64()
        body = dict(idempotencyKey="submit", projectId="A", draftId="D", expectedContentVersion=7, questionId="Q",
                    questionSnapshotVersion=3, presentationId="P", segmentId="G", inputVersion=5, inputMode="TEXT",
                    confirmedText="  原稿 5/8  ", answerDurationMs=7900, submittedAtTickMs=now, deadlineTickMs=now + 60000)
        for change in (dict(inputVersion=4), dict(segmentId="old"), dict(confirmedText="wrong")):
            assert call("answers", body | change)[1]["error"]["code"] == "STALE_VERSION"
        assert call("answers", body | dict(deadlineTickMs=now + 60001))[0] == 400
        baseline = evidence(file)
        assert baseline["answer"] == 0 and (baseline["cv"],baseline["cp"]) == (7,12)
    for stage in ("before-checkpoint", "before-commit", "after-commit"):
        with running(build, root, stage) as call:
            assert call("answer-receipts/submit?projectId=A")[1]["data"] == {"receiptStatus":"NOT_FOUND"}
            try:
                response = call("answers", body)
                raise AssertionError(response)
            except (http.client.RemoteDisconnected, ConnectionResetError):
                pass
        data = evidence(file)
        print(stage, "process exit=83", json.dumps(data, ensure_ascii=False))
        if stage != "after-commit":
            assert data == baseline
    assert [data[k] for k in ("answer", "attempt", "answer_receipt", "outbox")] == [1,1,1,1]
    assert (data["cv"], data["cp"], data["accepted_cv"]) == (8,13,8)
    assert data["state"] == "QUEUED" and data["kind"] == "EVALUATE" and data["outbox_state"] == "PENDING"
    assert (data["start_tick"], data["deadline_tick"], data["duration_ms"]) == (now, now + 60000, 7900)
    with running(build, root) as call:
        rc, receipt = call("answer-receipts/submit?projectId=A")
        assert rc == 200 and receipt["data"]["answerId"] == data["aid"]
        with ThreadPoolExecutor(max_workers=2) as pool:
            results = list(pool.map(lambda _: call("answers", body), range(2)))
        assert all(code == 200 and response["data"]["initialAttemptId"] == data["initial_tid"]
                   for code, response in results)
        assert call("answers", body | dict(confirmedText="other"))[1]["error"]["code"] == "CONTENT_CONFLICT"
        assert call("answers", body | dict(idempotencyKey="other"))[1]["error"]["code"] == "ANSWER_EXISTS"
        assert evidence(file) == data
        print("PASS S03/S13/R12 acceptance, lost receipt, replay, changed text and second key")
    late = root / "late"
    late.mkdir()
    with running(build, late) as call:
        prepare(late / "knowrift.sqlite3")
        expired = body | dict(submittedAtTickMs=now-60000, deadlineTickMs=now)
        with ThreadPoolExecutor(max_workers=2) as pool:
            replies = list(pool.map(lambda _: call("answers", expired), range(2)))
        assert sorted(code for code, _ in replies) == [200,201], replies
        assert replies[0][1]["data"] == replies[1][1]["data"]
        timeout = evidence(late / "knowrift.sqlite3")
        assert timeout["state"] == "TIMED_OUT" and timeout["outbox"] == 0
        assert timeout["answer"] == timeout["attempt"] == timeout["answer_receipt"] == 1
        print("PASS concurrent expired acceptance", json.dumps(timeout, ensure_ascii=False))


if __name__ == "__main__":
    if sys.argv[1] == "read":
        print(json.dumps(evidence(Path(sys.argv[2])), ensure_ascii=False))
    else:
        exercise(*(Path(value).resolve() for value in sys.argv[1:]))
