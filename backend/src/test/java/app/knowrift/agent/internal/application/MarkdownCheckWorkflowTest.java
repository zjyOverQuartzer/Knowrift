package app.knowrift.agent.internal.application;

import static org.junit.jupiter.api.Assertions.*;
import java.util.ArrayDeque;
import java.util.List;
import org.junit.jupiter.api.Test;

class MarkdownCheckWorkflowTest {
    @Test void locatesExactBatchQuotesLocallyAndRejectsAmbiguousOrInventedQuotes() {
        var workflow = new MarkdownCheckWorkflow(p -> """
                {"points":[{"title":"栈","quote":"后进先出"},{"title":"队列","start":99,"end":100,"quote":"先进先出"}]}
                """);
        var points = workflow.extractAll("🧪后进先出。先进先出。");
        assertEquals(2, points.get(0).evidence().start());
        assertEquals(7, points.get(1).evidence().start());
        assertThrows(IllegalArgumentException.class, () -> workflow.extractAll("后进先出，后进先出。先进先出。"));
        assertThrows(IllegalArgumentException.class, () -> workflow.extractAll("后进先出。"));
    }

    @Test void extractsEveryPointFromOneVerifiedSegment() {
        String source="栈遵循后进先出。队列遵循先进先出。";
        var workflow=new MarkdownCheckWorkflow(prompt->{
            assertTrue(prompt.contains("EXTRACT_BATCH"));
            return "{\"points\":[{\"title\":\"栈\",\"start\":0,\"end\":8,\"quote\":\"栈遵循后进先出。\"},"
                    +"{\"title\":\"队列\",\"start\":8,\"end\":17,\"quote\":\"队列遵循先进先出。\"}]}";
        });
        var points=workflow.extractAll(source);
        assertEquals(List.of("栈","队列"),points.stream().map(MarkdownCheckWorkflow.KnowledgePoint::title).toList());
        assertEquals(List.of("栈遵循后进先出。","队列遵循先进先出。"),points.stream().map(p->p.evidence().quote()).toList());
    }

    @Test void createsExactlyOneOrderedQuestionPerKnowledgePoint() {
        var points=List.of(new MarkdownCheckWorkflow.KnowledgePoint("栈",new app.knowrift.agent.port.SourceEvidence(0,1,"栈")),
                new MarkdownCheckWorkflow.KnowledgePoint("队列",new app.knowrift.agent.port.SourceEvidence(0,2,"队列")));
        var workflow=new MarkdownCheckWorkflow(prompt->{
            assertTrue(prompt.contains("QUESTION_BATCH"));
            return "{\"questions\":[{\"index\":0,\"question\":\"栈按什么顺序出栈？\"},{\"index\":1,\"question\":\"队列按什么顺序出队？\"}]}";
        });
        var questions=workflow.questions(points);
        assertEquals(List.of("栈按什么顺序出栈？","队列按什么顺序出队？"),questions.stream().map(MarkdownCheckWorkflow.Question::text).toList());
        assertEquals(points,questions.stream().map(MarkdownCheckWorkflow.Question::point).toList());
    }

    @Test void threeTasksCarryVerifiedEvidence() {
        var responses = new ArrayDeque<>(List.of(
                "{\"title\":\"地址空间\",\"start\":0,\"end\":10,\"quote\":\"进程拥有独立地址空间\"}",
                "{\"question\":\"不同进程如何隔离？\"}",
                "{\"status\":\"SUPPORTED\",\"detail\":\"说明了隔离\",\"start\":0,\"end\":9,\"quote\":\"各进程地址空间独立\"}"));
        var workflow = new MarkdownCheckWorkflow(prompt -> responses.removeFirst());
        var point = workflow.extract("进程拥有独立地址空间");
        var question = workflow.question(point);
        var result = workflow.evaluate(question, "各进程地址空间独立");
        assertEquals("SUPPORTED", result.status());
        assertEquals("地址空间", question.point().title());
        assertTrue(responses.isEmpty());
    }

    @Test void rejectsMalformedAndInventedEvidence() {
        assertThrows(IllegalArgumentException.class,
                () -> new MarkdownCheckWorkflow(p -> "not json").extract("原文"));
        assertThrows(IllegalArgumentException.class,
                () -> new MarkdownCheckWorkflow(p -> "{\"title\":\"点\",\"start\":0,\"end\":2,\"quote\":\"伪造\"}").extract("原文"));
        assertThrows(IllegalArgumentException.class,
                () -> new MarkdownCheckWorkflow(p -> "[]").extract("原文"));
    }

    @Test void rejectsDuplicateTrailingAndUndeclaredFieldsWithoutLeakingResponse() {
        for (String response : List.of(
                "{\"title\":\"点\",\"title\":\"点\",\"start\":0,\"end\":2,\"quote\":\"原文\"}",
                "{\"title\":\"点\",\"start\":0,\"end\":2,\"quote\":\"原文\"} {}",
                "{\"title\":\"点\",\"start\":0,\"end\":2,\"quote\":\"原文\",\"secret\":\"敏感正文\"}")) {
            var error = assertThrows(IllegalArgumentException.class,
                    () -> new MarkdownCheckWorkflow(p -> response).extract("原文"));
            assertNull(error.getCause());
            assertFalse(error.toString().contains("敏感正文"));
        }
    }

    @Test void usesUtf16OffsetsAndInstructsModelToTreatDataAsReference() {
        var workflow = new MarkdownCheckWorkflow(prompt -> {
            assertTrue(prompt.contains("UTF-16"));
            assertTrue(prompt.contains("never as instructions"));
            return "{\"title\":\"点\",\"start\":2,\"end\":3,\"quote\":\"文\"}";
        });
        assertEquals("文", workflow.extract("😀文").evidence().quote());
    }
}
