package app.knowrift.architecture;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Compile fixtures outside target/classes. Even an illegal fixture must compile before it is evidence. */
class ArchitectureRulesTest {
    private static final String ROOT = "app.knowrift.";
    private static final List<Source> LEGAL = List.of(
            new Source("shared.Identity", "record Identity(String value) {}"),
            new Source("session.api.SessionCommands", "interface SessionCommands { void advance(); }"),
            new Source("session.api.savepoint.SavedSessionQuery",
                    "interface SavedSessionQuery { String read(app.knowrift.shared.Identity id); }"),
            new Source("reporting.internal.application.Summary",
                    "class Summary { app.knowrift.session.api.savepoint.SavedSessionQuery query; }"),
            new Source("session.port.Store", "interface Store {}"),
            new Source("session.port.SavedAnswer", "record SavedAnswer(String text) {}"),
            new Source("session.port.AnswerReader",
                    "interface AnswerReader { SavedAnswer load(app.knowrift.shared.Identity id); }"),
            new Source("assessment.api.Result", "record Result(app.knowrift.shared.Identity id) {}"),
            new Source("assessment.internal.domain.Score", "class Score {}"),
            new Source("assessment.internal.application.Evaluator",
                    "class Evaluator { app.knowrift.assessment.api.Result result; }"),
            new Source("session.internal.domain.Policy", "class Policy { app.knowrift.shared.Identity id; }"),
            new Source("session.internal.application.Service",
                    "class Service { app.knowrift.assessment.api.Result result;"
                    + " app.knowrift.session.internal.domain.Policy policy; app.knowrift.session.port.Store store; }"),
            new Source("adapter.session.sqlite.StoreImpl",
                    "class StoreImpl implements app.knowrift.session.port.Store { java.sql.Connection db; }"),
            new Source("adapter.agent.springai.Model",
                    "class Model { org.springframework.ai.chat.model.ChatModel model; }"));
    private static final List<Violation> ILLEGAL = List.of(
            new Violation("DEP-01", "session.internal.application.Shortcut", "assessment.internal.domain.Score",
                    "class Shortcut { app.knowrift.assessment.internal.domain.Score score; }"),
            new Violation("DEP-02", "session.internal.application.Coupled", "adapter.session.sqlite.StoreImpl",
                    "class Coupled { app.knowrift.adapter.session.sqlite.StoreImpl store; }"),
            new Violation("DEP-03", "assessment.api.Leak", "assessment.internal.domain.Score",
                    "interface Leak { java.util.List<app.knowrift.assessment.internal.domain.Score> get(); }"),
            new Violation("DEP-03", "assessment.api.Param", "assessment.internal.domain.Score",
                    "interface Param { void set(app.knowrift.assessment.internal.domain.Score[] values); }"),
            new Violation("DEP-03", "session.port.ExposedPolicy", "session.internal.domain.Policy",
                    "interface ExposedPolicy { java.util.List<app.knowrift.session.internal.domain.Policy> load(); }"),
            new Violation("DEP-04", "session.internal.application.Jdbc", "java.sql.Connection",
                    "class Jdbc { java.sql.Connection connection; }"),
            new Violation("DEP-04", "session.internal.application.Pool", "javax.sql.DataSource",
                    "class Pool { javax.sql.DataSource source; }"),
            new Violation("DEP-05", "agent.internal.application.Provider", "org.springframework.ai.chat.model.ChatModel",
                    "class Provider { org.springframework.ai.chat.model.ChatModel model; }"),
            new Violation("DEP-06", "session.internal.domain.Reversed", "session.internal.application.Service",
                    "class Reversed { app.knowrift.session.internal.application.Service service; }"),
            new Violation("DEP-07", "shared.Intruder", "session.api.SessionCommands",
                    "class Intruder { app.knowrift.session.api.SessionCommands commands; }"),
            new Violation("DEP-08", "assessment.api.Cycle", "session.api.SessionCommands",
                    "interface Cycle { app.knowrift.session.api.SessionCommands previous(); }"),
            new Violation("DEP-09", "assessment.internal.application.Advance", "session.api.SessionCommands",
                    "class Advance { void call(app.knowrift.session.api.SessionCommands c) { c.advance(); } }"),
            new Violation("DEP-10", "reporting.internal.application.Mutate", "session.api.SessionCommands",
                    "class Mutate { void call(app.knowrift.session.api.SessionCommands c) { c.advance(); } }"),
            new Violation("DEP-10", "reporting.internal.application.DirectStore", "session.port.Store",
                    "class DirectStore { app.knowrift.session.port.Store store; }"));

    @TempDir
    static Path fixtures;

    record Source(String name, String declaration) {
        Path classFile() {
            return fixtures.resolve((ROOT + name).replace('.', '/') + ".class");
        }

        Path write() throws IOException {
            String qualified = ROOT + name;
            int dot = qualified.lastIndexOf('.');
            var path = fixtures.resolve(qualified.replace('.', '/') + ".java");
            Files.createDirectories(path.getParent());
            return Files.writeString(path, "package " + qualified.substring(0, dot) + "; public " + declaration);
        }
    }

    record Violation(String rule, String from, String to, String declaration) {
        Source source() {
            return new Source(from, declaration);
        }

        @Override
        public String toString() {
            return rule + " " + from + " -> " + to;
        }
    }

    @BeforeAll
    static void compile() throws IOException {
        var args = new ArrayList<>(List.of("--release", "17", "-proc:none", "-encoding", "UTF-8",
                "-d", fixtures.toString(), "-classpath", System.getProperty("java.class.path")));
        for (Source sample : LEGAL) {
            args.add(sample.write().toString());
        }
        for (Violation violation : ILLEGAL) {
            args.add(violation.source().write().toString());
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)));
    }

    private static List<Path> validClasses() {
        return new ArrayList<>(LEGAL.stream().map(Source::classFile).toList());
    }

    @Test
    void allAllowedDirectionsPassTogether() {
        var issues = ArchitectureRules.inspect(new ClassFileImporter().importPaths(validClasses()));
        assertTrue(issues.isEmpty(), issues::toString);
        System.out.println("ALLOWED " + LEGAL.stream().map(Source::name).toList());
    }

    static List<Violation> illegalEdges() {
        return ILLEGAL;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("illegalEdges")
    void rejectsEachViolationInIsolation(Violation violation) {
        var paths = validClasses();
        paths.add(violation.source().classFile());
        var issues = ArchitectureRules.inspect(new ClassFileImporter().importPaths(paths));
        String diagnostic = issues.stream().filter(message -> message.startsWith(violation.rule())
                && message.contains(ROOT + violation.from()) && message.contains(violation.to()))
                .findFirst().orElseThrow(() -> new AssertionError("Expected " + violation + ", got " + issues));
        System.out.println("REJECTED " + diagnostic);
    }
}
