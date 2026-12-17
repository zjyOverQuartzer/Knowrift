package app.knowrift.adapter.workspace;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import tools.jackson.databind.json.JsonMapper;

/** Shared first-release integration reservations. No automatic refunds, including on timeout. */
final class IntegrationBudget {
    static final long LIMIT = 5_000_000L; // micro-CNY
    static final long FLASH_HOLD = 50_000L; // 16,384 input x 2 + 512 output x 8 < 50,000
    private static final JsonMapper JSON = new JsonMapper();

    static synchronized void reserve(Path file, String id, long amount) throws IOException {
        if (id == null) throw new IOException("INVALID_RESERVATION");
        access(file, id, amount);
    }

    static synchronized long remaining(Path file) throws IOException {
        return access(file, null, 0);
    }

    private static long access(Path file, String id, long amount) throws IOException {
        if (id != null && (amount <= 0 || !id.matches("[A-Za-z0-9._-]{1,96}"))) throw new IOException("INVALID_RESERVATION");
        try (var channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ,
                StandardOpenOption.WRITE, java.nio.file.LinkOption.NOFOLLOW_LINKS);
             var lock = channel.lock()) {
            if (channel.size() > 1_000_000) throw new IOException("LEDGER_INVALID");
            var bytes = ByteBuffer.allocate((int)channel.size());
            while (bytes.hasRemaining()) if (channel.read(bytes) < 0) throw new IOException("LEDGER_INVALID");
            String existing = new String(bytes.array(), StandardCharsets.UTF_8);
            if (!existing.isEmpty() && !existing.endsWith("\n")) throw new IOException("LEDGER_INVALID");
            long remaining = LIMIT;
            var ids = new HashSet<String>();
            for (String line : existing.lines().toList()) {
                var record = JSON.readTree(line);
                var held = record.path("reservedMicroCny");
                String key = record.path("id").stringValue("");
                if (key.isEmpty() || !ids.add(key) || !held.isIntegralNumber() || !held.canConvertToLong()
                        || held.asLong() <= 0 || held.asLong() > remaining) throw new IOException("LEDGER_INVALID");
                remaining -= held.asLong();
            }
            if (id == null) return remaining;
            if (ids.contains(id)) throw new IOException("ALREADY_RESERVED");
            if (amount > remaining) throw new IOException("BUDGET_EXHAUSTED");
            var entry = JSON.createObjectNode().put("id",id).put("reservedMicroCny",amount)
                    .put("reservedAt",System.currentTimeMillis());
            var encoded = StandardCharsets.UTF_8.encode(entry.toString() + "\n");
            while (encoded.hasRemaining()) channel.write(encoded);
            channel.force(true);
            return remaining - amount;
        }
    }
}
