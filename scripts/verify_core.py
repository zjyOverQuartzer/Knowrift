"""End-to-end checks against the executable JAR using only isolated databases."""
import hashlib
import hmac
import time
from contextlib import closing
import http.client
import json
from pathlib import Path
import re
import secrets
import sqlite3
import subprocess
import tempfile
from urllib.parse import urlencode

ROOT = Path(__file__).resolve().parents[1]
DOCS = ROOT / "docs"
JAR = ROOT / "backend" / "target" / "knowrift-core.jar"
CREATE_NO_WINDOW = subprocess.CREATE_NO_WINDOW


def verify_frozen_files():
    for folder in ("design_docs", "plan_docs"):
        manifest, = (DOCS / folder).glob("*冻结清单_V1.0.md")
        items = re.findall(r"\]\(([^)]+)\) \| \x60([a-f0-9]{64})\x60", manifest.read_text(encoding="utf-8"))
        if len(items) != {"design_docs": 11, "plan_docs": 9}[folder]:
            raise RuntimeError("Incomplete frozen manifest")
        for name, checksum in items:
            if hashlib.sha256((manifest.parent / name).read_bytes()).hexdigest() != checksum:
                raise RuntimeError(f"Frozen file differs: {name}")
        print(f"Frozen {folder}: {len(items)} matching entries")


def verify_initialization_schema():
    source, = (DOCS / "design_docs").glob("*数据库设计_V1.0.sql")
    resource = ROOT / "backend/src/main/resources/db/V1__workspace.sql"
    schema = "SELECT type,name,tbl_name,sql FROM sqlite_schema ORDER BY type,name"
    with closing(sqlite3.connect(":memory:")) as expected, closing(sqlite3.connect(":memory:")) as actual:
        expected.executescript(source.read_text(encoding="utf-8"))
        actual.executescript(resource.read_text(encoding="utf-8"))
        assert expected.execute(schema).fetchall() == actual.execute(schema).fetchall()
    print("PASS V1 initialization schema matches the frozen SQLite attachment")


def input_frame(instance, token, file, **fields):
    hello = {
        "type": "hello", "major": 1, "minor": 0, "coreInstanceId": instance,
        "token": token, "databasePath": str(file), "capabilities": ["projects.read", "session.events"],
    }
    hello.update(fields)
    return (json.dumps(hello, ensure_ascii=False) + "\n").encode("utf-8")


def request(port, fields, path="/v1/projects", body=None):
    client = http.client.HTTPConnection("127.0.0.1", port, timeout=3)
    try:
        if body is None:
            client.request("GET", path, headers={"X-Request-Id": "req-probe"} | fields)
        else:
            content = body if isinstance(body, bytes) else json.dumps(body).encode("utf-8")
            client.request("POST", path, body=content, headers={"Content-Type": "application/json"} | fields)
        reply = client.getresponse()
        return reply.status, json.loads(reply.read())
    finally:
        client.close()


def core():
    return subprocess.Popen(
        ["java.exe", "-jar", str(JAR), "--desktop-core"],
        stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
        creationflags=CREATE_NO_WINDOW,
    )


def reject(frame, code):
    with core() as child:
        try:
            response, _ = child.communicate(frame, timeout=18)
        except subprocess.TimeoutExpired:
            child.kill()
            child.communicate()
            raise
        assert child.returncode == 1
        reply = json.loads(response)
        assert reply["type"] == "failed" and reply["code"] == code


def accepted(instance, token, db, old=None, exercise=None, nonempty=False):
    with core() as child:
        try:
            child.stdin.write(input_frame(instance, token, db))
            child.stdin.flush()
            # A bounded wait even if the protocol stops producing a frame.
            from concurrent.futures import ThreadPoolExecutor
            with ThreadPoolExecutor(max_workers=1) as executor:
                result = executor.submit(child.stdout.readline, 8193)
                try:
                    reply = json.loads(result.result(15))
                except Exception:
                    child.kill()
                    raise
            assert reply["type"] == "ready" and reply["coreInstanceId"] == instance
            assert reply["host"] == "127.0.0.1" and reply["major"] == 1 and reply["minor"] == 0
            port = reply["port"]
            authorized = {"X-Core-Instance-Id": instance, "Authorization": "Bearer " + token}
            code, payload = request(port, authorized)
            assert code == 200 and payload["success"] and payload["requestId"] == "req-probe"
            if not nonempty:
                assert payload["data"] == {"items": [], "nextCursor": None}
            for headers in ({}, authorized | {"Authorization": "Bearer incorrect"}, old):
                if headers is None:
                    continue
                code, payload = request(port, headers)
                assert code == 401 and payload["error"]["code"] == "INSTANCE_EXPIRED"
            code, payload = request(port, authorized, "/v1/events?" + urlencode(
                {"projectId": "synthetic", "sessionId": "missing", "streamId": "stale", "after": 0}))
            assert code == 404 and payload["error"]["code"] == "RESOURCE_NOT_FOUND"
            if exercise:
                exercise(port, authorized)
            child.stdin.close()
            assert child.wait(5) == 0
            return authorized
        finally:
            if child.poll() is None:
                child.kill()


def materials_probe(root):
    database = root / "materials-synthetic" / "knowrift.sqlite3"
    instance = secrets.token_hex(16)
    token = secrets.token_hex(32)
    state = {}
    sample_paths = [root / "source-a" / "same.md", root / "source-b" / "same.md"]
    samples = [
        "# A\r\n\r\n## 定位\r\nA 独有正文\r\n",
        "# B\nB 独有正文\n![远程](https://example.invalid/unavailable.png)\n",
    ]
    for path, source in zip(sample_paths, samples):
        path.parent.mkdir()
        path.write_bytes(source.encode("utf-8"))

    def staged(project, sample_path, tamper=False):
        folder = database.parent / "material-inbox" / instance
        folder.mkdir(parents=True, exist_ok=True)
        identifier = secrets.token_hex(16)
        body = sample_path.read_bytes()
        metadata = json.dumps({
            "projectId": project, "displayName": sample_path.name, "byteCount": len(body),
            "sha256": hashlib.sha256(body).hexdigest(),
        }).encode("utf-8")
        (folder / f"{identifier}.json").write_bytes(metadata)
        (folder / f"{identifier}.md").write_bytes(body + b"!" if tamper else body)
        signature = hmac.digest(bytes.fromhex(token), identifier.encode("ascii") + b"\0" + metadata, "sha256").hex()
        return f"{identifier}.{signature}"

    def exercise(port, headers):
        def get(path, expected=200):
            code, payload = request(port, headers, "/v1/" + path)
            assert code == expected, (path, code, payload)
            return payload["data"] if expected < 400 else payload["error"]["code"]

        def post(path, expected, request_id="fixture-1", **fields):
            code, payload = request(port, headers, "/v1/" + path, {"requestId": request_id} | fields)
            assert code == expected and payload["requestId"] == request_id, (path, code, payload)
            return payload["data"] if expected < 400 else payload["error"]["code"]

        code, _ = request(port, {}, "/v1/projects", {"requestId": "forbidden"})
        assert code == 401
        code, _ = request(port, headers, "/v1/projects",
                          b'{"requestId":"dupe","requestId":"dupe2","idempotencyKey":"x","name":"X"}')
        assert code == 400
        code, _ = request(port, headers, "/v1/projects",
                          {"requestId": "extra", "idempotencyKey": "x", "name": "X", "projectId": "bad"})
        assert code == 400
        rejected, _ = request(port, headers, "/different/v1/projects", {
            "requestId": "route", "idempotencyKey": "wrong-route", "name": "blocked",
        })
        assert rejected == 404 and get("projects")["items"] == []
        created = post("projects", 201, idempotencyKey="project-key", name="合成项目 A")
        assert post("projects", 200, "fixture-2", idempotencyKey="project-key", name="合成项目 A") == created
        assert post("projects", 409, idempotencyKey="project-key", name="变化") == "CONTENT_CONFLICT"
        project = created["projectId"]
        other = post("projects", 201, idempotencyKey="other-project", name="合成项目 B")["projectId"]
        imported = {
            "idempotencyKey": "import-key", "projectId": project, "preference": "LOCAL_MARKDOWN",
            "files": [{"fileRef": ref, "scope": "WHOLE_DOCUMENT"} for ref in (
                staged(project, sample_paths[0]), staged(project, sample_paths[1]),
                staged(other, sample_paths[0]), staged(project, sample_paths[0], tamper=True), "C:/unauthorized.md")],
        }
        received = post("imports", 202, **imported)
        assert post("imports", 202, "fixture-3", **imported) == received
        assert post("imports", 409, **(imported | {"preference": "different"})) == "CONTENT_CONFLICT"
        a, b, cross, tampered, unauthorized = received["items"]
        assert cross["reason"] == unauthorized["reason"] == "FILE_NOT_AUTHORIZED"
        assert tampered["reason"] == "SOURCE_COPY_MISMATCH"
        assert a["taskId"] != b["taskId"] and a["revisionId"] != b["revisionId"]
        assert get(f"tasks/{a['taskId']}?projectId={other}", 404) == "RESOURCE_NOT_FOUND"
        for item, expected in [(a, "SUCCEEDED"), (b, "PARTIAL")]:
            for _ in range(50):
                task = get(f"tasks/{item['taskId']}?projectId={project}")
                if task["state"] != "QUEUED":
                    break
                time.sleep(.1)
            assert task["state"] == expected and task["resultRef"] == item["revisionId"], task
        assert task["reason"] == "IMAGE_REFERENCES_UNPROCESSED:[3]"
        listing = get(f"projects/{project}/materials")
        assert [entry["displayName"] for entry in listing] == ["same.md", "same.md"]
        assert len(get(f"projects/{other}/materials")) == 0
        scope_path = f"projects/{project}/scope"
        initial = get(scope_path)
        assert initial["scopeVersion"] == 0 and initial["ready"] == []
        rev = a["revisionId"]
        selection = {"idempotencyKey": "scope-key", "projectId": project, "expectedScopeVersion": 0,
                     "materialRevisionIds": [rev]}
        scope = post(scope_path, 201, **selection)
        assert scope["scopeVersion"] == 1 and scope["ready"] == [rev] and scope["excluded"] == [b["revisionId"]]
        assert post(scope_path, 200, "fixture-4", **selection) == scope
        assert post(scope_path, 409, **(selection | {"idempotencyKey": "stale"})) == "STALE_VERSION"
        assert post(scope_path, 409, **(selection | {"materialRevisionIds": [b["revisionId"]]})) == "CONTENT_CONFLICT"
        assert post(f"projects/{other}/scope", 404, **(selection | {"projectId": other})) == "RESOURCE_NOT_FOUND"
        assert post(f"projects/{other}/scope", 400, **selection) == "INVALID_ARGUMENT"
        wrong, _ = request(port, headers, f"/else/projects/{project}/scope", {
            "requestId": "route", **(selection | {"idempotencyKey": "wrong-route", "expectedScopeVersion": 1}),
        })
        assert wrong == 404 and get(scope_path) == scope
        historical = get(scope_path + "?scopeVersion=0")
        assert historical["scopeVersion"] == 0 and historical["scopeRef"] == initial["scopeRef"]
        assert not historical["ready"]
        assert get(scope_path + "?scopeVersion=1") == scope
        assert get(scope_path + "?scopeVersion=2", 404) == "RESOURCE_NOT_FOUND"
        detail = f"projects/{project}/materials/{rev}"
        assert get(detail + "?scopeVersion=0", 409) == "STALE_VERSION"
        assert get(detail + "?scopeVersion=1&fragmentId=unknown", 404) == "RESOURCE_NOT_FOUND"
        assert get(f"projects/{project}/materials/{b['revisionId']}?scopeVersion=1", 404) == "RESOURCE_NOT_FOUND"
        original = get(detail + "?scopeVersion=1&fragmentId=f2")
        assert original["fragments"] == [{
            "fragmentId": "f2", "headingPath": ["A", "定位"], "lineStart": 3, "lineEnd": 4,
            "body": "## 定位\r\nA 独有正文\r\n", "imageOrigin": None,
        }], original
        state.update(detail=detail, original=original, scope_path=scope_path, scope=scope, a=a, b=b,
                     project=project, other=other, replay=imported, receipt=received)
        assert get(f"projects/{other}/materials/{rev}?scopeVersion=0", 404) == "RESOURCE_NOT_FOUND"

        boundary = [(9_999_999, b"X"), (10_000_000, b"Y"), (10_000_001, b"Z")]
        for size, fill in boundary:
            sample = root / f"boundary-{size}.md"
            sample.write_bytes(b"# Big\n" + fill * (size - 10) + b"END!")
            ref = staged(other, sample)
            result = post("imports", 202, idempotencyKey=f"boundary-{size}", projectId=other,
                          preference="LOCAL_MARKDOWN", files=[{"fileRef": ref, "scope": "WHOLE_DOCUMENT"}])["items"][0]
            if size > 10_000_000:
                assert "taskId" not in result
                continue
            for _ in range(100):
                task_result = get(f"tasks/{result['taskId']}?projectId={other}")
                if task_result["state"] != "QUEUED":
                    break
                time.sleep(.1)
            assert task_result["state"] == "SUCCEEDED", task_result
            selected = post(f"projects/{other}/scope", 201, idempotencyKey=f"scope-{size}", projectId=other,
                            expectedScopeVersion=size - 9_999_999, materialRevisionIds=[result["revisionId"]])
            path = f"projects/{other}/materials/{result['revisionId']}?scopeVersion={selected['scopeVersion']}"
            first = get(path)
            second = get(path + "&page=" + first["nextPage"])
            assert len(first["fragments"][0]["body"]) == len(second["fragments"][0]["body"]) == 24_000
            assert second["fragments"][0]["body"] == fill.decode() * 24_000
            end = get(path + f"&page=0-{size - 4}")
            assert end["fragments"][0]["body"] == "END!" and end["nextPage"] is None

        many = root / "many.md"
        parent = "Parent marker " + "x" * 8192
        many.write_bytes(("# " + parent + "\n").encode("utf-8") +
                         b"".join(f"## Heading {i}\nText {i}\n".encode("utf-8") for i in range(2_001)))
        ref = staged(other, many)
        material = post("imports", 202, idempotencyKey="many", projectId=other, preference="LOCAL_MARKDOWN",
                        files=[{"fileRef": ref, "scope": "WHOLE_DOCUMENT"}])["items"][0]
        for _ in range(100):
            task_result = get(f"tasks/{material['taskId']}?projectId={other}")
            if task_result["state"] != "QUEUED":
                break
            time.sleep(.1)
        assert task_result["state"] == "SUCCEEDED", task_result
        post(f"projects/{other}/scope", 201, idempotencyKey="many-headings", projectId=other,
             expectedScopeVersion=2, materialRevisionIds=[material["revisionId"]])
        path = f"projects/{other}/materials/{material['revisionId']}?scopeVersion=3"
        first = get(path)
        second = get(path + "&page=" + first["nextPage"])
        assert len(first["fragments"]) == 8 and len(second["fragments"]) == 8
        shown_parent = parent[:159] + "…"
        assert second["fragments"][0]["headingPath"] == [shown_parent, "Heading 7"]
        last = get(path + "&page=2001-0")
        assert last["fragments"][0]["headingPath"] == [shown_parent, "Heading 2000"] and last["nextPage"] is None
        with closing(sqlite3.connect(database)) as connection:
            count, metadata_bytes, duplicated_titles = connection.execute("""
                SELECT count(*),sum(length(locator)+length(heading_path)),
                       sum(instr(heading_path,'Parent marker')>0 OR instr(locator,'Parent marker')>0)
                FROM material_fragment f JOIN material_fragment_text t USING(project_id,revision_id,fragment_id)
                WHERE f.revision_id=?
                """, (material["revisionId"],)).fetchone()
            assert count == 2002 and duplicated_titles == 0 and metadata_bytes < count * 180
        state["metadata_bytes"] = metadata_bytes
        print(f"PASS title references: {count} fragments, {metadata_bytes} SQLite locator and heading bytes")

    def restarted(port, headers):
        response, payload = request(port, headers, "/v1/imports", {"requestId": "replay-after-restart"} | state["replay"])
        assert response == 202 and payload["data"] == state["receipt"]
        for path, expected in [(state["detail"] + "?scopeVersion=1&fragmentId=f2", state["original"]),
                               (state["scope_path"], state["scope"])]:
            code, payload = request(port, headers, "/v1/" + path)
            assert code == 200 and payload["data"] == expected

    accepted(instance, token, database, exercise=exercise)
    with closing(sqlite3.connect(database)) as connection:
        connection.execute("UPDATE material_fragment_text SET body='CORRUPTED CACHE'")
        # Preserve a previous V2 row layout on the isolated fixture and check the same live response.
        revision = state["a"]["revisionId"]
        trigger, = connection.execute("""
            SELECT sql FROM sqlite_schema WHERE name='material_fragment_immutable'
            """).fetchone()
        connection.execute("DROP TRIGGER material_fragment_immutable")
        connection.execute("""
            UPDATE material_fragment SET locator=? WHERE revision_id=? AND fragment_id='f2'
            """, (json.dumps({"lineStart": 3, "lineEnd": 4, "headingPath": ["A", "定位"]}), revision))
        connection.execute("UPDATE material_fragment_text SET heading_path=? WHERE revision_id=? AND fragment_id='f2'",
                           (json.dumps(["A", "定位"]), revision))
        connection.execute(trigger)
        connection.commit()
    accepted(secrets.token_hex(16), secrets.token_hex(32), database, exercise=restarted, nonempty=True)
    for key, path, source in zip(("a", "b"), sample_paths, samples):
        expected = source.encode("utf-8")
        assert expected == path.read_bytes()
        assert expected == (database.parent / "materials" / (state[key]["revisionId"] + ".md")).read_bytes()
    directory = database.parent / "materials"
    orphan = directory / "dddddddd-dddd-4ddd-8ddd-dddddddddddd.md"
    temporary = directory / "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee.pending"
    orphan.write_bytes(b"unregistered")
    temporary.write_bytes(b"interrupted")
    zipped = [
        ("invalid-copy", "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", b"missing"),
        ("recoverable-copy", "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", b"# Recovery\nresumed"),
    ]
    with closing(sqlite3.connect(database)) as connection:
        for task, revision, content in zipped:
            connection.execute("INSERT INTO material_import_task VALUES(?,?,?,?,?,?,?,'QUEUED',NULL)",
                               (task, state["project"], task, revision, f"{task}.md", len(content),
                                hashlib.sha256(content).hexdigest()))
        connection.commit()
    (directory / (zipped[1][1] + ".md")).write_bytes(zipped[1][2])

    def recovered(port, headers):
        assert not orphan.exists() and not temporary.exists()
        for task, expected in zip(zipped, ("FAILED", "SUCCEEDED")):
            for _ in range(50):
                code, reply = request(port, headers, f"/v1/tasks/{task[0]}?projectId={state['project']}")
                assert code == 200
                if reply["data"]["state"] != "QUEUED":
                    break
                time.sleep(.1)
            assert reply["data"]["state"] == expected, reply
        original = directory / (state["a"]["revisionId"] + ".md")
        saved = original.with_suffix(".saved")
        original.rename(saved)
        original.mkdir()
        try:
            code, data = request(port, headers, "/v1/" + state["detail"] + "?scopeVersion=1&fragmentId=f2")
            assert code == 503 and data["data"] is None
        finally:
            original.rmdir()
            saved.rename(original)

    accepted(secrets.token_hex(16), secrets.token_hex(32), database, exercise=recovered, nonempty=True)
    print("PASS JAR M1-01.1: historical scope, original validation, 10 MB boundaries, pagination, restart recovery")


def jar_probe(run):
    with tempfile.TemporaryDirectory(dir=run) as directory:
        root = Path(directory).resolve()
        database = root / "含空格 工作区" / "knowrift.sqlite3"
        first = secrets.token_hex(16)
        token = secrets.token_hex(32)
        reject(input_frame(first, token, database, major=2), "INVALID_HANDSHAKE")
        reject(b"{" + b"x" * 8192 + b"\n", "INVALID_HANDSHAKE")
        assert not database.exists()
        old = accepted(first, token, database)
        accepted(secrets.token_hex(16), secrets.token_hex(32), database, old)
        with closing(sqlite3.connect(database)) as handle:
            version, = handle.execute("PRAGMA user_version").fetchone()
            count, = handle.execute("SELECT count(*) FROM project").fetchone()
            assert version == 3 and count == 0
            handle.execute("PRAGMA user_version=99")
        reject(input_frame(first, token, database), "DATABASE_UNAVAILABLE")
        with closing(sqlite3.connect(database)) as handle:
            assert handle.execute("PRAGMA user_version").fetchone() == (99,)
        materials_probe(root)
    print("PASS JAR process: malformed handshake, authenticated empty workspace, old credentials, EOF exit, version rejection")


if __name__ == "__main__":
    import sys
    verify_frozen_files()
    verify_initialization_schema()
    jar_probe(Path(sys.argv[1]).resolve())
