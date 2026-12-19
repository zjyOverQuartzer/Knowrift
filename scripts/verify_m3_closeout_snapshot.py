"""Record and inject isolated M3 acceptance conditions. Never run against user workspaces."""

from contextlib import closing
import hashlib
import json
from pathlib import Path
import sqlite3
import sys
import uuid

action, directory = sys.argv[1:]
root = Path(directory).resolve()
assert root.name == '隔离工作区' and (root.parent / 'source-a').is_dir()
database = root / 'knowrift.sqlite3'
injection = root.parent / 'index-injection.json'

with closing(sqlite3.connect(database.resolve().as_uri() + ('?mode=rw' if action == 'inject' else '?mode=ro'), uri=True)) as db, db:
    db.row_factory = sqlite3.Row
    db.execute('PRAGMA foreign_keys=ON')
    assert db.execute('PRAGMA foreign_key_check').fetchone() is None
    if action == 'inject':
        db.execute('BEGIN IMMEDIATE')
        row = dict(db.execute("""
            SELECT m.*,s.generation FROM index_slot s JOIN index_manifest m USING(project_id,revision_id,engine,build_id)
            JOIN material_import_task t USING(project_id,revision_id)
            WHERE m.engine='BGE-M3' AND t.display_name='分数与加法.md'
        """).fetchone())
        assert hashlib.sha256((root / 'indexes' / row['file_ref']).read_bytes()).hexdigest() == row['file_hash']
        release, build = uuid.uuid4().hex, str(uuid.uuid4())
        db.execute("""INSERT INTO model_release
            SELECT ?,model_id,model_version,backend,runtime_hash,config_hash,artifact_hash,dim,verified_at
            FROM model_release WHERE release_id=?""", (release,row['release_id']))
        db.execute("""INSERT INTO index_manifest SELECT project_id,revision_id,engine,?,config_hash,
            model_version,dim,fragment_count,file_hash,file_ref,? FROM index_manifest WHERE project_id=? AND build_id=?""",
                   (build,release,row['project_id'],row['build_id']))
        db.execute("UPDATE index_slot SET build_id=?,generation=generation+1 WHERE project_id=? AND revision_id=? AND engine=?",
                   (build,row['project_id'],row['revision_id'],row['engine']))
        expected = dict(originalBuild=row['build_id'], originalRelease=row['release_id'],
                        originalGeneration=row['generation'], incompatibleBuild=build, incompatibleRelease=release,
                        project=row['project_id'], revision=row['revision_id'])
        injection.write_text(json.dumps(expected,indent=2),encoding='utf-8')
        report = expected
    elif action == 'check-index':
        expected = json.loads(injection.read_text(encoding='utf-8'))
        row = db.execute("""SELECT m.build_id,m.release_id,s.generation FROM index_slot s JOIN index_manifest m
              USING(project_id,revision_id,engine,build_id) WHERE s.project_id=? AND s.revision_id=? AND s.engine='BGE-M3'""",
              (expected['project'],expected['revision'])).fetchone()
        assert tuple(row) == (expected['originalBuild'],expected['originalRelease'],expected['originalGeneration']+2), dict(row)
        report = dict(row)
    elif action in ('check-cancel','check-recovery'):
        tasks = [dict(row) for row in db.execute("SELECT revision_id,state,reason,source_hash FROM material_import_task WHERE display_name='D02.pdf' ORDER BY rowid")]
        assert len(tasks) == (1 if action == 'check-cancel' else 2)
        assert (tasks[0]['state'],tasks[0]['reason']) == ('FAILED','IMPORT_CANCELLED'), tasks
        assert db.execute('SELECT count(*) FROM material_fragment WHERE revision_id=?',(tasks[0]['revision_id'],)).fetchone()[0] == 0
        if action == 'check-recovery':
            assert tasks[1]['state'] in ('SUCCEEDED','PARTIAL') and tasks[1]['source_hash']==tasks[0]['source_hash'], tasks
            assert db.execute('SELECT count(*) FROM material_fragment WHERE revision_id=?',(tasks[1]['revision_id'],)).fetchone()[0] > 0
        for row in tasks:
            assert hashlib.sha256((root/'materials'/(row['revision_id']+'.md')).read_bytes()).hexdigest() == row['source_hash']
        assert not list((root/'local-runtime').glob('job-*')), 'Worker directory was not reclaimed'
        report = tasks
    else:
        raise SystemExit('Unknown action')
print(json.dumps(report,ensure_ascii=True))
