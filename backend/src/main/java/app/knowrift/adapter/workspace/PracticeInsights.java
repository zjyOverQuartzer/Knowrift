package app.knowrift.adapter.workspace;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Read-only projection of practice records for the saved scope. */
final class PracticeInsights {
    record Point(String id, String title, String revision, String fragment, String quote, boolean evaluated) {}
    record Finding(String id, String title, String prompt, String status, String detail, String answer,
                   Point source, String session, String savepoint, Integer index) {}
    record Snapshot(List<Point> points, List<Finding> findings) {}

    static boolean current(Connection c, String project, String scope) throws SQLException {
        try (var st = c.prepareStatement("""
                SELECT 1 FROM material_project_scope s
                JOIN material_project_scope_current h USING(project_id,scope_version)
                WHERE s.project_id=? AND s.scope_ref=?
                """)) {
            st.setString(1, project); st.setString(2, scope);
            try (var r = st.executeQuery()) { return r.next(); }
        }
    }

    static Snapshot local(Connection c, String project, String scope) throws SQLException {
        var points = new LinkedHashMap<String,Point>();
        var findings = new LinkedHashMap<String,Finding>();
        var passedRetests = new java.util.HashSet<String>();
        try (var st = c.prepareStatement("""
                SELECT i.sid,i.item_id,i.concept_id,q.qid,q.prompt,qs.revision_id,qs.fragment_id,
                       f.point_id,f.judgement,f.reason,a.confirmed_text,
                       json_extract(ci.source_snapshot,'$.quote'),s.head_save_id,
                       json_extract(root.position_json,'$.retestFinding')
                FROM check_item i JOIN session s USING(sid) JOIN draft root ON root.sid=i.sid AND root.did=i.did
                JOIN question q USING(sid,item_id) JOIN question_source qs USING(sid,qid)
                JOIN draft question_layer ON question_layer.sid=q.sid AND question_layer.did=q.did
                LEFT JOIN answer a USING(sid,qid)
                LEFT JOIN adoption ad ON ad.sid=a.sid AND ad.aid=a.aid AND ad.did=(
                    SELECT recent.did FROM adoption recent JOIN draft d USING(sid,did)
                    WHERE recent.sid=a.sid AND recent.aid=a.aid AND d.state IN ('ACTIVE','SAVED')
                    ORDER BY (d.state='ACTIVE') DESC,d.rowid DESC LIMIT 1)
                LEFT JOIN finding f ON f.sid=ad.sid AND f.eid=ad.eid
                LEFT JOIN citation ci ON ci.sid=f.sid AND ci.eid=f.eid AND ci.point_id=f.point_id AND ci.seq=0
                WHERE s.project_id=? AND root.state IN ('ACTIVE','SAVED') AND question_layer.state IN ('ACTIVE','SAVED')
                  AND json_extract(root.position_json,'$.scopeRef')=?
                  AND q.origin='LOCAL' AND qs.revision_id IS NOT NULL
                ORDER BY root.rowid,i.rowid,q.ordinal,f.point_id
                """)) {
            st.setString(1, project); st.setString(2, scope);
            try (var r = st.executeQuery()) {
                while (r.next()) {
                    String id = r.getString(1) + ":" + r.getString(2);
                    String title = r.getString(3);
                    String status = r.getString(9);
                    String retestFinding = r.getString(14);
                    if (retestFinding != null) {
                        if ("COVERED".equals(status)) passedRetests.add(retestFinding);
                        continue;
                    }
                    var previous=points.get(id);
                    String quote=orEmpty(r.getString(12));
                    if (quote.isBlank() && previous!=null) quote=previous.quote();
                    var source = new Point(id,title,r.getString(6),r.getString(7),quote,
                            status!=null || (previous!=null && previous.evaluated()));
                    points.put(id,source);
                    if (status == null || r.getString(8)==null) continue;
                    String key=id+":"+r.getString(8);
                    var earlier = findings.get(key);
                    if ("COVERED".equals(status)) {
                        if (earlier != null) findings.put(key, fixed(earlier));
                        continue;
                    }
                    if (earlier != null) continue;
                    findings.put(key,new Finding(key,title,r.getString(5),status,r.getString(10),
                            orEmpty(r.getString(11)),source,r.getString(1),r.getString(13),null));
                }
            }
        }
        findings.replaceAll((key, row) -> passedRetests.contains(key) ? fixed(row) : row);
        return new Snapshot(new ArrayList<>(points.values()),new ArrayList<>(findings.values()));
    }

    private static Finding fixed(Finding row) {
        return new Finding(row.id(),row.title(),row.prompt(),"FIXED",row.detail(),row.answer(),
                row.source(),row.session(),row.savepoint(),row.index());
    }

    static String orEmpty(String value) { return value==null?"":value; }

    private PracticeInsights() {}
}
