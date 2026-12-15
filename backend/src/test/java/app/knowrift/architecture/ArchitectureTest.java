package app.knowrift.architecture;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArchitectureTest {
    @Test
    void productionBytecodeRespectsBoundaries() {
        var path = Path.of(System.getProperty("production.classes", "target/classes"));
        var production = new ClassFileImporter().importPath(path);
        assertFalse(production.isEmpty(), "No production classes in " + path);
        var problems = ArchitectureRules.inspect(production);
        assertTrue(problems.isEmpty(), () -> String.join(System.lineSeparator(), problems));
    }
}
