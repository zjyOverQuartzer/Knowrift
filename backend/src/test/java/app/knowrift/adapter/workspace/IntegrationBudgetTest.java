package app.knowrift.adapter.workspace;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class IntegrationBudgetTest {
    @Test void blocksRepeatOverdraftAndTornLedger(@TempDir Path dir) throws Exception {
        var ledger = dir.resolve("test.jsonl");
        IntegrationBudget.reserve(ledger,"one",4_950_000);
        assertThrows(IOException.class, () -> IntegrationBudget.reserve(ledger,"one",1));
        assertThrows(IOException.class, () -> IntegrationBudget.reserve(ledger,"two",50_001));
        IntegrationBudget.reserve(ledger,"two",50_000);
        assertThrows(IOException.class, () -> IntegrationBudget.reserve(ledger,"three",1));
        java.nio.file.Files.writeString(ledger,"{");
        assertThrows(IOException.class, () -> IntegrationBudget.reserve(ledger,"four",1));
    }
}
