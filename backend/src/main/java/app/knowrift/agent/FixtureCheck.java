package app.knowrift.agent;

import app.knowrift.agent.internal.application.MarkdownCheckWorkflow;
import app.knowrift.agent.port.ModelPort;
import java.util.function.UnaryOperator;
import app.knowrift.agent.port.SourceEvidence;
import java.util.List;
import tools.jackson.databind.json.JsonMapper;

/** Local fixed fixture. No service or credentials are used. */
public final class FixtureCheck {
    private static final JsonMapper JSON = new JsonMapper();
    private static final String SOURCE = "# 知隙检验夹具\n\n进程拥有独立的地址空间。\n\n同一进程的线程共享地址空间。";
    private static final List<Item> ITEMS = List.of(
            new Item("进程地址空间", "不同进程如何隔离各自的地址空间？", "进程各有独立的地址空间", "进程拥有独立的地址空间。"),
            new Item("线程共享边界", "同一进程内的线程共享什么？", "同一进程内的线程共享地址空间", "同一进程的线程共享地址空间。"));

    public record Item(String title, String prompt, String requirement, String sourceQuote) {}
    public record Verified(SourceEvidence source, SourceEvidence answer, String status, String detail) {}
    private record Decision(String status, String detail) {}

    private static final List<List<String>> FOLLOW_UPS = List.of(
            List.of("请补充：不同进程的地址空间是什么关系？", "假设有两个进程，请说明它们各自使用的地址空间。"),
            List.of("请再判断：同一进程中的线程如何使用地址空间？", "同一进程中有两个线程，请具体说明它们的地址空间关系。"));

    public static String followUp(String mainPrompt, int ordinal) {
        if (ordinal < 1 || ordinal > 2) throw new IllegalArgumentException("Invalid follow-up number");
        for (int i = 0; i < ITEMS.size(); i++) {
            if (ITEMS.get(i).prompt().equals(mainPrompt)) return FOLLOW_UPS.get(i).get(ordinal - 1);
        }
        throw new IllegalArgumentException("Unknown question");
    }

    public static boolean declines(String answer) {
        return List.of("不会", "我不会", "不知道", "我不知道", "答不上来")
                .contains(answer.strip().replaceFirst("[。.!！]+$", "").strip());
    }

    private static Decision decide(Item item, String answer) {
        String text = answer.strip().replaceFirst("[。.!！]+$", "").strip();
        boolean first = item == ITEMS.get(0);
        if (declines(answer)) return new Decision("INCOMPLETE", "已记录为待巩固，本项不再追问。");
        if (text.equals(item.requirement()) || text.equals(item.sourceQuote().replaceFirst("[。.!！]+$", ""))
                || (first && List.of("不同进程拥有独立的地址空间", "不同进程各有独立的地址空间").contains(text))
                || (!first && List.of("同一进程中的线程共享地址空间", "同一进程内线程共享地址空间").contains(text)))
            return new Decision("SUPPORTED", "回答正确，涵盖了该知识点。");
        if (first && text.equals("进程有地址空间")) return new Decision("INCOMPLETE", "回答提到了地址空间，但没有说明不同进程的地址空间相互独立。");
        if (!first && text.equals("线程共享资源")) return new Decision("INCOMPLETE", "回答提到了资源共享，但没有明确指出同一进程内的线程共享地址空间。");
        if (first && List.of("不同进程共享同一个地址空间", "进程没有独立的地址空间", "进程不拥有独立的地址空间").contains(text))
            return new Decision("INCORRECT", "不同进程拥有各自独立的地址空间。");
        if (!first && List.of("同一进程内的线程各有独立的地址空间", "同一进程的线程不共享地址空间").contains(text))
            return new Decision("INCORRECT", "同一进程内的线程共享地址空间。");
        return new Decision("UNCERTAIN", "本地规则无法判断这句回答。请对照资料，核对地址空间的独立或共享关系。");
    }
    private final UnaryOperator<ModelPort> adapter;

    public FixtureCheck(UnaryOperator<ModelPort> adapter) {
        this.adapter = java.util.Objects.requireNonNull(adapter);
    }

    private static void requireFixture(String markdown) {
        if (markdown == null || !markdown.replace("\r\n", "\n").stripTrailing().equals(SOURCE))
            throw new IllegalArgumentException("Unsupported fixture");
    }

    public List<Item> prepare(String markdown) {
        requireFixture(markdown);
        for (Item item : ITEMS) {
            var workflow = workflow(item);
            var point = workflow.extract(markdown);
            if (!point.title().equals(item.title()) || !point.evidence().quote().equals(item.sourceQuote())
                    || !workflow.question(point).text().equals(item.prompt())) throw new IllegalArgumentException("Invalid question");
        }
        return ITEMS;
    }

    public Verified evaluate(String markdown, String prompt, String requirement, String confirmedAnswer) {
        requireFixture(markdown);
        Item item = ITEMS.stream().filter(value -> value.requirement().equals(requirement)
                && (value.prompt().equals(prompt) || FOLLOW_UPS.get(ITEMS.indexOf(value)).contains(prompt)))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("Unsupported fixture question"));
        if (confirmedAnswer == null || confirmedAnswer.isBlank()) throw new IllegalArgumentException("Answer is required");
        int start = markdown.indexOf(item.sourceQuote());
        var source = new SourceEvidence(start, start + item.sourceQuote().length(), item.sourceQuote());
        source.verify(markdown);
        var point = new MarkdownCheckWorkflow.KnowledgePoint(item.title(), source);
        var question = new MarkdownCheckWorkflow.Question(prompt, point);
        var result = workflow(item).evaluate(question, confirmedAnswer);
        var expected = decide(item, confirmedAnswer);
        if (!expected.status().equals(result.status()) || !expected.detail().equals(result.detail())
                || !confirmedAnswer.equals(result.answerEvidence().quote()))
            throw new IllegalArgumentException("Unsupported evaluation");
        return new Verified(source, result.answerEvidence(), result.status(), result.detail());
    }

    private MarkdownCheckWorkflow workflow(Item item) {
        return new MarkdownCheckWorkflow(adapter.apply(raw -> {
            var input = JSON.readTree(raw);
            String task = input.path("task").stringValue("");
            String data = input.path("data").stringValue("");
            var output = JSON.createObjectNode();
            if ("EXTRACT".equals(task)) {
                int start = data.indexOf(item.sourceQuote());
                if (start < 0) throw new IllegalArgumentException("Fixture source missing");
                output.put("title", item.title()).put("start", start).put("end", start + item.sourceQuote().length())
                        .put("quote", item.sourceQuote());
            } else if ("QUESTION".equals(task)) {
                output.put("question", item.prompt());
            } else if ("EVALUATE".equals(task)) {
                String answer = JSON.readTree(data).path("confirmedAnswer").stringValue("");
                var decision = decide(item, answer);
                output.put("status", decision.status()).put("detail", decision.detail())
                        .put("start", 0).put("end", answer.length()).put("quote", answer);
            } else throw new IllegalArgumentException("Unknown fixture task");
            return output.toString();
        }));
    }
}
