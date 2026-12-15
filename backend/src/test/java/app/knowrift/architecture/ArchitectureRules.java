package app.knowrift.architecture;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.library.dependencies.SlicesRuleDefinition;
import java.lang.module.ModuleFinder;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/** Direct bytecode dependencies. Event delivery is not a reverse compile-time dependency. */
final class ArchitectureRules {
    private static final String ROOT = "app.knowrift.";
    private static final Map<String, Set<String>> BUSINESS = Map.ofEntries(
            Map.entry("session", Set.of("assessment", "knowledge", "materials", "speech", "settings")),
            Map.entry("assessment", Set.of()),
            Map.entry("knowledge", Set.of("materials", "settings")),
            Map.entry("retrieval", Set.of("materials", "settings")),
            Map.entry("agent", Set.of("retrieval", "settings", "personalization")),
            Map.entry("speech", Set.of("settings", "runtime")),
            Map.entry("materials", Set.of("settings", "runtime")),
            Map.entry("runtime", Set.of()),
            Map.entry("settings", Set.of()),
            Map.entry("personalization", Set.of("settings")),
            Map.entry("reporting", Set.of("session", "settings")));
    private static final Set<String> INFRASTRUCTURE = Set.of("bootstrap", "transport", "adapter", "shared");
    private static final Set<String> JDK = ModuleFinder.ofSystem().findAll().stream()
            .flatMap(module -> module.descriptor().packages().stream()).collect(Collectors.toSet());

    private ArchitectureRules() {}

    static Set<String> inspect(JavaClasses classes) {
        var problems = new TreeSet<String>();
        for (JavaClass origin : classes) {
            String module = module(origin);
            if (!BUSINESS.containsKey(module) && !INFRASTRUCTURE.contains(module)) {
                problems.add("DEP-10 Unknown module: " + origin.getName() + " -> " + ROOT);
            }
            for (var dependency : origin.getDirectDependenciesFromSelf()) {
                JavaClass target = dependency.getTargetClass();
                check(origin, target.isArray() ? target.getBaseComponentType() : target, problems);
            }
        }

        var cycles = SlicesRuleDefinition.slices().matching(ROOT + "(*)..")
                .should().beFreeOfCycles().evaluate(classes);
        for (String detail : cycles.getFailureReport().getDetails()) {
            problems.add("DEP-08 " + detail);
        }
        return problems;
    }

    private static void check(JavaClass from, JavaClass to, Set<String> problems) {
        String source = module(from);
        String target = module(to);
        String edge = " " + from.getName() + " -> " + to.getName();
        boolean business = BUSINESS.containsKey(source);
        boolean cross = !source.equals(target);
        boolean jdk = to.isPrimitive() || JDK.contains(to.getPackageName());

        if (cross && inLayer(to, "internal")) {
            problems.add("DEP-01" + edge);
        }
        if (business && target.equals("adapter")) {
            problems.add("DEP-02" + edge);
        }
        // A port may use its own records but must not expose internal entities to adapters.
        if ((inLayer(from, "api") && (inLayer(to, "internal") || inLayer(to, "port")))
                || (inLayer(from, "port") && inLayer(to, "internal"))) {
            problems.add("DEP-03" + edge);
        }
        if (business && (in(to, "java.sql") || in(to, "javax.sql")
                || in(to, "org.sqlite") || in(to, "org.springframework.jdbc"))) {
            problems.add("DEP-04" + edge);
        }
        if (business && in(to, "org.springframework.ai")) {
            problems.add("DEP-05" + edge);
        }
        if (inLayer(from, "internal.domain") && !jdk && !target.equals("shared")
                && (cross || !inLayer(to, "internal.domain"))) {
            problems.add("DEP-06" + edge);
        }
        if (source.equals("shared") && cross && !jdk) {
            problems.add("DEP-07" + edge);
        }
        if (source.equals("assessment") && target.equals("session")) {
            problems.add("DEP-09" + edge);
        }
        if (business && cross && !target.isEmpty() && !target.equals("shared")
                && (!inLayer(to, "api") || !BUSINESS.get(source).contains(target))) {
            problems.add("DEP-10" + edge);
        }
        // Reporting reads committed savepoints. Session commands are not part of that API.
        if (source.equals("reporting") && target.equals("session") && !inLayer(to, "api.savepoint")) {
            problems.add("DEP-10" + edge);
        }
        if (source.equals("transport") && BUSINESS.containsKey(target) && !inLayer(to, "api")) {
            problems.add("DEP-10" + edge);
        }
    }

    private static String module(JavaClass type) {
        String pkg = type.getPackageName();
        return pkg.startsWith(ROOT) ? pkg.substring(ROOT.length()).split("\\.", 2)[0] : "";
    }

    private static boolean inLayer(JavaClass type, String layer) {
        return in(type, ROOT + module(type) + "." + layer);
    }

    private static boolean in(JavaClass type, String pkg) {
        return type.getPackageName().equals(pkg) || type.getPackageName().startsWith(pkg + ".");
    }
}
