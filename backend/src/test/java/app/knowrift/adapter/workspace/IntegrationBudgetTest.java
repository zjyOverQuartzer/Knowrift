package app.knowrift.adapter.workspace;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class IntegrationBudgetTest {
    @Test void raisingDisablingAndRestoringLimitPreserveSharedReservations(@TempDir Path dir) throws Exception {
        var ledger=dir.resolve("budget.jsonl");
        IntegrationBudget.reserve(ledger,"first",4_950_000);
        assertEquals(5_050_000, IntegrationBudget.setLimit(ledger,10_000_000).remaining());
        IntegrationBudget.reserve(ledger,"second",5_050_000);
        assertEquals(0, IntegrationBudget.status(ledger).remaining());
        assertThrows(IOException.class, () -> IntegrationBudget.reserve(ledger,"blocked",50_000));

        IntegrationBudget.setLimit(ledger,0);
        IntegrationBudget.reserve(ledger,"unlimited",50_000);
        assertEquals(0, IntegrationBudget.status(ledger).limit());
        assertEquals(10_050_000, IntegrationBudget.status(ledger).reserved());
        assertThrows(IOException.class, () -> IntegrationBudget.reserve(ledger,"unlimited",50_000));

        assertEquals(0, IntegrationBudget.setLimit(ledger,5_000_000).remaining());
        assertThrows(IOException.class, () -> IntegrationBudget.reserve(ledger,"still-blocked",50_000));
        assertEquals(10_050_000, IntegrationBudget.status(ledger).reserved());
        assertThrows(IOException.class, () -> IntegrationBudget.setLimit(ledger,-1));
        assertThrows(IOException.class, () -> IntegrationBudget.setLimit(ledger,55_555));
        assertEquals(5_000_000, IntegrationBudget.status(ledger).limit());
    }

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
