package app.knowrift.adapter.workspace;

import app.knowrift.adapter.agent.springai.DeepSeekFlash;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class InterviewPracticeTest {
    @Test void separateRoundsResumeAndReview(@TempDir Path root) throws Exception {
        var db=WorkspaceDatabase.open(root.resolve("test.sqlite3"));
        var json=new JsonMapper();
        var calls=new AtomicInteger();
        LivePractice.Sender sender=(key,prompt)-> {
            calls.incrementAndGet();
            var data=json.readTree(prompt);
            if (data.path("task").asText().equals("INTERVIEW_START")) {
                assertEquals("开发岗",data.path("scene").asText());
                return new DeepSeekFlash.Reply("{\"questions\":[\"栈如何工作？\",\"队列呢？\",\"如何选型？\"]}",10,10);
            }
            assertTrue(prompt.contains("实际回答"));
            return new DeepSeekFlash.Reply("{\"feedback\":\"原理清楚\",\"suggestion\":\"举例说明\",\"follow\":\"能举例吗？\"}",10,10);
        };
        LivePractice.SourceReader reader=(c,p,s)->List.of(new WorkspaceChecks.Source("r","f1","栈遵循后进先出。队列遵循先进先出。"));
        var service=new LivePractice(db,reader,root.resolve("budget"),sender);
        var id=UUID.randomUUID().toString();
        var frame=json.createObjectNode().put("projectId","P").put("scopeRef","S").put("index",0)
                .put("action","interview-start").put("requestId","a".repeat(32)).put("credential","fake")
                .put("digest",id).put("answer","开发岗");
        assertTrue(service.run(frame).containsKey("code"));
        assertEquals(0,calls.get());
        frame.put("confirmed",true);
        var first=service.run(frame);
        assertTrue(first.toString().contains("栈如何工作"));
        assertFalse(first.toString().contains("如何选型"));
        assertEquals(first,service.run(frame));
        assertEquals(1,calls.get());
        service.run(frame.put("action","interview-save").put("answer","未完成的草稿"));
        service=new LivePractice(db,reader,root.resolve("budget"),sender);
        assertTrue(service.run(frame.put("action","interview-read")).toString().contains("未完成的草稿"));
        assertTrue(service.run(frame.put("projectId","other")).containsKey("code"));
        frame.put("projectId","P").put("action","interview-answer");
        for(int i=0;i<6;i++) {
            frame.put("index",i).put("answer","实际回答"+i).put("requestId","r"+i);
            var reply=json.valueToTree(service.run(frame)).path("round");
            assertEquals(i==5,reply.path("finished").asBoolean());
            if(i<5) {
                assertFalse(reply.toString().contains("原理清楚"));
                assertEquals(i%2==0,reply.path("prompt").asText().contains("举例"));
            } else {
                assertEquals(6,reply.path("turns").size());
                assertTrue(reply.toString().contains("实际回答5"));
                assertTrue(reply.toString().contains("原理清楚"));
            }
            assertTrue(service.run(frame).containsKey("code"));
        }
        assertEquals(7,calls.get());
        frame.put("index",0).put("action","interview-start").put("requestId","new").put("answer","开发岗")
                .put("digest",UUID.randomUUID().toString());
        service.run(frame);
        assertTrue(service.run(frame.put("action","interview-end").put("answer","草稿")).toString().contains("草稿"));
        assertEquals(2,json.valueToTree(service.run(frame.put("action","interview-list"))).path("items").size());
        assertTrue(service.run(frame.put("action","interview-read").put("digest",id)).toString().contains("实际回答5"));
        try(var c=db.connect()) {
            assertEquals("0",WorkspaceMaterials.first(c,"SELECT count(*) FROM material_command_receipt WHERE operation LIKE 'practice.%'"));
        }
    }
}
