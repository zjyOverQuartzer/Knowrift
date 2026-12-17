package app.knowrift.agent;

import app.knowrift.agent.internal.application.MarkdownCheckWorkflow;
import app.knowrift.agent.port.ModelPort;
import app.knowrift.agent.port.SourceEvidence;

/** One selected, authorized fragment. Only verified candidates leave the workflow. */
public final class ShortMarkdownCheck {
    private final MarkdownCheckWorkflow workflow;
    private final MarkdownCheckWorkflow.Question question;

    public ShortMarkdownCheck(ModelPort model, String fragment) {
        workflow = new MarkdownCheckWorkflow(model);
        var point = workflow.extract(fragment);
        question = workflow.question(point);
    }

    public String prompt() { return question.text(); }
    public ShortMarkdownCheck(ModelPort model, String fragment, String title, String prompt) {
        workflow = new MarkdownCheckWorkflow(model);
        var evidence = new SourceEvidence(0, fragment.length(), fragment);
        question = new MarkdownCheckWorkflow.Question(prompt, new MarkdownCheckWorkflow.KnowledgePoint(title, evidence));
    }
    public String title() { return question.point().title(); }
    public String followUp(String answer, String status) {
        return workflow.followUp(question,answer,status);
    }

    public String retest() {
        return workflow.retest(question);
    }

    public static String summary(ModelPort model, String outcomes) {
        return new MarkdownCheckWorkflow(model).summary(outcomes);
    }
    public SourceEvidence source() { return question.point().evidence(); }
    public record Result(String status, String detail, SourceEvidence evidence) {}
    public record KnowledgePoint(String title, SourceEvidence evidence) {}
    public record GeneratedQuestion(String text, KnowledgePoint point) {}

    public static java.util.List<KnowledgePoint> extractAll(ModelPort model, String source) {
        return new MarkdownCheckWorkflow(model).extractAll(source).stream()
                .map(point -> new KnowledgePoint(point.title(),point.evidence())).toList();
    }

    public static GeneratedQuestion question(ModelPort model, KnowledgePoint point) {
        var generated=new MarkdownCheckWorkflow(model).question(
                new MarkdownCheckWorkflow.KnowledgePoint(point.title(),point.evidence()));
        return new GeneratedQuestion(generated.text(),point);
    }

    public Result evaluate(String confirmedAnswer) {
        var evaluation = workflow.evaluate(question, confirmedAnswer);
        return new Result(evaluation.status(), evaluation.detail(), evaluation.answerEvidence());
    }
}
