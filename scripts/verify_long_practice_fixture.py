"""Build and verify an offline-only fixture alongside a byte-identical production EXE."""

from contextlib import closing
import json
from pathlib import Path
import shutil
import sqlite3
import subprocess
import sys
from tempfile import TemporaryDirectory
from zipfile import ZipFile

MARKER = "META-INF/knowrift-offline-practice"
SOURCE = Path(__file__).resolve().parent
REF = "ead1" * 8


def build(production, target):
    target.mkdir()
    for name in ("knowrift.exe", "dev-java.txt"):
        shutil.copyfile(production / name, target / name)
    javac = Path((target / "dev-java.txt").read_text(encoding="utf-8-sig").strip()).with_name("javac.exe")
    with TemporaryDirectory() as tmp, ZipFile(production / "knowrift-core.jar") as original:
        scratch = Path(tmp)
        libs = [Path(original.extract(n, scratch)) for n in original.namelist()
                if n.startswith("BOOT-INF/lib/jackson") and n.endswith(".jar")]
        import os
        subprocess.run([javac, "-encoding", "UTF-8", "-cp", os.pathsep.join(map(str, libs)),
                        "-d", scratch, SOURCE / "fixtures/DeepSeekFlash.java"], check=True)
        class_prefix = "BOOT-INF/classes/app/knowrift/adapter/agent/springai/DeepSeekFlash"
        with ZipFile(target / "knowrift-core.jar", "w") as jar:
            for item in original.infolist():
                if not item.filename.startswith(class_prefix):
                    jar.writestr(item, original.read(item))
            for cls in scratch.rglob("DeepSeekFlash*.class"):
                jar.write(cls, "BOOT-INF/classes/" + cls.relative_to(scratch).as_posix())
            jar.writestr(MARKER, "Offline fixture. No network sender. Never distribute.")


def seed(target, workspace, sample):
    with ZipFile(target / "knowrift-core.jar") as jar:
        assert MARKER in jar.namelist(), "Refusing to test with a real sender"
    workspace.mkdir()
    db_dir = SOURCE.parent / "backend/src/main/resources/db"
    with closing(sqlite3.connect(workspace / "knowrift.sqlite3")) as db, db:
        for migration in ("V1__workspace.sql", "V2__workspace_materials.sql"):
            db.executescript((db_dir / migration).read_text(encoding="utf-8"))
        db.execute("PRAGMA application_id=0x4b4e5246")
        db.execute("PRAGMA user_version=2")
        db.execute("INSERT INTO service_config_version VALUES('dialogue',1,'DeepSeek','https://api.deepseek.com','deepseek-flash',?,1,1)", (REF,))
    text = "# 栈与队列合成练习\n\n- 栈顺序：栈按后进先出的顺序取出元素。\n"
    for group in range(1, 11):
        text += f"\n## 队列操作 {group}\n\n"
        for item in range(1, 6):
            tag = f"{group:02d}-{item:02d}"
            text += f"- 队列规则 {tag}：普通队列按先进先出的顺序取出元素，先进入的元素先离开。\n"
    sample.write_text(text, encoding="utf-8", newline="\n")


def verify(workspace, sample, planned_segments, completed, generated):
    text = sample.read_text(encoding="utf-8")
    with closing(sqlite3.connect((workspace / "knowrift.sqlite3").resolve().as_uri() + "?mode=ro", uri=True)) as db:
        points = [point for raw, in db.execute("SELECT response_json FROM material_command_receipt WHERE operation='practice.points' ORDER BY rowid")
                  for point in [json.loads(raw)["points"]]]
        answers = db.execute("SELECT confirmed_text FROM answer ORDER BY rowid").fetchall()
        count = db.execute("SELECT count(*) FROM question").fetchone()[0]
        assert (len(points), len(answers), count) == (planned_segments, completed, generated), (points, answers, count)
        assert db.execute("SELECT count(*) FROM session").fetchone() == (1,)
        for batch in points:
            for point in batch:
                assert text[point["start"]:point["end"]] == point["quote"], point
        assert db.execute("PRAGMA foreign_key_check").fetchone() is None
    print(json.dumps({"verifiedBatches":len(points),"knowledgePoints":sum(map(len,points)), "evaluated":completed,
                      "generated": count,"materialCharacters":len(text)}))


if __name__ == "__main__":
    action, *args = sys.argv[1:]
    if action == "build":
        build(*map(Path,args))
    elif action == "seed":
        seed(*map(Path,args))
    elif action == "verify":
        verify(Path(args[0]),Path(args[1]),*map(int,args[2:]))
    else:
        raise SystemExit("Invalid action")
