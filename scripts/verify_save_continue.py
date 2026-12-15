"""Verify save ordering and continuation through the packaged core."""

import ctypes
import json
from pathlib import Path
import sqlite3
import sys
from urllib.parse import urlencode

from verify_evaluation_save_order import core, snapshot, submit, wait_for


def transaction_order(build, workspace, save_first, verify_summary=False):
    with core(build, workspace) as (call, instance, token):
        pause = workspace / "evaluation-publication-pause"
        pause.touch()
        accepted = submit(call, workspace, instance, token)
        session, draft, answer, attempt = (
            accepted[key] for key in ("sessionId", "draftId", "answerId", "initialAttemptId")
        )
        database = workspace / "knowrift.sqlite3"
        with sqlite3.connect(database) as db:
            project = db.execute("SELECT project_id FROM session WHERE sid=?", (session,)).fetchone()[0]
        path = f"sessions/{session}"
        running = wait_for(lambda: snapshot(database), lambda data: data["attempt"][0] == "RUNNING", "paused publication")
        close = dict(projectId=project, draftId=draft, expectedContentVersion=running["draft"][0],
                     baseSavepointId=None, operation="SAVE", idempotencyKey="save")
        if not save_first:
            pause.unlink()
            published = wait_for(lambda: snapshot(database), lambda data: data["counts"]["adoption"] == 1, "evaluation published")
            call(path + "/close", 409, **close)
            assert snapshot(database)["counts"]["savepoint_record"] == 0
            close.update(expectedContentVersion=published["draft"][0], idempotencyKey="refreshed-save")
        save = call(path + "/close", **close)
        assert call(path + "/close", **close) == save
        savepoint = save["savepointId"]
        lookup = urlencode(dict(projectId=project, draftId=draft, operation="SAVE", idempotencyKey=close["idempotencyKey"]))
        assert call(path + "/operation-receipts?" + lookup) == {"receiptStatus": "ACCEPTED", "result": save}
        endpoint = path + f"/savepoints/{savepoint}?" + urlencode(dict(projectId=project))
        if verify_summary:
            saved_view = wait_for(lambda: call(endpoint), lambda view: view["summaryVersion"] == 1,
                                  "generated summary on the original savepoint")
        else:
            saved_view = call(endpoint)
        assert sum(bool(question["confirmedText"]) for question in saved_view["questions"]) == 1
        if not save_first:
            final = snapshot(database)
            assert final["counts"]["savepoint_record"] == final["counts"]["summary_task"] == final["counts"]["adoption"] == 1
            return {"save": save, "final": final}

        pause.unlink()
        marker = workspace / "evaluation-publication-attempted"
        wait_for(marker.exists, bool, "late publication attempted")
        cancelled = snapshot(database)
        assert cancelled["attempt"][0] == "CANCELLED" and cancelled["counts"]["adoption"] == 0
        resume = dict(projectId=project, baseSavepointId=savepoint, idempotencyKey="resume")
        continued = call(path + "/continuations", 201, **resume)
        assert call(path + "/continuations", **resume) == continued
        assert continued["initialContentVersion"] == continued["initialCheckpointVersion"] == 0
        new_draft = continued["draftId"]
        call(path + "/continuations", 409, **(resume | {"idempotencyKey": "competing-resume"}))
        clock = ctypes.windll.kernel32.GetTickCount64
        clock.restype = ctypes.c_uint64
        now = clock()
        retried = call(f"answers/{answer}/retry", 201, projectId=project, sessionId=session,
                       draftId=new_draft, expectedContentVersion=0, previousAttemptId=attempt,
                       idempotencyKey="resume-retry", submittedAtTickMs=now, deadlineTickMs=now + 60_000)
        wait_for(lambda: snapshot(database), lambda data: data["counts"]["adoption"] == 1, "continuation evaluation published")
        assert call(endpoint) == saved_view
        with sqlite3.connect(database) as db:
            assert db.execute("SELECT did,state FROM attempt WHERE tid=?", (retried["attemptId"],)).fetchone() == (new_draft, "COMPLETED")
            assert db.execute("SELECT count(*) FROM answer").fetchone() == (1,)
            new_cv, new_cp = db.execute("SELECT cv,cp FROM draft WHERE did=?", (new_draft,)).fetchone()
        recover = dict(projectId=project, draftId=new_draft, expectedContentVersion=new_cv,
                       expectedCheckpointVersion=new_cp, baseSavepointId=savepoint, idempotencyKey="restore")
        restored = call(path + "/restore", **recover)
        assert restored["contentVersion"] == new_cv and restored["checkpointVersion"] == new_cp + 1
        assert call(path + "/restore", **recover) == restored
        call(path + "/restore", 409, **(recover | {"idempotencyKey": "competing-restore"}))
        call(path + "/close", projectId=project, draftId=new_draft, expectedContentVersion=new_cv,
             baseSavepointId=savepoint, operation="DISCARD", idempotencyKey="discard")
        assert call(path + "/continuations", **resume) == continued
        assert call(endpoint) == saved_view
        final = snapshot(database)
        assert final["counts"]["savepoint_record"] == final["counts"]["summary_task"] == final["counts"]["answer"] == 1
        with sqlite3.connect(database) as db:
            assert db.execute("SELECT state FROM draft WHERE did=?", (new_draft,)).fetchone() == ("DISCARDED",)
            assert db.execute("SELECT head_save_id FROM session WHERE sid=?", (session,)).fetchone() == (savepoint,)
        return {"save": save, "continued": continued, "retried": retried, "restored": restored, "final": final}


if __name__ == "__main__":
    args = sys.argv[1:]
    verify_summary = bool(args and args[-1] == "--verify-summary")
    if verify_summary:
        args.pop()
    if len(args) != 2:
        sys.exit("usage: verify_save_continue.py <build-directory> <new-evidence-directory> [--verify-summary]")
    build, evidence = (Path(arg).resolve() for arg in args)
    results = {
        "saveFirst": transaction_order(build, evidence / "save-first", True, verify_summary),
        "evaluationFirst": transaction_order(build, evidence / "evaluation-first", False, verify_summary),
    }
    report = json.dumps({"state": "PASS", **results}, ensure_ascii=False, indent=2)
    (evidence / "save-continue.json").write_text(report + "\n", encoding="utf-8")
    print(report)
