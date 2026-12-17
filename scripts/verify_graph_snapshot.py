"""Capture graph revisions, nodes, edges and scope ordering from a closed workspace."""
from contextlib import closing
import json
from pathlib import Path
import sqlite3
import sys


def rows(connection, query, *args):
    return [dict(row) for row in connection.execute(query, args)]


def capture(database, output):
    with closing(sqlite3.connect(database.resolve().as_uri() + "?mode=ro", uri=True)) as connection:
        connection.row_factory = sqlite3.Row
        current = connection.execute(
            "SELECT scope_version FROM material_project_scope_current").fetchone()["scope_version"]
        scopes = rows(connection, "SELECT scope_version,scope_ref FROM material_project_scope ORDER BY scope_version")
        head = connection.execute("SELECT gid FROM graph_head").fetchone()
        gid = head["gid"] if head else None
        members = {}
        for scope in scopes:
            members[str(scope["scope_version"])] = [
                row["revision_id"] for row in rows(
                    connection,
                    "SELECT revision_id FROM material_project_scope_member WHERE scope_version=? ORDER BY ordinal",
                    scope["scope_version"])]
        data = {
            "current": current,
            "scopes": scopes,
            "members": members,
            "head": gid,
            "revisions": rows(connection,
                              "SELECT gid,parent_gid,editor,reason,sealed FROM graph_revision ORDER BY rowid"),
            "nodes": rows(connection,
                          "SELECT gid,node_id,label,importance,origin FROM knowledge_node ORDER BY rowid"),
            "edges": rows(
                connection,
                "SELECT e.gid,e.src,e.dst,e.status,e.origin,"
                "(SELECT v.rationale FROM edge_evidence v WHERE v.project_id=e.project_id"
                " AND v.gid=e.gid AND v.edge_id=e.edge_id ORDER BY v.rowid LIMIT 1) AS rationale"
                " FROM knowledge_edge e ORDER BY e.rowid"),
        }
        if gid:
            data["latestNodes"] = rows(connection,
                                       "SELECT node_id,label,importance,origin FROM knowledge_node WHERE gid=? ORDER BY rowid", gid)
            data["latestEdges"] = rows(
                connection,
                "SELECT e.src,e.dst,e.status,e.origin,"
                "(SELECT v.rationale FROM edge_evidence v WHERE v.project_id=e.project_id"
                " AND v.gid=e.gid AND v.edge_id=e.edge_id ORDER BY v.rowid LIMIT 1) AS rationale"
                " FROM knowledge_edge e WHERE e.gid=? ORDER BY e.rowid", gid)
        output.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    capture(*(Path(argument) for argument in sys.argv[1:]))
