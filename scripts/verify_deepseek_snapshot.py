"""Local test setup and evidence checks. Never prints credential material."""
import json
import os
from pathlib import Path
import re
import shutil
import sqlite3
import sys


def read_only(path):
    return sqlite3.connect(path.resolve().as_uri() + "?mode=ro", uri=True)


def seed(workspace):
    original = Path(os.environ["LOCALAPPDATA"]) / "KnowriftDemo/m1-local-fixture"
    with read_only(original / "knowrift.sqlite3") as source:
        config = source.execute(
            "SELECT provider, endpoint, model_name, credential_ref "
            "FROM service_config_version WHERE service_id='dialogue' AND active=1"
        ).fetchone()
    if not config or config[:3] != ("DeepSeek", "https://api.deepseek.com", "deepseek-flash"):
        raise SystemExit("Active DeepSeek Flash configuration required")
    if not config[3] or not re.fullmatch(r"[0-9a-f]{32}", config[3]):
        raise SystemExit("Active key unavailable")
    credentials = workspace / "credentials/dialogue"
    credentials.mkdir(parents=True)
    name = config[3] + ".dpapi"
    shutil.copyfile(original / "credentials/dialogue" / name, credentials / name)
    db_dir = Path(__file__).resolve().parents[1] / "backend/src/main/resources/db"
    with sqlite3.connect(workspace / "knowrift.sqlite3") as db:
        for migration in ("V1__workspace.sql", "V2__workspace_materials.sql"):
            db.executescript((db_dir / migration).read_text(encoding="utf-8"))
        db.execute("PRAGMA application_id=0x4b4e5246")
        db.execute("PRAGMA user_version=2")
        db.execute("INSERT INTO service_config_version VALUES('dialogue',1,?,?,?,?,1,1)", config)


def verify(workspace, sample, expected):
    source = sample.read_text(encoding="utf-8")
    with read_only(workspace / "knowrift.sqlite3") as db:
        main, retest = db.execute("""
            SELECT sum(i.retest_of IS NULL),sum(i.retest_of IS NOT NULL)
             FROM question q JOIN check_item i USING(sid,item_id) WHERE q.ordinal=0
        """).fetchone()
        answers = db.execute("SELECT confirmed_text FROM answer ORDER BY rowid").fetchall()
        quotes = [json.loads(row[0]) for row in db.execute("SELECT source_snapshot FROM citation ORDER BY rowid")]
        verdicts = [row[0] for row in db.execute("SELECT conclusion FROM evaluation ORDER BY rowid")]
        details = [json.loads(row[0]) for row in db.execute(
            "SELECT response_json FROM material_command_receipt WHERE operation IN "
            "('practice.result','practice.retestResult') ORDER BY rowid"
        )]
        prompts = [row[0] for row in db.execute("SELECT prompt FROM question ORDER BY rowid")]
    assert main == min(expected, 2) and retest == (expected == 3), (main, retest)
    assert len(answers) == len(quotes) == len(verdicts) == len(details) == expected
    if expected == 3:
        assert prompts[-1] not in prompts[:-1], "Retest repeats an existing question verbatim"
    for (answer,), snapshot, detail in zip(answers, quotes, details):
        quote = snapshot["quote"]
        assert quote.strip() and quote in source
        assert snapshot["revisionId"] and snapshot["fragmentId"] and snapshot["end"] > snapshot["start"]
        assert detail["answer"] == answer
        assert detail["status"] == "SUPPORTED", detail["status"]
    print(json.dumps({"primary": main, "retest": retest, "verifiedCitations": len(quotes),
                      "verdicts": verdicts, "questions": prompts,
                      "sourceQuotes": [snapshot["quote"] for snapshot in quotes]}, ensure_ascii=True))


def verify_question(workspace, sample, ordinal):
    source = sample.read_text(encoding="utf-8")
    with read_only(workspace / "knowrift.sqlite3") as db:
        rows = db.execute("SELECT response_json FROM material_command_receipt "
                          "WHERE operation='practice.question' ORDER BY rowid").fetchall()
    assert len(rows) == ordinal
    question = json.loads(rows[-1][0])
    evidence = question["evidence"]
    concept, rule = ("栈", "后进先出") if ordinal == 1 else ("队列", "先进先出")
    assert question["semantic"] and question["answerBasis"]
    assert concept in question["prompt"] and not re.search("标题|文件名|文档名", question["prompt"])
    assert rule in evidence["quote"] and evidence["quote"] in source
    print(json.dumps({"question": question["prompt"], "bodyEvidence": evidence["quote"]}, ensure_ascii=True))


def verify_jdbc(workspace, sample, answer=None):
    with read_only(workspace / "knowrift.sqlite3") as db:
        rows = db.execute("SELECT response_json FROM material_command_receipt "
                          "WHERE operation='practice.question' ORDER BY rowid").fetchall()
        assert len(rows) == 1
        question = json.loads(rows[0][0])
        source = sample.read_text(encoding="utf-8")
        normalize = lambda value: value.replace("\r\n", "\n")
        quote = normalize(question["evidence"]["quote"])
        assert question["semantic"] and question["answerBasis"]
        assert quote in source and len(quote.strip()) > 12
        assert "连接" in question["prompt"] and not re.search("标题|文件名|文档名", question["prompt"])
        result = {"question": question["prompt"], "bodyEvidence": quote}
        if answer is not None:
            saved, = db.execute("SELECT confirmed_text FROM answer").fetchone()
            finding, = db.execute("SELECT response_json FROM material_command_receipt WHERE operation='practice.result'").fetchone()
            citation, = db.execute("SELECT source_snapshot FROM citation").fetchone()
            cited = json.loads(citation)
            detail = json.loads(finding)
            assert saved == detail["answer"] == answer
            assert normalize(cited["quote"]) in source and normalize(cited["quote"]).strip()
            assert cited["revisionId"] and cited["fragmentId"] and cited["end"] > cited["start"]
            result.update(status=detail["status"], feedback=detail["detail"], sourceQuote=normalize(cited["quote"]))
    print(json.dumps(result, ensure_ascii=True))


if __name__ == "__main__":
    mode, workspace, *args = sys.argv[1:]
    if mode == "seed":
        seed(Path(workspace))
    elif mode == "verify":
        verify(Path(workspace), Path(args[0]), int(args[1]))
    elif mode == "question":
        verify_question(Path(workspace), Path(args[0]), int(args[1]))
    elif mode in {"jdbc-question", "jdbc-evaluation"}:
        verify_jdbc(Path(workspace), Path(args[0]), args[1] if mode == "jdbc-evaluation" else None)
    else:
        raise SystemExit("Unknown mode")
