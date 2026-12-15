"""Exercise summary failure, retry, file versions, and read-only history in the packaged core."""

from contextlib import closing
import hashlib
import json
from pathlib import Path
import sqlite3
import sys
from urllib.parse import urlencode

from verify_evaluation_save_order import core, snapshot, submit, wait_for


def verify(build, workspace):
    with core(build, workspace) as (call, instance, token):
        database = workspace / "knowrift.sqlite3"
        (workspace / "summary-fail-once").touch()
        accepted = submit(call, workspace, instance, token)
        session, draft = (accepted[key] for key in ("sessionId", "draftId"))
        path = f"sessions/{session}"
        with closing(sqlite3.connect(database)) as db:
            project = db.execute("SELECT project_id FROM session WHERE sid=?", (session,)).fetchone()[0]
            answer = db.execute("SELECT confirmed_text FROM answer WHERE sid=?", (session,)).fetchone()[0]
        evaluated = wait_for(lambda: snapshot(database),
                             lambda state: state["counts"]["adoption"] == 1, "first evaluation")
        close = dict(projectId=project, draftId=draft, expectedContentVersion=evaluated["draft"][0],
                     baseSavepointId=None, operation="SAVE", idempotencyKey="summary-save")
        saved = call(path + "/close", **close)
        point = saved["savepointId"]
        endpoint = path + f"/savepoints/{point}?" + urlencode(dict(projectId=project))

        def task():
            with closing(sqlite3.connect(database)) as db:
                return db.execute("SELECT state,file_ref FROM summary_task WHERE sid=? AND save_id=?",
                                  (session, point)).fetchone()

        wait_for(task, lambda state: state[0] == "FAILED", "fixture summary write failed")
        failed = call(endpoint)
        assert failed["summaryVersion"] == 0 and failed["summaryMarkdown"] is None, failed
        assert call(endpoint) == failed
        assert task()[0] == "FAILED"
        history = call(f"projects/{project}/history")
        assert history["items"][0]["headSavepointId"] == point
        assert history["items"][0]["status"] == "SAVED_INCOMPLETE"
        assert call(path + "/close", **close) == saved
        assert task()[0] == "FAILED"

        command = dict(projectId=project, savepointId=point, expectedSummaryVersion=0)
        retry = dict(**command, action="RETRY", idempotencyKey="summary-retry")
        retried = call(path + "/summary-actions", 202, **retry)
        assert retried["taskId"] == saved["summaryTaskId"]
        assert call(path + "/summary-actions", **retry) == retried
        generated = wait_for(lambda: call(endpoint), lambda view: view["summaryVersion"] == 1,
                             "retry published local Markdown")
        assert answer in generated["summaryMarkdown"]
        assert generated["questions"] == failed["questions"]
        def stored_copy(markdown):
            matches = [file for file in (workspace / "summaries").rglob("*.md")
                       if file.read_bytes() == markdown.encode()]
            assert len(matches) == 1, matches
            return matches[0]

        original_file = stored_copy(generated["summaryMarkdown"])
        original_hash = hashlib.sha256(original_file.read_bytes()).hexdigest()

        markdown = generated["summaryMarkdown"] + "\n核心回归用户编辑 KN-722\n"
        edit = dict(projectId=project, savepointId=point, expectedSummaryVersion=1,
                    action="EDIT", idempotencyKey="summary-edit", markdown=markdown)
        edited = call(path + "/summary-actions", 202, **edit)
        assert call(path + "/summary-actions", **edit) == edited
        call(path + "/summary-actions", 409, **(edit | {"idempotencyKey": "stale-edit"}))
        call(path + "/summary-actions", 409, **(edit | {"markdown": "旧键的新内容"}))
        view = call(endpoint)
        assert view["summaryVersion"] == 2 and view["summaryMarkdown"] == markdown
        assert view["questions"] == failed["questions"]
        assert hashlib.sha256(original_file.read_bytes()).hexdigest() == original_hash
        assert stored_copy(markdown) != original_file
        final = snapshot(database)
        assert final["counts"]["savepoint_record"] == final["counts"]["summary_task"] == 1
        return {"state": "PASS", "savepoint": point, "task": retried["taskId"],
                "versions": [0, 1, 2], "generatedSha256": original_hash,
                "editedSha256": hashlib.sha256(markdown.encode()).hexdigest()}


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit("usage: verify_summary.py <build-directory> <new-evidence-directory>")
    build, evidence = (Path(arg).resolve() for arg in sys.argv[1:])
    report = json.dumps(verify(build, evidence), ensure_ascii=False, indent=2)
    (evidence / "summary-result.json").write_text(report + "\n", encoding="utf-8")
    print(report)
