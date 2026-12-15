package app.knowrift.materials.api;

import java.util.List;

public interface Materials extends AutoCloseable {
    record Result(int status, Object data) {}
    record FileChoice(String fileRef, String scope) {}
    record ImportRequest(String projectId, List<FileChoice> files, String preference) {}
    record Scope(long scopeVersion, List<String> ready, List<String> pending,
                 List<String> excluded, int mastered, int total, String scopeRef) {}
    record Fragment(String fragmentId, List<String> headingPath, int lineStart, int lineEnd, String body) {}
    record Summary(String revisionId, String displayName, String state, String reason) {}
    record Original(String revisionId, String displayName, List<Fragment> fragments, String reason, String nextPage) {}

    Result createProject(String key, String name);
    Result importSources(String key, ImportRequest request);
    Object readTask(String projectId, String taskId);
    Scope readScope(String projectId, Long scopeVersion);
    List<Summary> listMaterials(String projectId);
    Result selectScope(String projectId, String key, long expectedVersion, List<String> revisions);
    Original readOriginal(String projectId, String revisionId, long scopeVersion, String fragmentId, String page);
    @Override void close();

    final class Rejected extends RuntimeException {
        private final int status;
        private final String code;
        private final String action;

        public Rejected(int status, String code, String action) {
            super(code);
            this.status = status;
            this.code = code;
            this.action = action;
        }

        public int status() { return status; }
        public String code() { return code; }
        public String action() { return action; }
    }
}
