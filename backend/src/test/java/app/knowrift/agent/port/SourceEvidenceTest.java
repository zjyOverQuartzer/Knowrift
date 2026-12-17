package app.knowrift.agent.port;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class SourceEvidenceTest {
    @Test void acceptsOnlyExactQuoteAtItsDeclaredOffsets() {
        String source = "资料😀进程拥有地址空间";
        int start = source.indexOf("进程");
        assertDoesNotThrow(() -> new SourceEvidence(start, source.length(), "进程拥有地址空间").verify(source));
        assertThrows(IllegalArgumentException.class,
                () -> new SourceEvidence(start, source.length(), "进程共享地址空间").verify(source));
        assertThrows(IllegalArgumentException.class,
                () -> new SourceEvidence(0, source.length() + 1, "资料").verify(source));
    }
}
