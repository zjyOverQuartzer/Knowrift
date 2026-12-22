package app.knowrift.adapter.workspace;

import java.io.IOException;
import java.io.BufferedReader;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import tools.jackson.databind.json.JsonMapper;

/** Shared local reservation ledger. No automatic refunds, including on timeout. */
final class IntegrationBudget {
    static final long LIMIT = 5_000_000L; // micro-CNY
    static final long FLASH_HOLD = 50_000L; // 16,384 input x 2 + 512 output x 8 < 50,000
    private static final JsonMapper JSON = new JsonMapper();
    private static final long MAX_SAFE_INTEGER = 9_007_199_254_740_991L;
    record Status(long limit, long reserved) {
        long remaining() { return limit == 0 ? MAX_SAFE_INTEGER : Math.max(0, limit - reserved); }
    }

    static synchronized void reserve(Path file, String id, long amount) throws IOException {
        if (id == null) throw new IOException("INVALID_RESERVATION");
        access(file, id, amount, null);
    }

    static synchronized long remaining(Path file) throws IOException {
        return status(file).remaining();
    }

    static synchronized Status status(Path file) throws IOException {
        return access(file, null, 0, null);
    }

    static synchronized Status setLimit(Path file, long limit) throws IOException {
        if (!validLimit(limit)) throw new IOException("INVALID_BUDGET_LIMIT");
        return access(file, null, 0, limit);
    }

    private static boolean validLimit(long limit) {
        return limit >= 0 && limit <= MAX_SAFE_INTEGER && limit % 10_000 == 0;
    }

    private static long readLimit(Path file) throws IOException {
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) return LIMIT;
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 32)
            throw new IOException("BUDGET_SETTINGS_INVALID");
        try {
            long value = Long.parseLong(Files.readString(file, StandardCharsets.UTF_8).strip());
            if (validLimit(value)) return value;
        } catch (NumberFormatException ignored) {}
        throw new IOException("BUDGET_SETTINGS_INVALID");
    }

    private static void writeLimit(Path file, long limit) throws IOException {
        var temp = Files.createTempFile(file.getParent(), "budget-limit-", ".tmp");
        try {
            Files.writeString(temp, Long.toString(limit)+"\n", StandardCharsets.UTF_8, StandardOpenOption.WRITE);
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static Status access(Path file, String id, long amount, Long newLimit) throws IOException {
        if (id != null && (amount <= 0 || !id.matches("[A-Za-z0-9._-]{1,96}"))) throw new IOException("INVALID_RESERVATION");
        file=file.toAbsolutePath();
        Files.createDirectories(file.getParent());
        var settings=file.resolveSibling(file.getFileName()+".limit");
        try (var channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
             var lock = channel.lock()) {
            long size=channel.size();
            var last=ByteBuffer.allocate(1);
            if (size>0 && (channel.read(last,size-1)!=1 || last.get(0)!='\n')) throw new IOException("LEDGER_INVALID");
            // The channel owns the reader's lifetime and remains open for the append.
            var reader=new BufferedReader(Channels.newReader(channel, StandardCharsets.UTF_8.newDecoder(), -1));
            long reserved = 0;
            var ids = new HashSet<String>();
            for (String line; (line=reader.readLine())!=null; ) {
                var record = JSON.readTree(line);
                var held = record.path("reservedMicroCny");
                String key = record.path("id").stringValue("");
                if (key.isEmpty() || !ids.add(key) || !held.isIntegralNumber() || !held.canConvertToLong()
                        || held.asLong() <= 0 || held.asLong() > MAX_SAFE_INTEGER - reserved) throw new IOException("LEDGER_INVALID");
                reserved += held.asLong();
            }
            long limit;
            if (newLimit != null) {
                writeLimit(settings, newLimit);
                limit=newLimit;
            } else limit=readLimit(settings);
            var status=new Status(limit,reserved);
            if (id == null) return status;
            if (ids.contains(id)) throw new IOException("ALREADY_RESERVED");
            if (amount > status.remaining()) throw new IOException("BUDGET_EXHAUSTED");
            if (amount > MAX_SAFE_INTEGER - reserved) throw new IOException("LEDGER_INVALID");
            var entry = JSON.createObjectNode().put("id",id).put("reservedMicroCny",amount)
                    .put("reservedAt",System.currentTimeMillis());
            var encoded = StandardCharsets.UTF_8.encode(entry.toString() + "\n");
            channel.position(size);
            while (encoded.hasRemaining()) channel.write(encoded);
            channel.force(true);
            return new Status(limit,reserved+amount);
        }
    }
}
