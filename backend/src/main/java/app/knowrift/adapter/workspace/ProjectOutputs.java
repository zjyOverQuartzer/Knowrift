package app.knowrift.adapter.workspace;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.regex.Pattern;

/** User-visible copies of committed summaries. Workspace records remain authoritative. */
final class ProjectOutputs {
    private static final String OUTPUT = "知隙输出";
    private static final String EXPORTS = "导出";
    private static final String ID = "[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}";
    private static final Pattern REFERENCE = Pattern.compile("(" + ID + "-" + ID
            + "-v[1-9][0-9]{0,8})-([a-f0-9]{64})\\.md");
    private static final int SUMMARY_LIMIT = 4_000_000;

    private ProjectOutputs() {}

    static synchronized String sync(WorkspaceDatabase db, String project, String session, String savepoint) {
        if (!project.matches(ID)) return "DEFAULT";
        var workspace = db.workspaceDirectory().toAbsolutePath().normalize();
        var binding = workspace.resolve("project-output").resolve(project + ".path");
        if (Files.notExists(binding, LinkOption.NOFOLLOW_LINKS)) return "DEFAULT";
        try (var c = db.connect()) {
            String selected = null;
            if (session != null && savepoint != null) {
                selected = WorkspaceMaterials.first(c,"""
                        SELECT t.file_ref FROM summary_task t JOIN session s USING(sid)
                        WHERE s.project_id=? AND t.sid=? AND t.save_id=? AND t.state='SUCCEEDED'
                        """, project,session,savepoint);
            }
            var latest = WorkspaceMaterials.first(c,"""
                    SELECT t.file_ref FROM summary_task t JOIN session s USING(sid)
                    JOIN savepoint_record p USING(sid,save_id)
                    WHERE s.project_id=? AND t.state='SUCCEEDED' AND t.file_ref IS NOT NULL
                    ORDER BY p.committed_at DESC,p.rowid DESC LIMIT 1
                    """,project);
            if (latest == null) return "PENDING";
            return export(workspace,project,binding,selected,latest);
        } catch (IOException | SQLException | RuntimeException failed) {
            return "UNAVAILABLE";
        }
    }

    static synchronized String sync(WorkspaceDatabase db, String project) {
        return sync(db,project,null,null);
    }

    private static synchronized String export(Path workspace,String project,Path binding,
                                               String selected,String latest) throws IOException {
        if (!binding.getParent().toRealPath().equals(binding.getParent())) throw new IOException("Unsafe binding");
        var root = Path.of(new String(read(binding,131072),StandardCharsets.UTF_8));
        if (!root.isAbsolute() || !root.toRealPath().equals(root)) throw new IOException("Unsafe project folder");
        var output = root.resolve(OUTPUT);
        directory(output);
        if (!project.equals(new String(read(output.resolve(".knowrift-project"),64),StandardCharsets.UTF_8)))
            throw new IOException("Project ownership mismatch");
        var exports = output.resolve(EXPORTS);
        directory(exports);
        var summaryRoot = workspace.resolve("summaries");
        directory(summaryRoot);
        if (selected != null && !selected.equals(latest)) exportVersion(summaryRoot,exports,selected);
        var latestBytes=exportVersion(summaryRoot,exports,latest);
        var target=output.resolve("学习总结.md");
        var marker=binding.resolveSibling(project + ".latest");
        byte[] hash = ImportFiles.sha(latestBytes).getBytes(StandardCharsets.US_ASCII);
        if (!Files.notExists(target,LinkOption.NOFOLLOW_LINKS)) {
            byte[] current;
            try { current=read(target,SUMMARY_LIMIT); }
            catch (IOException unsafe) { return "USER_COPY_PRESERVED"; }
            if (!Arrays.equals(latestBytes,current)) {
                byte[] old;
                try { old=read(marker,64); }
                catch (IOException missing) { return "USER_COPY_PRESERVED"; }
                if (!Arrays.equals(old,ImportFiles.sha(current).getBytes(StandardCharsets.US_ASCII)))
                    return "USER_COPY_PRESERVED";
                atomic(target,latestBytes);
            }
        } else {
            createOnce(target,latestBytes);
        }
        atomic(marker,hash);
        return "SAVED";
    }

    private static byte[] exportVersion(Path summaries,Path exports,String reference) throws IOException {
        var match=REFERENCE.matcher(reference);
        if (!match.matches()) throw new IOException("Invalid summary reference");
        var bytes=read(summaries.resolve(reference),SUMMARY_LIMIT);
        if (!ImportFiles.sha(bytes).equals(match.group(2))) throw new IOException("Invalid summary hash");
        var target=exports.resolve("学习总结-"+match.group(1)+".md");
        if (Files.notExists(target,LinkOption.NOFOLLOW_LINKS)) createOnce(target,bytes);
        else if (!Arrays.equals(bytes,read(target,SUMMARY_LIMIT))) throw new IOException("Export version already exists");
        return bytes;
    }

    private static void directory(Path path) throws IOException {
        if (!Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS) || !path.toRealPath().equals(path))
            throw new IOException("Unsafe project output folder");
    }

    private static byte[] read(Path path,int limit) throws IOException {
        if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) || !path.toRealPath().equals(path))
            throw new IOException("Unsafe project output file");
        try (var input=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)) {
            var bytes=input.readNBytes(limit+1);
            if (bytes.length>limit) throw new IOException("Project output too large");
            return bytes;
        }
    }

    private static void createOnce(Path target,byte[] bytes) throws IOException {
        var temp=Files.createTempFile(target.getParent(),".knowrift-",".tmp");
        try {
            Files.write(temp,bytes);
            Files.move(temp,target);
        } finally { Files.deleteIfExists(temp); }
    }

    private static void atomic(Path target,byte[] bytes) throws IOException {
        var temp=Files.createTempFile(target.getParent(),".knowrift-",".tmp");
        try {
            Files.write(temp,bytes);
            Files.move(temp,target,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temp); }
    }
}
