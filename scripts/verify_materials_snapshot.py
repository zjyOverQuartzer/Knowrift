"""Capture evidence from an isolated, already-closed desktop workspace."""
from contextlib import closing
import json
from pathlib import Path
import sqlite3
import sys


QUERIES = {
    "userVersion": "PRAGMA user_version",
    "projects": "SELECT * FROM project",
    "scope": "SELECT * FROM material_project_scope ORDER BY scope_version",
    "currentScope": "SELECT * FROM material_project_scope_current",
    "selection": "SELECT * FROM material_project_scope_member ORDER BY ordinal",
    "tasks": """SELECT task_id,project_id,revision_id,display_name,byte_count,source_hash,state,reason
                FROM material_import_task ORDER BY rowid""",
    "fragments": """SELECT revision_id,fragment_id,heading_path,line_start,line_end,body
                    FROM material_fragment_text ORDER BY revision_id,ordinal""",
    "graphScope": "SELECT * FROM graph_scope",
    "graphHead": "SELECT * FROM graph_head",
}


def capture(database, output):
    with closing(sqlite3.connect(database.resolve().as_uri() + "?mode=ro", uri=True)) as connection:
        connection.row_factory = sqlite3.Row
        data = {key: [dict(row) for row in connection.execute(query)] for key, query in QUERIES.items()}
    assert len(data["projects"]) == 1 and data["userVersion"] == [{"user_version": 2}]
    assert data["currentScope"][0]["scope_version"] == 1 and len(data["selection"]) == 1
    assert data["selection"][0]["revision_id"] == data["tasks"][0]["revision_id"]
    current_ref = next(row["scope_ref"] for row in data["scope"]
                       if row["scope_version"] == data["currentScope"][0]["scope_version"])
    if data["graphScope"]:
        assert {row["gid"] for row in data["graphScope"]} == {current_ref}
        assert {row["revision_id"] for row in data["graphScope"]} == {data["selection"][0]["revision_id"]}
        assert [row["gid"] for row in data["graphHead"]] == [current_ref]
    assert [task["state"] for task in data["tasks"]] == ["SUCCEEDED", "PARTIAL"]
    output.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    capture(*(Path(argument) for argument in sys.argv[1:]))
