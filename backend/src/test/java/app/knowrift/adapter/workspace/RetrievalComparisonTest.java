package app.knowrift.adapter.workspace;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import tools.jackson.databind.json.JsonMapper;
import static app.knowrift.adapter.workspace.WorkspaceMaterials.*;
import static org.junit.jupiter.api.Assertions.*;

class RetrievalComparisonTest {
    @Test @EnabledIfSystemProperty(named="lab",matches="true")
    void compareSameEvidence(@TempDir Path runtime) throws Exception {
        var root=Path.of(System.getenv().getOrDefault("KNOWRIFT_LAB","D:/Code/KnowriftLab"),"rag-graph-c/data");
        var docs=new ArrayList<SearchDoc>();
        var texts=new ArrayList<String>();
        for(String name:List.of("K01","K02")) {
            int line=0;
            for(var body:Files.readAllLines(root.resolve(name+".md"))) {
                line++;
                var tokens=tokens(body);
                docs.add(new SearchDoc(name,name,name+":L"+line,line,line,body,frequencies(tokens),tokens.size()));
                texts.add(body);
            }
        }
        var mapper=new JsonMapper();
        var questions=mapper.readTree(Files.readAllBytes(root.resolve("queries.json")));
        for(var q:questions) texts.add(q.path("query").asString());
        var all=LocalModels.embed(runtime.toRealPath(), texts);
        int index=docs.size(),total=0;
        int[] hits=new int[3];
        for(var q:questions) {
            var gold=List.of(mapper.convertValue(q.path("gold"),String[].class));
            var excluded=List.of(mapper.convertValue(q.path("excluded"),String[].class));
            var available=docs.stream().filter(d->!excluded.contains(d.fragment())).toList();
            var vectors=new double[available.size()+1][];
            vectors[0]=all[index++];
            for(int i=0;i<available.size();i++) vectors[i+1]=all[docs.indexOf(available.get(i))];
            var keyword=bm25(available,new LinkedHashSet<>(tokens(q.path("query").asString())));
            var semantic=cosine(available,vectors);
            var combined=new LinkedHashMap<SearchDoc,Double>();
            fuse(keyword,combined);
            fuse(semantic,combined);
            int m=0;
            if(!gold.isEmpty()) total++;
            for(var scores:List.of(keyword,semantic,combined)) {
                var top=scores.entrySet().stream().sorted(Map.Entry.<SearchDoc,Double>comparingByValue().reversed())
                    .limit(3).map(e->e.getKey().fragment()).toList();
                assertTrue(Collections.disjoint(top,excluded));
                if(!gold.isEmpty() && top.containsAll(gold)) hits[m]++;
                System.out.println(q.path("id").asString()+" "+List.of("BM25","BGE","RRF").get(m++)+" "+top);
            }
        }
        assertEquals(8,total);
        System.out.println("all evidence top3 BM25/BGE/RRF "+Arrays.toString(hits)+" out of "+total);
    }
}
