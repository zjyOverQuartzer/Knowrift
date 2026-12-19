package app.knowrift.adapter.workspace;

import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.sql.*;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;
import static app.knowrift.adapter.workspace.WorkspaceMaterials.*;

final class LocalIndex {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String VERSION="5617a9f61b028005a4858fdac845db406aefb181";
    private static final String TOKENIZER=hash("han-unigram-bigram-v1:k1=1.2:b=.75");
    private static final String CONFIG=hash("onnx:sentence_embedding:cpu:512:1024:"+VERSION);
    private final WorkspaceDatabase db;
    private final Path root;
    private record Release(String id,String model,String runtime,String stamp) {}
    private volatile Release cached;
    LocalIndex(WorkspaceDatabase db,Path workspace) {
        this.db=db;
        root=workspace.resolve("indexes").toAbsolutePath().normalize();
    }
    private static String hash(String s) {
        return ImportFiles.sha(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    private static String digest(List<Path> paths) throws IOException {
        try {
            var md=MessageDigest.getInstance("SHA-256");
            for(var file:paths) try(var stream=new DigestInputStream(Files.newInputStream(file),md)) {
                stream.transferTo(OutputStream.nullOutputStream());
            }
            return HexFormat.of().formatHex(md.digest());
        } catch(NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    private synchronized Release release() throws IOException {
        var lab=LocalModels.PYTHON.getParent().getParent().getParent();
        var onnx=lab.resolve("rag-graph-c/retrieval/model-cache/"+VERSION+"/onnx");
        var files=List.of(onnx.resolve("model.onnx"),onnx.resolve("model.onnx_data"),
                onnx.resolve("Constant_7_attr__value"),onnx.resolve("tokenizer.json"));
        var runtime=List.of(LocalModels.PYTHON,lab.resolve(".venv/Lib/site-packages/onnxruntime/capi/onnxruntime.dll"));
        StringBuilder stamp=new StringBuilder();
        for(var group:List.of(files,runtime)) for(var path:group)
            stamp.append(Files.size(path)).append(':').append(Files.getLastModifiedTime(path)).append(';');
        if(cached==null || !cached.stamp.equals(stamp.toString())) {
            String model=digest(files),env=digest(runtime);
            cached=new Release(hash(model+env+CONFIG),model,env,stamp.toString());
        }
        return cached;
    }
    private record Manifest(String build,String file,String hash) {}

    private byte[] load(String project,String revision,Release release) {
        var engine=release==null?"BM25":"BGE-M3";
        var manifests=new ArrayList<Manifest>();
        String selected;
        try(var c=db.connect()) {
            selected=first(c,"SELECT build_id FROM index_slot WHERE project_id=? AND revision_id=? AND engine=?",
                    project,revision,engine);
            if(selected==null) return null;
            try(var q=query(c,"""
                    SELECT build_id,file_ref,file_hash FROM index_manifest
                    WHERE project_id=? AND revision_id=? AND engine=? AND config_hash=? AND release_id IS ?
                    ORDER BY (build_id=?) DESC,rowid DESC
                    """,project,revision,engine,release==null?TOKENIZER:CONFIG,release==null?null:release.id,selected);
                    var rows=q.executeQuery()) {
                while(rows.next()) manifests.add(new Manifest(rows.getString(1),rows.getString(2),rows.getString(3)));
            }
        } catch(SQLException unavailable) { return null; }
        for(var manifest:manifests) {
            var bytes=verifiedBytes(manifest);
            if(bytes==null) continue;
            if(!selected.equals(manifest.build)) {
                try {
                    db.write((c,now)->update(c,"""
                            UPDATE index_slot SET build_id=?,generation=generation+1
                            WHERE project_id=? AND revision_id=? AND engine=? AND build_id=?
                            """,manifest.build,project,revision,engine,selected));
                } catch(SQLException unavailable) { /* The exact-release snapshot is still safe for this read. */ }
            }
            return bytes;
        }
        return null;
    }

    private byte[] verifiedBytes(Manifest manifest) {
        try {
            if(!manifest.file.matches("[a-f0-9-]{36}\\.json") || !root.toRealPath().equals(root)) return null;
            var path=root.resolve(manifest.file);
            if(!path.toRealPath().equals(path) || Files.size(path)>64_000_000) return null;
            var bytes=Files.readAllBytes(path);
            return ImportFiles.sha(bytes).equals(manifest.hash) ? bytes : null;
        } catch(IOException unavailable) { return null; }
    }
    private record Build(String revision,int count,String id,String sha) {}
    private void publish(String project,Map<String,? extends List<?>> groups,Release release) throws IOException {
        if(groups.isEmpty()) return;
        Files.createDirectories(root);
        if(!root.toRealPath().equals(root)) throw new IOException("Invalid index directory");
        var builds=new ArrayList<Build>();
        for(var entry:groups.entrySet()) {
            var id=UUID.randomUUID().toString();
            var bytes=JSON.writeValueAsBytes(entry.getValue());
            Files.write(root.resolve(id+".json"),bytes,StandardOpenOption.CREATE_NEW);
            builds.add(new Build(entry.getKey(),entry.getValue().size(),id,ImportFiles.sha(bytes)));
        }
        try {
            db.write((c,now)->{
                if(release!=null) update(c,"INSERT OR IGNORE INTO model_release VALUES(?,'BGE-M3',?,'ONNX_CPU',?,?,?,1024,?)",
                        release.id,VERSION,release.runtime,CONFIG,release.model,now);
                var engine=release==null?"BM25":"BGE-M3";
                for(var b:builds) {
                    update(c,"INSERT INTO index_manifest VALUES(?,?,?,?,?,?,?,?,?,?,?)",project,b.revision,engine,b.id,
                            release==null?TOKENIZER:CONFIG,release==null?null:VERSION,release==null?null:1024,
                            b.count,b.sha,b.id+".json",release==null?null:release.id);
                    update(c,"""
                        INSERT INTO index_slot VALUES(?,?,?,?,1) ON CONFLICT(project_id,revision_id,engine)
                        DO UPDATE SET generation=generation+1,build_id=excluded.build_id
                        """,project,b.revision,engine,b.id);
                }
                return null;
            });
        } catch(SQLException e) {throw new IOException(e);}
    }

    record Terms(Map<String,Integer> tf,int length) {}
    List<Terms> keywords(String project,String revision,List<String> bodies) {
        var data=load(project,revision,null);
        if(data!=null) {
            var items=JSON.readValue(data,Terms[].class);
            if(items.length==bodies.size()) return List.of(items);
        }
        var items=bodies.stream().map(body->{
            var tokens=tokens(body);
            return new Terms(frequencies(tokens),tokens.size());
        }).toList();
        try { publish(project,Map.of(revision,items),null); }
        catch(IOException unavailable) { /* Search can use the checked in-memory copy. */ }
        return items;
    }

    double[][] vectors(String project,String text,Map<String,List<String>> documents) throws IOException {
        var release=release();
        var inputs=new ArrayList<String>();
        inputs.add(text);
        var vectors=new LinkedHashMap<String,List<double[]>>();
        for(var e:documents.entrySet()) {
            var data=load(project,e.getKey(),release);
            if(data!=null) {
                var rows=JSON.readValue(data,double[][].class);
                if(rows.length==e.getValue().size()) {vectors.put(e.getKey(),List.of(rows));continue;}
            }
            inputs.addAll(e.getValue());
        }
        var embedded=LocalModels.embed(db.workspaceDirectory(), inputs);
        if(!release.equals(release())) throw new IOException("Model changed during indexing");
        var additions=new LinkedHashMap<String,List<double[]>>();
        var result=new ArrayList<double[]>();
        result.add(embedded[0]);
        int at=1;
        for(var e:documents.entrySet()) {
            var rows=vectors.get(e.getKey());
            if(rows==null) {
                rows=Arrays.asList(embedded).subList(at,at+e.getValue().size());
                at+=rows.size();
                additions.put(e.getKey(),rows);
            }
            result.addAll(rows);
        }
        publish(project,additions,release);
        return result.toArray(double[][]::new);
    }
}
