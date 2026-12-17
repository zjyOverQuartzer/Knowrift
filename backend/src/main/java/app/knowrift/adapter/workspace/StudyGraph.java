package app.knowrift.adapter.workspace;

import java.sql.*;
import java.util.*;
import app.knowrift.materials.api.Materials.*;
import static app.knowrift.adapter.workspace.WorkspaceMaterials.*;

final class StudyGraph {
    record Node(String id,String label,int importance,String fragment,String origin) {}
    record Edge(String src,String dst,String status,String reason) {}
    record Snapshot(List<Node> nodes,List<Edge> edges,List<String> order,List<String> cycles) {}

    static Snapshot read(Connection c,String project,String gid) throws SQLException {
        var nodes=new ArrayList<Node>();
        var edges=new ArrayList<Edge>();
        try(var q=query(c,"""
            SELECT n.node_id,n.label,n.importance,e.fragment_id,n.origin FROM knowledge_node n
            JOIN node_evidence e USING(project_id,gid,node_id)
            WHERE n.project_id=? AND n.gid=? ORDER BY n.rowid
            """,project,gid);var r=q.executeQuery()) {
            while(r.next()) nodes.add(new Node(r.getString(1),r.getString(2),r.getInt(3),r.getString(4),r.getString(5)));
        }
        try(var q=query(c,"""
            SELECT src,dst,status,rationale FROM knowledge_edge JOIN edge_evidence USING(project_id,gid,edge_id)
            WHERE project_id=? AND gid=? ORDER BY edge_id
            """,project,gid);var r=q.executeQuery()) {
            while(r.next()) edges.add(new Edge(r.getString(1),r.getString(2),r.getString(3),r.getString(4)));
        }
        return sort(nodes,edges);
    }

    static Snapshot sort(List<Node> nodes,List<Edge> edges) {
        var predecessors=new HashMap<String,Set<String>>();
        for(var n:nodes) predecessors.put(n.id,new HashSet<>());
        for(var e:edges) if ("VALID".equals(e.status)) predecessors.get(e.dst).add(e.src);
        var cycles=new LinkedHashSet<String>();
        var ignored=new ArrayList<Edge>();
        for(var e:edges) if ("VALID".equals(e.status)) {
            var stack=new ArrayDeque<String>();
            stack.add(e.src);
            var seen=new HashSet<String>();
            while(!stack.isEmpty()) {
                var v=stack.pop();
                if(v.equals(e.dst)) { ignored.add(e); cycles.add(e.src); break; }
                if(seen.add(v)) stack.addAll(predecessors.get(v));
            }
        }
        for(var e:ignored) predecessors.get(e.dst).remove(e.src);
        var ordered=new LinkedHashSet<String>();
        var priority=new ArrayList<>(nodes);
        priority.sort(Comparator.comparingInt(Node::importance).reversed());
        while(!priority.isEmpty()) {
            var next=priority.stream().filter(n->ordered.containsAll(predecessors.get(n.id))).findFirst().orElseThrow();
            ordered.add(next.id);
            priority.remove(next);
        }
        return new Snapshot(nodes,edges,List.copyOf(ordered),List.copyOf(cycles));
    }

    static List<String> publish(Connection c,String project,String gid,long now,List<Node> inputs,
                                GraphEdit change,Map<String,String> bodies) throws SQLException {
        var parent=first(c,"SELECT gid FROM graph_head WHERE project_id=?",project);
        var ids=new HashSet<String>();
        for(var n:inputs) ids.add(n.id);
        if(change!=null && (!ids.contains(change.src()) || change.reason().isBlank() || change.reason().length()>160
            || (!change.action().equals("NODE") && (!Set.of("VALID","REVOKED").contains(change.action())
            || !ids.contains(change.dst()) || change.src().equals(change.dst())))
            || change.importance()<0 || change.importance()>5))
            throw new Rejected(400,"INVALID_REQUEST","EDIT");
        update(c,"INSERT INTO graph_revision VALUES(?,?,?,?,?,?,0)",project,gid,parent,
                change==null?"EXTRACTED":"USER",change==null?"选择资料范围":change.reason(),now);
        var edges=new LinkedHashMap<String,Edge>();
        for(var n:inputs) {
            update(c,"INSERT INTO graph_scope VALUES(?,?,?,?)",project,gid,n.id,n.id);
            Node current=n;
            try(var q=query(c,"SELECT label,importance FROM knowledge_node WHERE project_id=? AND node_id=? AND origin='USER' ORDER BY rowid DESC LIMIT 1",project,n.id);
                var row=q.executeQuery()) {
                if(row.next()) current=new Node(n.id,row.getString(1),row.getInt(2),n.fragment,"USER");
            }
            if(change!=null && "NODE".equals(change.action()) && n.id.equals(change.src()))
                current=new Node(n.id,change.reason().strip(),change.importance(),n.fragment,"USER");
            update(c,"INSERT INTO knowledge_node VALUES(?,?,?,?,?,?)",project,gid,n.id,current.label,current.importance,current.origin);
            update(c,"INSERT INTO node_evidence VALUES(?,?,?,?,?,?)",project,gid,n.id,n.id,n.fragment,"首段标题或资料名称");
            for(var other:inputs) if(!other.id.equals(n.id) && other.label.length()>=2 &&
                    bodies.get(n.id).contains(other.label)) {
                edges.put(other.id+":"+n.id,new Edge(other.id,n.id,"PENDING","首段提及「"+other.label+"」，先修关系待确认"));
            }
        }
        try(var q=query(c,"""
            SELECT src,dst,status,rationale FROM knowledge_edge e JOIN edge_evidence USING(project_id,gid,edge_id)
            WHERE project_id=? AND origin='USER' ORDER BY e.rowid
            """,project);var row=q.executeQuery()) {
            while(row.next()) {
                var a=row.getString(1); var b=row.getString(2);
                if(ids.contains(a)&&ids.contains(b)) edges.put(a+":"+b,new Edge(a,b,row.getString(3),row.getString(4)));
            }
        }
        if(change!=null && !"NODE".equals(change.action()))
            edges.put(change.src()+":"+change.dst(),new Edge(change.src(),change.dst(),change.action(),change.reason()));
        for(var e:edges.values()) {
            var key=e.src+":"+e.dst;
            update(c,"INSERT INTO knowledge_edge VALUES(?,?,?,?,?,'PREREQUISITE',?,?)",project,gid,key,e.src,e.dst,
                    e.status,"PENDING".equals(e.status)?"EXTRACTED":"USER");
            update(c,"INSERT INTO edge_evidence VALUES(?,?,?,?,?,?)",project,gid,key,e.dst,
                    inputs.stream().filter(n->n.id.equals(e.dst)).findFirst().orElseThrow().fragment,e.reason);
        }
        update(c,"UPDATE graph_revision SET sealed=1 WHERE project_id=? AND gid=?",project,gid);
        if(parent==null) update(c,"INSERT INTO graph_head VALUES(?,?)",project,gid);
        else update(c,"UPDATE graph_head SET gid=? WHERE project_id=?",gid,project);
        return read(c,project,gid).order;
    }
}
