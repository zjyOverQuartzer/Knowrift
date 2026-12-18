"""M1-01.2 isolated JAR scope and checkpoint acceptance. No service calls."""
from contextlib import closing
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

from verify_core import input_frame, request

SAMPLE = "# 知隙检验夹具\n\n进程拥有独立的地址空间。\n\n同一进程的线程共享地址空间。\n"


def capture(path):
    with closing(sqlite3.connect(path.resolve().as_uri() + "?mode=ro", uri=True)) as db:
        row = db.execute("SELECT cv,cp,elapsed_ms,position_json,state,did FROM draft ORDER BY rowid DESC LIMIT 1").fetchone()
        if not row:
            return {}
        position = json.loads(row[3])
        presentation = position.get("presentation", {})
        return dict(cv=row[0], cp=row[1], elapsed=row[2], phase=presentation.get("phase"),
                    question=position.get("questionId", ""), text=position.get("input", {}).get("text"),
                    shown=db.execute("SELECT count(*) FROM presentation_receipt").fetchone()[0],
                    answers=db.execute("SELECT count(*) FROM answer").fetchone()[0],
                    draft=row[4], questions=db.execute("SELECT count(*) FROM question").fetchone()[0],
                    active_outbox=db.execute(
                        "SELECT count(*) FROM outbox WHERE state IN ('PENDING','CLAIMED','RUNNING')").fetchone()[0],
                    open_attempts=db.execute(
                        "SELECT count(*) FROM attempt WHERE state IN ('QUEUED','RUNNING')").fetchone()[0])


def exercise(build, root):
    file = root / "knowrift.sqlite3"
    instance, token = secrets.token_hex(16), secrets.token_hex(32)
    root.mkdir(parents=True)
    child = subprocess.Popen([(build / "dev-java.txt").read_text(encoding="utf-8-sig").strip(),
                              "-jar", str(build / "knowrift-core.jar"), "--desktop-core"],
                             env=dict(os.environ, KNOWRIFT_DEV_WORKSPACE=str(root), KNOWRIFT_DEV_CHECK_FIXTURE="1"),
                             stdin=subprocess.PIPE, stdout=subprocess.PIPE, creationflags=subprocess.CREATE_NO_WINDOW)
    try:
        def frame(message):
            child.stdin.write(message)
            child.stdin.flush()
            return json.loads(child.stdout.readline())

        info = frame(input_frame(instance, token, file, capabilities=["projects.read", "session.events", "check.host"]))
        assert info["type"] == "ready", info
        headers = {"Authorization": "Bearer " + token, "X-Core-Instance-Id": instance}

        def call(path, status=200, **body):
            code, response = request(info["port"], headers, "/v1/" + path,
                                     (dict(requestId="test") | body) if body else None)
            assert code == status, (path, code, response)
            return response["data"] if status < 400 else response["error"]["code"]

        project = call("projects", 201, name="合成题", idempotencyKey="project")["projectId"]
        other = call("projects", 201, name="另一项目", idempotencyKey="other")["projectId"]
        inbox = root / "material-inbox" / instance
        inbox.mkdir(exist_ok=True, parents=True)
        ref = secrets.token_hex(16)
        raw = SAMPLE.encode()
        meta = json.dumps(dict(projectId=project, displayName="check.md", byteCount=len(raw),
                               sha256=hashlib.sha256(raw).hexdigest())).encode()
        (inbox / (ref + ".md")).write_bytes(raw)
        (inbox / (ref + ".json")).write_bytes(meta)
        signature = hmac.digest(bytes.fromhex(token), ref.encode() + b"\0" + meta, "sha256").hex()
        item = call("imports", 202, idempotencyKey="import", projectId=project, preference="LOCAL_MARKDOWN",
                    files=[dict(scope="WHOLE_DOCUMENT", fileRef=ref + "." + signature)])["items"][0]
        for _ in range(60):
            if call(f"tasks/{item['taskId']}?projectId={project}")["state"] == "SUCCEEDED":
                break
            time.sleep(.1)
        scope = f"projects/{project}/scope"
        old = call(scope)["scopeRef"]
        latest = call(scope, 201, expectedScopeVersion=0, materialRevisionIds=[item["revisionId"]],
                      projectId=project, idempotencyKey="select")["scopeRef"]
        start = dict(idempotencyKey="start", mode="DAILY", projectId=project, scopeRef=latest,
                     allowExtension=False, allowSearch=False)
        assert call("sessions", 409, **(start | dict(scopeRef=old))) == "STALE_VERSION"
        assert call("sessions", 403, **(start | dict(projectId=other))) == "SCOPE_FORBIDDEN"
        source = root / "materials" / (item["revisionId"] + ".md")
        source.write_bytes(b"changed")
        assert call("sessions", 409, **start) == "SOURCE_FIXTURE_UNAVAILABLE"
        source.write_bytes(raw)
        first = call("sessions", 201, **start)
        assert call("sessions", **start) == first
        assert first["presentation"]["phase"] == "PRESENTING" and first["presentation"]["elapsedMs"] == 0
        sid, did = first["sessionId"], first["draftId"]
        path = f"sessions/{sid}"
        with closing(sqlite3.connect(file)) as db:
            assert [db.execute("SELECT count(*) FROM " + table).fetchone()[0] for table in
                    ("check_item", "question", "rubric", "question_source")] == [2, 2, 2, 2]
            for index in range(1, 13):
                db.execute("UPDATE draft SET cv=min(7,cv+1),cp=cp+1")
            db.commit()
            assert capture(file)["cv"] == 7 and capture(file)["cp"] == 12
            snap = call(path + "?projectId=" + project)["session"]
            shown = snap["presentation"]["presentationId"]
            location = dict(projectId=project, draftId=did, presentationId=shown)
            visible = path + "/visible?" + urlencode(location | dict(contentVersion=7, checkpointVersion=12))
            view = call(visible)
            assert "线程" not in json.dumps(view, ensure_ascii=False) and "rubric" not in str(view)
            assert call(visible.replace(project, other), 404) == "RESOURCE_NOT_FOUND"
            identity = location | dict(expectedContentVersion=7, visibleQuestionId=view["visibleQuestionId"])
            press = identity | dict(sessionId=sid, event="TEXT_VISIBLE", occurredAtTickMs=101, idempotencyKey="p")
            ack = call(path + "/presentations", 201, **press)
            assert ack["checkpointVersion"] == 13 and call(path + "/presentations", **press) == ack
            assert call(path + "/presentations", 409, **(press | dict(occurredAtTickMs=102))) == "CONTENT_CONFLICT"
            assert call(visible, 409) == "STALE_VERSION"
            tick = identity | dict(sessionId=sid, action="clock", segmentId=view["input"]["segmentId"], deltaMs=800)
            def clock(data):
                return frame((json.dumps(dict(type="check.host", coreInstanceId=instance, request=secrets.token_hex(16),
                                              payload=data)) + "\n").encode())["result"]
            assert clock(tick) == {"elapsedMs": 800}
            before = capture(file)
            assert (before["cv"], before["cp"], before["elapsed"]) == (7,14,800)
            stale_rows = db.execute("UPDATE draft SET cp=cp+1,position_json='{}' WHERE cv=7 AND cp=12").rowcount
            db.commit()
            assert stale_rows == 0 and capture(file) == before
            command = identity | dict(action="EDIT_TEXT", expectedInputVersion=0, segmentId=tick["segmentId"],
                                      idempotencyKey="edit", text="合成草稿")
            saved = call(path + "/inputs", 201, **command)
            assert saved["checkpointVersion"] == 15 and saved["contentVersion"] == 7
            assert call(path + "/inputs", **command) == saved
            assert call(path + "/inputs", 409, **(command | dict(text="旧稿"))) == "CONTENT_CONFLICT"
            assert call(path + "/inputs", 409, **(command | dict(idempotencyKey="old"))) == "STALE_VERSION"
            assert all("合成草稿" not in row[0] for row in db.execute("SELECT response_json FROM material_command_receipt"))
            # Simulate only the boundary after a future advance. No submission or evaluation is implemented here.
            next_id = db.execute("SELECT qid FROM question WHERE qid<>?", (identity["visibleQuestionId"],)).fetchone()[0]
            pos = json.loads(db.execute("SELECT position_json FROM draft").fetchone()[0])
            pos["questionId"] = next_id
            pos["presentation"].update(visibleQuestionId=next_id, presentationId="next", elapsedMs=100)
            pos["input"].update(text="新稿", segmentId="next")
            db.execute("UPDATE draft SET cv=cv+1,cp=cp+1,position_json=?", (json.dumps(pos),))
            db.commit()
            new = capture(file)
            assert clock(tick)["code"] == "STALE_VERSION"
            assert call(path + "/presentations", **press) == ack
            assert capture(file) == new
            print(json.dumps(dict(start=[7,12], shown=ack, timed=before, staleRows=stale_rows, edited=saved,
                                  simulatedAdvance=new, replay="unchanged", answers=0), ensure_ascii=False))
    finally:
        child.stdin.close()
        assert child.wait(timeout=12) == 0
    print("PASS M1-01.2 JAR scope, visible pairing, A44-02, stale ticks, replays. Java exit=0")


if __name__ == "__main__":
    if sys.argv[1] == "read":
        print(json.dumps(capture(Path(sys.argv[2])), ensure_ascii=False))
    else:
        exercise(*(Path(value).resolve() for value in sys.argv[1:]))
