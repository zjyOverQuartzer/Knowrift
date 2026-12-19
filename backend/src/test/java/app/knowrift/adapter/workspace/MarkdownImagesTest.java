package app.knowrift.adapter.workspace;

import app.knowrift.adapter.agent.springai.DeepSeekFlash;
import app.knowrift.materials.api.Materials.Rejected;
import app.knowrift.materials.api.Materials.Scope;
import java.awt.Color;
import java.awt.Font;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import static app.knowrift.adapter.workspace.WorkspaceMaterials.update;
import static org.junit.jupiter.api.Assertions.*;

class MarkdownImagesTest {
    private static final JsonMapper JSON = new JsonMapper();

    private static String png(String text) throws Exception {
        var image=new BufferedImage(1000,220,BufferedImage.TYPE_INT_RGB);
        var graphics=image.createGraphics();
        try {
            graphics.setColor(Color.WHITE); graphics.fillRect(0,0,1000,220);
            graphics.setColor(Color.BLACK); graphics.setFont(new Font("Microsoft YaHei",Font.BOLD,52));
            graphics.drawString(text,40,120);
        } finally { graphics.dispose(); }
        var bytes=new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image,"png",bytes));
        return Base64.getEncoder().encodeToString(bytes.toByteArray());
    }

    @Test void localPreviewRemainsAvailableForAnImageWithoutExtractedText() throws Exception {
        var asset=new MarkdownImages.Asset(3,1,"LOCAL",Base64.getDecoder().decode(png("")));
        var preview=MarkdownImages.thumbnail(asset);
        assertTrue(preview.length>0);
        assertEquals("PREVIEW_ONLY",MarkdownImages.statuses(List.of(asset),
                "MARKDOWN_IMAGE_GAPS:3-1=PREVIEW_ONLY").get(0).state());
        assertNull(MarkdownImages.thumbnail(new MarkdownImages.Asset(5,1,"MISSING",null)));
    }

    @Test @EnabledIfSystemProperty(named="lab",matches="true")
    void localOcrIsIncludedInSearchAndInThePracticeSource(@TempDir Path temp) throws Exception {
        var root=temp.toRealPath();
        var db=WorkspaceDatabase.open(root.resolve("test.sqlite3"));
        var token="ab".repeat(32);
        var files=new ImportFiles(root,"local",token,JSON);
        var revision=UUID.randomUUID().toString();
        var ref="11".repeat(16)+".ignored";
        var markdown="# 样例\n\n仅有正文。\n\n![有效](chart.png)\n![空白](empty.png)\n![缺失](absent.png)";
        var bytes=markdown.getBytes(StandardCharsets.UTF_8);
        var bundle=JSON.writeValueAsBytes(List.of(
                Map.of("line",5,"index",1,"state","LOCAL","data",png("量子灯塔使用蓝色光束")),
                Map.of("line",6,"index",1,"state","LOCAL","data",png("")),
                Map.of("line",7,"index",1,"state","MISSING")));
        var inbox=Files.createDirectories(root.resolve("material-inbox/local"));
        Files.write(inbox.resolve("11".repeat(16)+".images"),bundle);
        assertThrows(java.io.IOException.class,() -> files.persistImages(revision,ref,
                new ImportFiles.Manifest("P","fixture.md",bytes.length,ImportFiles.sha(bytes),"00".repeat(32))));
        files.persist(revision,bytes);
        files.persistImages(revision,ref,new ImportFiles.Manifest("P","fixture.md",bytes.length,ImportFiles.sha(bytes),ImportFiles.sha(bundle)));
        try(var c=db.connect()) {
            update(c,"INSERT INTO project VALUES('P','fixture'),('Q','another')");
            update(c,"INSERT INTO material_import_task VALUES('task','P','ref',?,'fixture.md',?,?,'QUEUED',NULL)",
                    revision,bytes.length,ImportFiles.sha(bytes));
        }
        try(var materials=new WorkspaceMaterials(db,root,"local",token)) {
            for(int i=0;i<1200 && materials.fileDetail("P",revision).state().equals("QUEUED");i++) Thread.sleep(100);
            var detail=materials.fileDetail("P",revision);
            assertEquals("PARTIAL",detail.state(),detail.toString());
            assertEquals("MARKDOWN_IMAGE_GAPS:6-1=PREVIEW_ONLY;7-1=MISSING",detail.reason());
            assertEquals(markdown,materials.readMarkdownSource("P",revision,0).text());
            assertThrows(Rejected.class,()->materials.readMarkdownImages("Q",revision,"5-1"));
            assertTrue(JSON.valueToTree(materials.readMarkdownImages("P",revision,"5-1")).path("jpeg").asString().length()>0);
            assertEquals("RECOGNIZED",JSON.valueToTree(materials.readMarkdownImages("P",revision,null)).get(0).path("state").asString());
            var scope=(Scope)materials.selectScope("P","select",0,List.of(revision)).data();
            var hits=JSON.valueToTree(materials.search("P",scope.scopeVersion(),"量子灯塔",5));
            assertTrue(hits.path("results").toString().contains("量子灯塔"),hits.toString());
            assertEquals(7,materials.readParsed("P",revision,null).fragments().get(0).lineEnd());
            var fragment=materials.readOriginal("P",revision,scope.scopeVersion(),"f2",null).fragments().get(0);
            assertEquals(5,fragment.imageOrigin().line());
            assertTrue(fragment.body().contains("量子灯塔使用蓝色光束"),fragment.body());
            var checks=new WorkspaceChecks(db,files,root,false);
            List<WorkspaceChecks.Source> sources;
            try(var c=db.connect()) { sources=checks.sources(c,"P",scope.scopeRef(),true); }
            assertEquals(2,sources.size());
            assertTrue(sources.get(1).markdown().contains("量子灯塔使用蓝色光束"));
            var sequence=new AtomicInteger();
            var service=new LivePractice(db,(c,p,s)->checks.sources(c,p,s,true),root.resolve("fixture-budget"),(key,prompt)->{
                return new DeepSeekFlash.Reply(switch(sequence.incrementAndGet()) {
                    case 1 -> extracted(sources.get(0).markdown(),"正文","仅有正文。");
                    case 2 -> "{\"question\":\"正文中说明了什么？\"}";
                    case 3 -> "{\"status\":\"SUPPORTED\",\"detail\":\"正确\",\"quote\":\"正文\",\"start\":0,\"end\":2}";
                    case 4 -> {
                        assertTrue(prompt.contains("量子灯塔使用蓝色光束"),prompt);
                        yield extracted(sources.get(1).markdown(),"量子灯塔","量子灯塔使用蓝色光束");
                    }
                    case 5 -> "{\"question\":\"量子灯塔使用什么颜色的光束？\"}";
                    default -> throw new AssertionError("unexpected request");
                },10,10);
            });
            var frame=JSON.createObjectNode().put("projectId","P").put("scopeRef",scope.scopeRef())
                    .put("index",0).put("action","preview").put("requestId","a".repeat(32)).put("credential","fixture");
            var first=service.run(frame);
            assertNotNull(first.get("digest"),first.toString());
            var firstQuestion=service.run(frame.put("action","question").put("confirmed",true).put("digest",first.get("digest").toString()));
            assertNotNull(firstQuestion.get("question"),firstQuestion.toString());
            var evaluated=service.run(frame.put("action","evaluate").put("answer","正文").put("requestId","b".repeat(32)));
            assertNotNull(evaluated.get("result"),evaluated.toString());
            var next=service.run(frame.put("index",1).put("action","preview"));
            assertNotNull(next.get("digest"),next.toString());
            var nextQuestion=service.run(frame.put("action","question").put("confirmed",true)
                    .put("digest",next.get("digest").toString()).put("requestId","c".repeat(32)));
            assertTrue(nextQuestion.toString().contains("量子灯塔使用什么颜色的光束"),nextQuestion.toString());
            assertEquals(5,sequence.get());
        }
    }

    private static String extracted(String source,String title,String quote) {
        int start=source.indexOf(quote);
        return JSON.writeValueAsString(Map.of("points",List.of(Map.of("title",title,"quote",quote,"start",start,"end",start+quote.length()))));
    }
}
