"""Check the final SQLite state of the isolated two-question desktop run."""

from contextlib import closing
import json
from pathlib import Path
import sqlite3
import sys


def verify(database, save_history=False, local_feedback=False, hints=False):
    with closing(sqlite3.connect(database.resolve().as_uri() + "?mode=ro", uri=True)) as db:
        db.row_factory = sqlite3.Row
        counts = {
            table: db.execute(f"SELECT count(*) FROM {table}").fetchone()[0]
            for table in ("answer", "answer_receipt", "attempt", "retry_receipt",
                          "evaluation", "adoption", "advancement")
        }
        expected = dict(answer=2, answer_receipt=2, attempt=3, retry_receipt=1,
                        evaluation=2, adoption=2, advancement=2)
        if local_feedback:
            expected.update(answer=4, answer_receipt=4, attempt=5, evaluation=4, adoption=4, advancement=4)
        if counts != expected:
            raise ValueError(f"Unexpected desktop record counts: {counts}")
        rows = db.execute("""SELECT a.sid, a.did, a.qid, a.aid, a.duration_ms,
                                    initial.tid AS initial_tid, initial.state AS initial_state,
                                    retry.tid AS retry_tid, retry.previous_tid, retry.state AS retry_state,
                                    adopted.eid, adopted.tid AS evaluation_tid, current.did AS adopted_draft,
                                    step.eid AS advancement_eid, step.next_qid, step.decision,
                                    (SELECT count(*) FROM finding f
                                       WHERE f.sid=adopted.sid AND f.eid=adopted.eid) AS findings,
                                    (SELECT count(*) FROM answer_evidence e
                                       WHERE e.sid=adopted.sid AND e.eid=adopted.eid AND e.aid=a.aid
                                         AND e.independent=CASE WHEN ? AND retry.tid IS NOT NULL THEN 0 ELSE 1 END
                                         AND e.quote=substr(a.confirmed_text,e.start_offset+1,e.end_offset-e.start_offset))
                                       AS verified_answer_quotes
                             FROM answer a
                             JOIN answer_receipt receipt USING(sid, did, aid)
                             JOIN attempt initial ON initial.sid=a.sid AND initial.tid=receipt.initial_tid
                             JOIN advancement step ON step.sid=a.sid AND step.qid=a.qid AND step.aid=a.aid
                             JOIN adoption current ON current.sid=a.sid AND current.aid=a.aid AND current.eid=step.eid
                             JOIN evaluation adopted ON adopted.sid=a.sid AND adopted.eid=current.eid
                             LEFT JOIN retry_receipt rr ON rr.sid=a.sid AND rr.did=current.did AND rr.aid=a.aid
                             LEFT JOIN attempt retry ON retry.sid=rr.sid AND retry.tid=rr.tid
                             ORDER BY step.rowid""", (hints,)).fetchall()
        if len(rows) != (4 if local_feedback else 2):
            raise ValueError("Each answer must have a matching receipt, adoption and advancement")
        rows = [dict(row) for row in rows]
        first, second = rows[0], rows[-1]
        if local_feedback and ([row["decision"] for row in rows] != ["FOLLOW_UP", "PASSED", "FOLLOW_UP", "PASSED"] or any(a["next_qid"] != b["qid"] for a, b in zip(rows, rows[1:]))):
            raise ValueError("Expected two follow-ups and two passed advances in order")
        if (not local_feedback and (first["sid"], first["adopted_draft"], first["next_qid"]) != (second["sid"], second["did"], second["qid"])) \
                or first["qid"] == second["qid"] or second["next_qid"] is not None:
            raise ValueError("The first advancement must lead to the second question and stop there")
        if (first["initial_state"] not in ("FAILED", "TIMED_OUT", "CANCELLED")
                or first["previous_tid"] != first["initial_tid"]
                or first["retry_state"] != "COMPLETED"
                or first["evaluation_tid"] != first["retry_tid"]
                or second["retry_tid"] is not None
                or second["initial_state"] != "COMPLETED"
                or second["evaluation_tid"] != second["initial_tid"]):
            raise ValueError("The evaluation and retry must refer to the originally accepted answers")
        if any(row["eid"] != row["advancement_eid"] or row["findings"] < 1
               or row["verified_answer_quotes"] < 1 for row in rows):
            raise ValueError("Each advancement must use the corresponding adopted evaluation with a verified quote")
        draft = db.execute("""SELECT cv, cp, elapsed_ms, state,
                                    json_extract(position_json, '$.presentation.phase') AS phase
                             FROM draft WHERE sid=? AND did=?""",
                           (second["sid"], second["did"])).fetchone()
        if draft["phase"] != "ENDED":
            raise ValueError("The session did not reach its final phase")
        if db.execute("PRAGMA foreign_key_check").fetchone() is not None:
            raise ValueError("The desktop run left invalid SQLite references")
        report = {"state": "PASS", "counts": counts, "draft": dict(draft), "answers": rows}
        if hints:
            states = [row[0] for row in db.execute("""SELECT json_extract(payload_json,'$.state')
                        FROM interaction WHERE kind='HINT_DELIVERY' ORDER BY seq""")]
            assert states == ["UNRESOLVED", "SHOWN"], states
            report["hintDelivery"] = states
        if save_history:
            points = [dict(row) for row in db.execute("""
                SELECT p.save_id, p.did, p.finished, d.base_save_id, d.state,
                       (SELECT count(*) FROM summary_task t WHERE t.sid=p.sid AND t.save_id=p.save_id) AS summaries,
                       (SELECT count(*) FROM op_receipt r WHERE r.sid=p.sid AND r.result_save_id=p.save_id AND r.kind='SAVE') AS receipts
                FROM savepoint_record p JOIN draft d USING (sid, did)
                WHERE p.sid=? ORDER BY p.finished
                """, (first["sid"],))]
            if len(points) != 2 or any(p["state"] != "SAVED" or p["summaries"] != 1 or p["receipts"] != 1 for p in points):
                raise ValueError(f"Expected two saved drafts with one summary task and close receipt each: {points}")
            base, final = points
            if not (base["did"] == first["did"] != second["did"] == final["did"]
                    and base["finished"] == 0 and final["finished"] == 1
                    and final["base_save_id"] == base["save_id"]):
                raise ValueError(f"The final savepoint did not continue the incomplete one: {points}")
            head = db.execute("SELECT head_save_id FROM session WHERE sid=?", (first["sid"],)).fetchone()[0]
            if head != final["save_id"]:
                raise ValueError("The final savepoint did not become the session head")
            report["savepoints"] = points
        return report


def read_counts(database):
    with closing(sqlite3.connect(database.resolve().as_uri() + "?mode=ro", uri=True)) as db:
        return {"counts": {
            table: db.execute(f"SELECT count(*) FROM {table}").fetchone()[0]
            for table in ("answer", "answer_receipt", "attempt", "retry_receipt",
                          "evaluation", "adoption", "advancement", "savepoint_record", "op_receipt")
        }}


if __name__ == "__main__":
    args = sys.argv[1:]
    save_history = "--save-history" in args
    local_feedback = "--local-feedback" in args
    hints = "--hints" in args
    args = [arg for arg in args if arg not in ("--save-history", "--local-feedback", "--hints")]
    if len(args) == 2 and args[0] == "counts":
        report = json.dumps(read_counts(Path(args[1])), ensure_ascii=False) + "\n"
    elif len(args) in (1, 2):
        report = json.dumps(verify(Path(args[0]), save_history, local_feedback, hints), ensure_ascii=False, indent=2) + "\n"
    else:
        sys.exit("usage: verify_evaluation_snapshot.py <database> [<report.json>] [--save-history] | counts <database>")
    if len(args) == 2 and args[0] != "counts":
        Path(args[1]).write_text(report, encoding="utf-8")
    sys.stdout.write(report)
