package app.knowrift.adapter.workspace;

import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import tools.jackson.databind.json.JsonMapper;
import app.knowrift.materials.api.Materials.*;
import static org.junit.jupiter.api.Assertions.*;

class LabFlowTest {
    @Test void cycleDoesNotSuppressExternalPrerequisite() {
        var nodes=List.of("a","b","c").stream().map(n->new StudyGraph.Node(n,n,0,"f1","USER")).toList();
        var sorted=StudyGraph.sort(nodes,List.of(new StudyGraph.Edge("a","b","VALID",""),
                new StudyGraph.Edge("b","a","VALID",""),new StudyGraph.Edge("c","a","VALID","")));
        assertEquals(List.of("b","c","a"),sorted.order());
        assertEquals(2,sorted.cycles().size());
    }

    @Test @EnabledIfSystemProperty(named="lab",matches="true")
    void documentsToSearch(@TempDir Path root) throws Exception {
        root=root.toRealPath();
        var db=WorkspaceDatabase.open(root.resolve("test.sqlite3"));
        var mapper=new JsonMapper();
        var files=new ImportFiles(root,"local","ab".repeat(32),mapper);
        var revisions=new ArrayList<String>();
        try(var c=db.connect()) {
            WorkspaceMaterials.update(c,"INSERT INTO project VALUES('P','test')");
            for(String file:List.of("D03.pdf","D04.docx","D05.doc","D02.pdf")) {
                var bytes=Files.readAllBytes(Path.of(System.getenv().getOrDefault("KNOWRIFT_LAB","D:/Code/KnowriftLab"),"samples",file));
                var id=UUID.randomUUID().toString();
                files.persist(id,bytes);
                revisions.add(id);
                WorkspaceMaterials.update(c,"INSERT INTO material_import_task VALUES(?,?,?,?,?,?,?,'QUEUED',NULL)",
                        id,"P",id,id,file,bytes.length,ImportFiles.sha(bytes));
            }
        }
        try(var service=new WorkspaceMaterials(db,root,"local","ab".repeat(32))) {
            var scope=service.readScope("P",null);
            for(int i=0;i<360 && !scope.pending().isEmpty();i++) {
                Thread.sleep(1000);
                scope=service.readScope("P",null);
            }
            assertTrue(scope.pending().isEmpty());
            var initial=(Scope)service.selectScope("P","select",scope.scopeVersion(),revisions).data();
            var first=revisions.get(0);var second=revisions.get(1);
            var revised=(Scope)service.reviseGraph("P","change",initial.scopeVersion(),revisions,
                    new GraphEdit("VALID",second,first,"先看表格",0)).data();
            assertEquals(second,revised.ready().get(0));
            assertEquals(first,service.readScope("P",initial.scopeVersion()).ready().get(0));
            var keyword=mapper.valueToTree(service.search("P",revised.scopeVersion(),"幼苗",5));
            assertEquals("KEYWORD_ONLY",keyword.path("mode").asString());
            assertTrue(keyword.path("results").toString().contains("幼苗"));
            try(var c=db.connect()) {
                assertEquals("0",WorkspaceMaterials.first(c,"SELECT count(*) FROM index_slot WHERE engine='BGE-M3'"));
            }
            var semantic=mapper.valueToTree(service.search("P",revised.scopeVersion(),"幼苗",5,SearchMode.SEMANTIC_ONLY));
            assertEquals("SEMANTIC_ONLY",semantic.path("mode").asString());
            assertFalse(semantic.path("results").isEmpty());
            var result=mapper.valueToTree(service.search("P",revised.scopeVersion(),"幼苗",5,SearchMode.HYBRID));
            assertEquals("HYBRID",result.path("mode").asString());
            assertTrue(result.path("results").toString().contains("幼苗"));
            try(var c=db.connect()) {
                assertEquals("8",WorkspaceMaterials.first(c,"SELECT count(*) FROM index_slot"));
                var ref=WorkspaceMaterials.first(c,"SELECT file_ref FROM index_manifest WHERE engine='BGE-M3' LIMIT 1");
                Files.writeString(root.resolve("indexes").resolve(ref),"corrupt");
            }
            var rebuilt=mapper.valueToTree(service.search("P",revised.scopeVersion(),"幼苗",5,SearchMode.HYBRID));
            assertEquals(result,rebuilt);
            try(var c=db.connect()) {
                assertEquals("9",WorkspaceMaterials.first(c,"SELECT count(*) FROM index_manifest"));
                assertEquals("1",WorkspaceMaterials.first(c,"SELECT count(*) FROM index_slot WHERE generation=2"));
            }
            var revoked=(Scope)service.reviseGraph("P","undo",revised.scopeVersion(),revisions,
                    new GraphEdit("REVOKED",second,first,"撤销先修",0)).data();
            assertEquals(first,revoked.ready().get(0));
        }
    }
}
