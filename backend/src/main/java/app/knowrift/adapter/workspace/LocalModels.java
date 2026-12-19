package app.knowrift.adapter.workspace;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class LocalModels {
    private static final JsonMapper JSON = new JsonMapper();
    private static final Semaphore SLOT = new Semaphore(1, true);
    static final Path PYTHON = Path.of(System.getenv().getOrDefault("KNOWRIFT_LAB",
            "D:/Code/KnowriftLab"), ".venv", "Scripts", "python.exe").toAbsolutePath();

    static boolean document(String name) {
        return name.toLowerCase(Locale.ROOT).matches(".*\\.(docx?|pdf)");
    }

    static ImportFiles.Parsed parse(Path workspace, String name, byte[] bytes) throws IOException {
        if (!document(name)) return ImportFiles.parse(bytes);
        var result = run(workspace,name.substring(name.lastIndexOf('.')).toLowerCase(Locale.ROOT), bytes);
        var parsed = ImportFiles.parse(result.get("text").asString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var missing = result.get("missing");
        return missing.isEmpty() ? parsed : new ImportFiles.Parsed(parsed.text(),parsed.fragments(),"MISSING_PAGES:"+missing);
    }

    static List<String> ocr(Path workspace, List<byte[]> images) throws IOException {
        var encoded=images.stream().map(java.util.Base64.getEncoder()::encodeToString).toList();
        var output=run(workspace,".ocr",JSON.writeValueAsBytes(encoded));
        if (!output.isArray() || output.size()!=images.size()) throw new IOException("Invalid OCR output");
        var texts=new ArrayList<String>();
        for (var node : output) {
            var text=node.asString("");
            if (text.length()>12_000) throw new IOException("OCR output exceeds limit");
            texts.add(text.replaceAll("[\\p{Cntrl}\\p{Zl}\\p{Zp}]+"," ").strip());
        }
        return List.copyOf(texts);
    }

    static double[][] embed(Path workspace, List<String> texts) throws IOException {
        var vectors = JSON.convertValue(run(workspace,".json", JSON.writeValueAsBytes(texts)), double[][].class);
        if (vectors.length != texts.size()) throw new IOException();
        for (var v : vectors) if (v.length != 1024 || Arrays.stream(v).anyMatch(x -> !Double.isFinite(x)) || Math.abs(Arrays.stream(v).map(x -> x*x).sum()-1)>0.001)
            throw new IOException();
        return vectors;
    }

    private static JsonNode run(Path workspace, String suffix, byte[] data) throws IOException {
        if (!Files.isRegularFile(PYTHON)) throw new IOException("Missing local runtime");
        try {
            if (!SLOT.tryAcquire(90, TimeUnit.SECONDS)) throw new IOException("Local runtime busy");
            try {
                return invoke(workspace,suffix,data);
            } finally { SLOT.release(); }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    private static JsonNode invoke(Path workspace, String suffix, byte[] data) throws IOException, InterruptedException {
        var root = workerRoot(workspace);
        Files.createDirectories(root);
        if (!root.toRealPath().equals(root)) throw new IOException("Invalid local runtime directory");
        var dir = Files.createTempDirectory(root, "job-");
        try (var script = LocalModels.class.getResourceAsStream("/local_models.py")) {
            Files.copy(Objects.requireNonNull(script),dir.resolve("worker.py"));
            Files.write(dir.resolve("input"+suffix),data);
            var command = new ProcessBuilder(PYTHON.toString(),"-I","-B","-X","utf8","worker.py","input"+suffix)
                    .directory(dir.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD);
            command.environment().keySet().removeIf(k -> k.matches("(?i).*(TOKEN|SECRET|KEY|PASSWORD|CREDENTIAL).*"));
            var child = command.start();
            try {
                if (!child.waitFor(300,TimeUnit.SECONDS) || child.exitValue()!=0) throw new IOException("Local model failed");
                var file=dir.resolve("output.json");
                if (Files.size(file)>48_000_000) throw new IOException("Output too large");
                return JSON.readTree(Files.readAllBytes(file));
            } finally {
                if (child.isAlive()) {
                    var children = child.descendants().toList();
                    children.forEach(ProcessHandle::destroyForcibly);
                    child.destroyForcibly().waitFor();
                    for (var p:children) p.onExit().join();
                }
            }
        } finally {
            deleteJob(dir);
        }
    }

    private static Path workerRoot(Path workspace) {
        return workspace.toAbsolutePath().normalize().resolve("local-runtime");
    }

    static void recover(Path workspace) throws IOException {
        var root = workerRoot(workspace);
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return;
        if (!root.toRealPath().equals(root)) throw new IOException("Invalid local runtime directory");
        try (var jobs = Files.newDirectoryStream(root, "job-*")) {
            for (var job : jobs) {
                if (Files.isDirectory(job, LinkOption.NOFOLLOW_LINKS) && job.toRealPath().equals(job)) deleteJob(job);
            }
        }
    }

    private static void deleteJob(Path dir) throws IOException {
        IOException last = null;
        boolean interrupted = Thread.interrupted();
        try {
            for (int attempt = 0; attempt < 20; attempt++) {
                try {
                    List<Path> entries;
                    try (var paths = Files.walk(dir)) {
                        entries = paths.sorted(Comparator.reverseOrder()).toList();
                    }
                    for (var entry : entries) Files.deleteIfExists(entry);
                    return;
                } catch (NoSuchFileException absent) {
                    if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return;
                    last = absent;
                } catch (IOException busy) {
                    last = busy;
                }
                // Windows can hold the worker's current directory briefly after process exit.
                try { Thread.sleep(100); }
                catch (InterruptedException stop) { interrupted = true; }
            }
            throw Objects.requireNonNull(last);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
