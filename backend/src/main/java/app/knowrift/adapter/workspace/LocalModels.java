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

    static ImportFiles.Parsed parse(String name, byte[] bytes) throws IOException {
        if (!document(name)) return ImportFiles.parse(bytes);
        var result = run(name.substring(name.lastIndexOf('.')).toLowerCase(Locale.ROOT), bytes);
        var parsed = ImportFiles.parse(result.get("text").asString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var missing = result.get("missing");
        return missing.isEmpty() ? parsed : new ImportFiles.Parsed(parsed.text(),parsed.fragments(),"MISSING_PAGES:"+missing);
    }

    static double[][] embed(List<String> texts) throws IOException {
        var vectors = JSON.convertValue(run(".json", JSON.writeValueAsBytes(texts)), double[][].class);
        if (vectors.length != texts.size()) throw new IOException();
        for (var v : vectors) if (v.length != 1024 || Arrays.stream(v).anyMatch(x -> !Double.isFinite(x)) || Math.abs(Arrays.stream(v).map(x -> x*x).sum()-1)>0.001)
            throw new IOException();
        return vectors;
    }

    private static JsonNode run(String suffix, byte[] data) throws IOException {
        if (!Files.isRegularFile(PYTHON)) throw new IOException("Missing local runtime");
        try {
            if (!SLOT.tryAcquire(90, TimeUnit.SECONDS)) throw new IOException("Local runtime busy");
            try {
                return invoke(suffix,data);
            } finally { SLOT.release(); }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    private static JsonNode invoke(String suffix, byte[] data) throws IOException, InterruptedException {
        var dir = Files.createTempDirectory("knowrift-local-");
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
            try (var paths=Files.walk(dir)) {
                for (var p:paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
    }
}
