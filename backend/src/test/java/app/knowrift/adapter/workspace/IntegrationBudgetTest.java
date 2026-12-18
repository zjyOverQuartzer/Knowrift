package app.knowrift.adapter.workspace;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class IntegrationBudgetTest {
    @Test void reservesExactRemainingAndRejectsOneMicroCnyOver(@TempDir Path dir) throws Exception {
        var ledger = dir.resolve("exact.jsonl");
        assertEquals(IntegrationBudget.LIMIT, IntegrationBudget.remaining(ledger));
        IntegrationBudget.reserve(ledger, "exact", IntegrationBudget.LIMIT);
        assertEquals(0L, IntegrationBudget.remaining(ledger));
        assertThrows(IOException.class, () -> IntegrationBudget.reserve(ledger, "over", 1));
        assertThrows(IOException.class, () -> IntegrationBudget.reserve(ledger, "over", IntegrationBudget.LIMIT));
        assertEquals(0L, IntegrationBudget.remaining(ledger));

        var split = dir.resolve("split.jsonl");
        IntegrationBudget.reserve(split, "first", IntegrationBudget.LIMIT - IntegrationBudget.FLASH_HOLD);
        assertEquals(IntegrationBudget.FLASH_HOLD, IntegrationBudget.remaining(split));
        assertThrows(IOException.class, () -> IntegrationBudget.reserve(split, "too-much", IntegrationBudget.FLASH_HOLD + 1));
        IntegrationBudget.reserve(split, "last", IntegrationBudget.FLASH_HOLD);
        assertEquals(0L, IntegrationBudget.remaining(split));
    }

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
