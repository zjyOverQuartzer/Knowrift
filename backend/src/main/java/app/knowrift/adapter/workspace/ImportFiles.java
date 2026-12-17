package app.knowrift.adapter.workspace;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import tools.jackson.databind.json.JsonMapper;

final class ImportFiles {
    private static final int MAX_BYTES = 10_000_000;
    private static final Pattern ID = Pattern.compile("[0-9a-f]{32}");
    private static final Pattern HEADING = Pattern.compile("^ {0,3}(#{1,6})[ \\t]+");
    private static final Pattern IMAGE = Pattern.compile("!\\s*\\[|<img\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern FENCE = Pattern.compile("^ {0,3}(" + (char) 96 + "{3,}|~{3,})");
    private static final Pattern END_OF_LINE = Pattern.compile("\\r\\n|\\r|\\n");
    private final Path root;
    private final Path inbox;
    private final byte[] key;
    private final JsonMapper json;

    record Manifest(String projectId, String displayName, int byteCount, String sha256) {}
    record Title(int start, int end) {}
    record Part(int lineStart, int lineEnd, int start, int end, Title[] headings) {}
    record Parsed(String text, List<Part> fragments, String reason) {}

    ImportFiles(Path workspace, String instance, String token, JsonMapper json) {
        root = workspace.resolve("materials");
        inbox = workspace.resolve("material-inbox").resolve(instance);
        key = HexFormat.of().parseHex(token);
        this.json = json;
    }

    Manifest authorize(String project, String ref) throws IOException {
        var parts = ref.split("\\.", -1);
        if (parts.length != 2 || !ID.matcher(parts[0]).matches() || !parts[1].matches("[0-9a-f]{64}")) {
            throw new IOException("Invalid reference");
        }
        var data = read(inbox, parts[0] + ".json", 4096);
        var signature = sign(parts[0], data);
        if (!MessageDigest.isEqual(signature, HexFormat.of().parseHex(parts[1]))) {
            throw new IOException("Invalid signature");
        }
        var manifest = json.readValue(data, Manifest.class);
        if (!project.equals(manifest.projectId()) || manifest.displayName() == null
                || !manifest.displayName().toLowerCase(java.util.Locale.ROOT).matches(".+\\.(md|markdown|pdf|doc|docx)")
                || manifest.displayName().contains("/") || manifest.displayName().contains("\\")
                || manifest.byteCount() < 1 || manifest.byteCount() > MAX_BYTES
                || manifest.sha256() == null || !manifest.sha256().matches("[0-9a-f]{64}")) {
            throw new IOException("Invalid manifest");
        }
        return manifest;
    }

    byte[] sign(String id, byte[] manifest) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update(id.getBytes(StandardCharsets.US_ASCII));
            mac.update((byte) 0);
            return mac.doFinal(manifest);
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException(error);
        }
    }

    byte[] verifyStaged(String ref, Manifest manifest) throws IOException {
        var bytes = read(inbox, ref.substring(0, 32) + ".md", MAX_BYTES);
        if (bytes.length != manifest.byteCount() || !sha(bytes).equals(manifest.sha256())) {
            throw new IOException("Source copy differs");
        }
        return bytes;
    }

    void persist(String revision, byte[] bytes) throws IOException {
        Files.createDirectories(root);
        if (!root.toRealPath().equals(root.toAbsolutePath().normalize())) {
            throw new IOException("Material path resolves outside the workspace");
        }
        var staged = root.resolve(revision + ".pending");
        var target = root.resolve(revision + ".md");
        try {
            try (var out = java.nio.channels.FileChannel.open(staged, java.nio.file.StandardOpenOption.CREATE_NEW,
                    java.nio.file.StandardOpenOption.WRITE)) {
                var data = ByteBuffer.wrap(bytes);
                while (data.hasRemaining()) out.write(data);
                out.force(true);
            }
            if (!Arrays.equals(bytes, read(root, staged.getFileName().toString(), MAX_BYTES))) {
                throw new IOException("Staged copy differs");
            }
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Material already exists");
            Files.move(staged, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    void recover(java.util.Set<String> inventory) throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
        if (!root.toRealPath().equals(root.toAbsolutePath().normalize()) || !Files.isDirectory(root)) return;
        try (var candidates = Files.newDirectoryStream(root)) {
            for (var path : candidates) {
                var name = path.getFileName().toString();
                if (!name.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}\\.(md|pending)")) continue;
                if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) &&
                        (name.endsWith(".pending") || !inventory.contains(name.substring(0, 36)))) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    void discardManaged(String revision) {
        try {
            Files.deleteIfExists(root.resolve(revision + ".md"));
        } catch (IOException ignored) {
            // A failed transaction leaves no database reference to this copy.
        }
    }

    void discardStaged(String ref) {
        try {
            Files.deleteIfExists(inbox.resolve(ref.substring(0, 32) + ".json"));
            Files.deleteIfExists(inbox.resolve(ref.substring(0, 32) + ".md"));
        } catch (IOException ignored) {
            // The durable copy and registered task do not depend on cleaning the inbox.
        }
    }

    byte[] readManaged(String revision, int size, String hash) throws IOException {
        var bytes = read(root, revision + ".md", MAX_BYTES);
        if (bytes.length != size || !sha(bytes).equals(hash)) throw new IOException("Managed copy differs");
        return bytes;
    }

    private static byte[] read(Path dir, String name, int limit) throws IOException {
        var path = dir.resolve(name);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                || !path.toRealPath().equals(path.toAbsolutePath().normalize())) throw new IOException("Invalid file");
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            var bytes = input.readNBytes(limit + 1);
            if (bytes.length > limit) throw new IOException("File exceeds size limit");
            return bytes;
        }
    }

    static String sha(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (GeneralSecurityException error) {
            throw new IllegalStateException(error);
        }
    }

    static String decode(byte[] bytes) throws IOException {
        var text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        return text.startsWith("\uFEFF") ? text.substring(1) : text;
    }

    static Parsed parse(byte[] bytes) throws IOException {
        var text = decode(bytes);
        if (text.isBlank() || text.indexOf('\0') >= 0) {
            return new Parsed("", List.of(), "EMPTY_OR_INVALID_MARKDOWN");
        }
        var separator = END_OF_LINE.matcher(text);
        var headings = new Title[6];
        var fragments = new ArrayList<Part>();
        var images = new ArrayList<Integer>();
        int imageCount = 0;
        int sectionStart = 0;
        int sectionLine = 1;
        int start = 0;
        int line = 1;
        char fence = 0;
        int fenceLength = 0;
        var fenceMatch = FENCE.matcher(text);
        var heading = HEADING.matcher(text);
        var image = IMAGE.matcher(text);
        while (start < text.length()) {
            var separated = separator.find();
            var end = separated ? separator.start() : text.length();
            if (fenceMatch.region(start, end).lookingAt()) {
                var delimiter = fenceMatch.start(1);
                var length = fenceMatch.end(1) - delimiter;
                if (fence == 0) {
                    fence = text.charAt(delimiter);
                    fenceLength = length;
                } else if (text.charAt(delimiter) == fence && length >= fenceLength
                        && isBlank(text, fenceMatch.end(), end)) {
                    fence = 0;
                }
            } else if (fence == 0) {
                if (image.region(start, end).find()) {
                    imageCount++;
                    if (images.size() < 50) images.add(line);
                }
                if (heading.region(start, end).lookingAt() && !isBlank(text, heading.end(), end)) {
                    add(fragments, headings, text, sectionStart, start, sectionLine, line - 1);
                    sectionStart = start;
                    sectionLine = line;
                    int level = heading.end(1) - heading.start(1) - 1;
                    var titleStart = heading.end();
                    var titleEnd = end;
                    while (titleStart < titleEnd && Character.isWhitespace(text.charAt(titleStart))) titleStart++;
                    while (titleEnd > titleStart && Character.isWhitespace(text.charAt(titleEnd - 1))) titleEnd--;
                    var tail = titleEnd;
                    while (tail > titleStart && text.charAt(tail - 1) == '#') tail--;
                    if (tail > titleStart && tail < titleEnd && Character.isWhitespace(text.charAt(tail - 1))) {
                        titleEnd = tail;
                        while (titleEnd > titleStart && Character.isWhitespace(text.charAt(titleEnd - 1))) titleEnd--;
                    }
                    Arrays.fill(headings, level, headings.length, null);
                    headings[level] = new Title(titleStart, titleEnd);
                }
            }
            start = separated ? separator.end() : text.length();
            line++;
        }
        add(fragments, headings, text, sectionStart, text.length(), sectionLine, line - 1);
        var reason = images.isEmpty() ? null : "IMAGE_REFERENCES_UNPROCESSED:" + images
                + (imageCount == images.size() ? "" : "+" + (imageCount - images.size()));
        return new Parsed(text, fragments, reason);
    }

    private static boolean isBlank(String text, int start, int end) {
        for (int i = start; i < end; i++) if (!Character.isWhitespace(text.charAt(i))) return false;
        return true;
    }

    private static void add(List<Part> out, Title[] headings, String source,
                            int start, int end, int lineStart, int lineEnd) {
        if (!isBlank(source, start, end)) out.add(new Part(lineStart, lineEnd, start, end, headings.clone()));
    }

    static int[] lineOffsets(String text, int first, int last) throws IOException {
        var lines = END_OF_LINE.matcher(text);
        int start = 0;
        for (int line = 1; line < first; line++) {
            if (!lines.find()) throw new IOException("Invalid starting line");
            start = lines.end();
        }
        for (int line = first; line <= last; line++) {
            if (!lines.find()) {
                if (line != last) throw new IOException("Invalid ending line");
                return new int[]{start, text.length()};
            }
        }
        return new int[]{start, lines.end()};
    }
    void clearKey() { Arrays.fill(key, (byte) 0); }
}
