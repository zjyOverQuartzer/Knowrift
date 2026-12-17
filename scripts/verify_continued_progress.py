"""Run the two-question continuation through the packaged Java host pipe, without a GUI."""
import ctypes
import json
from pathlib import Path
import sqlite3
import sys
from urllib.parse import urlencode

from verify_evaluation_save_order import core, snapshot, submit, wait_for


def verify_changed_source(build, workspace):
    """Corrupt only the newly imported test copy after acceptance, before publication."""
    database = workspace / "knowrift.sqlite3"
    with core(build, workspace) as (call, instance, token):
        pause = workspace / "evaluation-publication-pause"
        pause.touch(exist_ok=False)
        submit(call, workspace, instance, token)
        wait_for(lambda: snapshot(database), lambda value: value["event"][0] == "RUNNING", "accepted")
        material, = (workspace / "materials").glob("*.md")
        data = material.read_bytes()
        material.write_bytes(data.replace("独立".encode(), "共享".encode()))
        assert material.read_bytes() != data
        pause.unlink()
        result = wait_for(lambda: snapshot(database), lambda value: value["attempt"][0] == "FAILED",
                          "changed source rejected")
        assert result["attempt"][1] == "SOURCE_UNAVAILABLE", result
        assert result["counts"]["answer"] == 1
        assert all(result["counts"][table] == 0 for table in ("evaluation", "adoption", "advancement"))
        return result


def verify(build, workspace, first_text="进程各有独立的地址空间。", answer="同一进程内的线程共享地址空间。",
           expected=("COVERED", "COVERED"), follow_answers=None, hint_state=None):
    outcomes = {"COVERED": ("PASSED", "要点已覆盖"), "INCOMPLETE": ("NEEDS_REVIEW", "回答不完整"),
                "INCORRECT": ("NEEDS_REVIEW", "存在关键错误"), "UNCERTAIN": ("UNCONFIRMED", "无法可靠判断")}
    with core(build, workspace, with_host=True) as (call, instance, token, host):
        (workspace / "evaluate-fail-once").touch()
        first = submit(call, workspace, instance, token, first_text, hint_state)
        sid = first["sessionId"]
        path = f"sessions/{sid}"
        db = sqlite3.connect((workspace / "knowrift.sqlite3").as_uri() + "?mode=ro", uri=True)
        project = db.execute("SELECT project_id FROM session WHERE sid=?", (sid,)).fetchone()[0]

        def position():
            cv, cp, raw = db.execute("SELECT cv,cp,position_json FROM draft WHERE state='ACTIVE'").fetchone()
            return cv, cp, json.loads(raw)

        def save(draft, base, key):
            return call(path + "/close", projectId=project, draftId=draft, expectedContentVersion=position()[0],
                        operation="SAVE", baseSavepointId=base, idempotencyKey=key)["savepointId"]

        decisions = []

        def progress(key, decision):
            cv, _, current = wait_for(position, lambda p: p[2].get("adoptedEvaluationId"), key)
            _, _, visible = current_view()
            assert visible["willFollowUp"] == (decision == "FOLLOW_UP"), visible
            if decision == "FOLLOW_UP":
                finding = visible["feedback"]["findings"][0]
                assert "sourceQuote" not in finding and "title" not in finding
            command = dict(action="progress", projectId=project, sessionId=sid, draftId=draft,
                           expectedContentVersion=cv, answerId=current["answerId"],
                           questionId=current["questionId"], idempotencyKey=key)
            result = host(**command)
            assert "nextQuestionId" in result and host(**command) == result, result
            assert result["decision"] == decision, result
            decisions.append(decision)
            return result["nextQuestionId"]

        wait_for(lambda: db.execute("SELECT state FROM attempt").fetchone()[0],
                 lambda state: state == "FAILED", "first fixture failure")
        base = save(first["draftId"], None, "save-first")
        draft = call(path + "/continuations", 201, projectId=project, baseSavepointId=base,
                     idempotencyKey="continue")["draftId"]
        cv, cp, current = position()
        resumed = call(path + "/visible?" + urlencode(dict(
            projectId=project, draftId=draft, presentationId=current["presentation"]["presentationId"],
            contentVersion=cv, checkpointVersion=cp)))
        assert resumed["input"]["kind"] == "ACCEPTED" and resumed["input"]["text"] == first_text
        retry = host(action="retry", projectId=project, sessionId=sid, draftId=draft, expectedContentVersion=0,
                     answerId=first["answerId"], previousAttemptId=first["initialAttemptId"], idempotencyKey="retry")
        assert retry.get("attemptId"), retry
        clock = ctypes.windll.kernel32.GetTickCount64
        clock.restype = ctypes.c_uint64
        submitted = [first_text]
        initial_save = base
        follow_answers = follow_answers or ([], [])

        def current_view():
            cv, cp, current = position()
            identity = dict(projectId=project, draftId=draft,
                            presentationId=current["presentation"]["presentationId"])
            view = call(path + "/visible?" + urlencode(dict(**identity, contentVersion=cv, checkpointVersion=cp)))
            return cv, identity, view

        def answer_question(qid, text, key, follow_index=None):
            cv, identity, view = current_view()
            assert qid and qid == view["visibleQuestionId"], view
            assert view["input"]["kind"] != "ACCEPTED", view
            if follow_index is not None:
                assert view["followUpIndex"] == follow_index, view
            identity["expectedContentVersion"] = cv
            call(path + "/presentations", 201, **identity, sessionId=sid, event="TEXT_VISIBLE",
                 visibleQuestionId=qid, occurredAtTickMs=clock(), idempotencyKey="display-" + key)
            segment = view["input"]["segmentId"]
            edit = call(path + "/inputs", 201, **identity, visibleQuestionId=qid, action="EDIT_TEXT",
                        expectedInputVersion=0, segmentId=segment, idempotencyKey="edit-" + key, text=text)
            now = clock()
            call(path + "/answers", 201, **identity, idempotencyKey="answer-" + key, questionId=qid,
                 questionSnapshotVersion=view["visibleSnapshotVersion"], inputMode="TEXT", segmentId=segment,
                 inputVersion=edit["inputVersion"], confirmedText=text, answerDurationMs=0,
                 submittedAtTickMs=now, deadlineTickMs=now + 60000)
            submitted.append(text)
            return view

        for index in range(2):
            if index == 1:
                assert next_qid and "线程" in current_view()[2]["questionText"]
                answer_question(next_qid, answer, "second")
            previous_qid = position()[2]["questionId"]
            replies = follow_answers[index]
            decision = "FOLLOW_UP" if replies else outcomes[expected[index]][0]
            next_qid = progress("progress-%s-0" % index, decision)
            for follow_index, reply in enumerate(replies, 1):
                assert next_qid and next_qid != previous_qid
                if index == 0 and follow_index == 1:
                    follow_save = save(draft, base, "save-follow-up")
                    draft = call(path + "/continuations", 201, projectId=project, baseSavepointId=follow_save,
                                 idempotencyKey="continue-follow-up")["draftId"]
                    base = follow_save
                answer_question(next_qid, reply, "follow-%s-%s" % (index, follow_index), follow_index)
                previous_qid = next_qid
                decision = ("FOLLOW_UP" if follow_index < len(replies) else
                            "PASSED" if reply in ("进程各有独立的地址空间。", "同一进程内的线程共享地址空间。")
                            else "NEEDS_REVIEW")
                next_qid = progress("progress-%s-%s" % (index, follow_index), decision)
        assert next_qid is None and position()[2]["presentation"]["phase"] == "ENDED"
        final = save(draft, base, "save-final")
        endpoint = path + f"/savepoints/{final}?projectId={project}"
        saved = wait_for(lambda: call(endpoint), lambda point: point["summaryVersion"] == 1, "final Markdown")
        answers = [question["confirmedText"] for question in saved["questions"]]
        assert saved["finished"] and answers == submitted, saved
        quotes = ["进程拥有独立的地址空间。", "同一进程的线程共享地址空间。"]
        originals = [saved["questions"][0], saved["questions"][1 + len(follow_answers[0])]]
        for question, quote, status in zip(originals, quotes, expected, strict=True):
            findings = question["feedback"]["findings"]
            assert len(findings) == 1 and findings[0]["status"] == status, findings
            assert outcomes[status][1] in saved["summaryMarkdown"]
            assert findings[0]["detail"] in saved["summaryMarkdown"]
            assert findings[0]["sourceQuote"] == quote
            assert findings[0]["answerQuote"] == question["confirmedText"]
        if hint_state is not None:
            assistance = {"GENERATED": "INDEPENDENT", "UNRESOLVED": "UNRESOLVED",
                          "SHOWN": "ASSISTED"}[hint_state]
            assert originals[0]["feedback"]["findings"][0]["assistance"] == assistance
            if follow_answers[0]:
                assert saved["questions"][1]["feedback"]["findings"][0]["assistance"] == "INDEPENDENT"
            events = db.execute("SELECT payload_json FROM interaction WHERE kind='HINT_DELIVERY' ORDER BY seq").fetchall()
            states = {"GENERATED": [], "UNRESOLVED": ["UNRESOLVED"], "SHOWN": ["UNRESOLVED", "SHOWN"]}
            assert [json.loads(row[0])["state"] for row in events] == states[hint_state]
            assert {"GENERATED":"独立作答","SHOWN":"辅助作答","UNRESOLVED":"展示状态待核对"}[hint_state] in saved["summaryMarkdown"]
            flags = db.execute("""SELECT f.independent,e.independent FROM finding f JOIN answer_evidence e
                                  USING(sid,eid,point_id) ORDER BY f.rowid""").fetchall()
            assert flags == [(1,1) if hint_state == "GENERATED" else (0,0)] + [(1,1)] * (len(submitted)-1), flags
        records = db.execute("""SELECT a.decision,a.qid,q.ordinal,p.mastery,p.followups FROM advancement a
                                JOIN question q USING(sid,item_id,qid)
                                JOIN progress p ON p.sid=a.sid AND p.did=a.did AND p.item_id=a.item_id
                                ORDER BY a.rowid""").fetchall()
        assert [r[0] for r in records] == decisions, records
        assert [r[1] for r in records] == [q["questionId"] for q in saved["questions"]]
        assert [r[2] for r in records] == [q["followUpIndex"] for q in saved["questions"]]
        final_records = [r for r in records if r[0] != "FOLLOW_UP"]
        assert len(final_records) == 2
        for record, replies in zip(final_records, follow_answers, strict=True):
            assert record[0] == record[3] and record[2] == record[4] == len(replies), record
        original = call(path + f"/savepoints/{initial_save}?projectId={project}")
        assert [q["confirmedText"] for q in original["questions"]] == [first_text, None]
        assert not original["questions"][0].get("feedback")
        assert all(text in saved["summaryMarkdown"] for text in answers)
        edited = saved["summaryMarkdown"] + "\n回看记录 KN-723"
        call(path + "/summary-actions", 202, projectId=project, savepointId=final, expectedSummaryVersion=1,
             action="EDIT", markdown=edited, idempotencyKey="edit-summary")
        assert call(endpoint)["summaryMarkdown"] == edited
        assert db.execute("SELECT count(*) FROM advancement").fetchone()[0] == len(decisions)
        db.close()
        return dict(state="PASS", firstSave=initial_save, finalSave=final, answers=answers, advances=len(decisions),
                    editedVersion=2, decisions=decisions, judgements=expected,
                    mastery=[r[3] for r in final_records], followUps=[r[4] for r in final_records])


if __name__ == "__main__":
    build, workspace = (Path(arg).resolve() for arg in sys.argv[1:])
    result = verify(build, workspace)
    result["feedback"] = verify(build, workspace / "feedback", "进程有地址空间。", "同一进程内的线程各有独立的地址空间。",
                                ("INCOMPLETE", "INCORRECT"),
                                (["进程各有独立的地址空间。"], ["同一进程内的线程共享地址空间。"]))
    result["exhausted"] = verify(build, workspace / "exhausted", "进程有地址空间。",
                                 "同一进程内的线程各有独立的地址空间。", ("INCOMPLETE", "INCORRECT"),
                                 (["进程有地址空间。", "进程有地址空间。"],
                                  ["同一进程内的线程各有独立的地址空间。", "同一进程内的线程各有独立的地址空间。"]))
    result["dontKnow"] = verify(build, workspace / "dont-know", "不会", "不会", ("INCOMPLETE", "INCOMPLETE"))
    result["uncertain"] = verify(build, workspace / "uncertain", "进程各有独立的地址空间，但不同进程共享同一个地址空间。",
                                 "🔍 需要更多信息。", ("UNCERTAIN", "UNCERTAIN"))
    result["changedSource"] = verify_changed_source(build, workspace / "changed-source")
    result["hintGenerated"] = verify(build, workspace / "hint-generated", hint_state="GENERATED")
    for state in ("UNRESOLVED", "SHOWN"):
        result["hint" + state.title()] = verify(
            build, workspace / ("hint-" + state.lower()), hint_state=state,
            follow_answers=(["进程各有独立的地址空间。"], []))
    report = json.dumps(result, ensure_ascii=False, indent=2)
    (workspace / "continued-progress.json").write_text(report + "\n", encoding="utf-8")
    print(report)
