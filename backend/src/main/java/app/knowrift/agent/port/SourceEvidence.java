package app.knowrift.agent.port;

import java.util.Objects;

/**
 * A candidate quote checked against the exact supplied text. Offsets use Java UTF-16
 * indices, as do String.substring and the desktop text bridge.
 */
public record SourceEvidence(int start, int end, String quote) {
    public SourceEvidence {
        Objects.requireNonNull(quote, "quote");
        if (start < 0 || end <= start || quote.isBlank()) {
            throw new IllegalArgumentException("Invalid evidence range");
        }
    }

    public void verify(String source) {
        Objects.requireNonNull(source, "source");
        if (end > source.length() || !source.substring(start, end).equals(quote)) {
            throw new IllegalArgumentException("Evidence does not match source");
        }
    }
}
