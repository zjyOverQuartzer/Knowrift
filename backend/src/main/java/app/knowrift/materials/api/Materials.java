package app.knowrift.materials.api;

import java.util.List;

public interface Materials extends AutoCloseable {
    record Result(int status, Object data) {}
    record FileChoice(String fileRef, String scope) {}
    record ImportRequest(String projectId, List<FileChoice> files, String preference) {}
    record Scope(long scopeVersion, List<String> ready, List<String> pending,
                 List<String> excluded, int mastered, int total, String scopeRef, Object graph) {}
    record GraphEdit(String action,String src,String dst,String reason,int importance) {}
    record ImageOrigin(int line, int index) {}
    record Fragment(String fragmentId, List<String> headingPath, int lineStart, int lineEnd, String body, ImageOrigin imageOrigin) {}
    record Summary(String revisionId, String displayName, String state, String reason) {}
    record FileDetail(String revisionId, String displayName, String state, String stage, String reason,
                      String extension, int byteCount, String sourceHash) {}
    record RawMarkdown(String text, Integer nextOffset) {}
    record Original(String revisionId, String displayName, List<Fragment> fragments, String reason, String nextPage) {}

    Result createProject(String key, String name);
    Result importSources(String key, ImportRequest request);
    Object readTask(String projectId, String taskId);
    Result cancelImport(String projectId, String revisionId);
    Scope readScope(String projectId, Long scopeVersion);
    List<Summary> listMaterials(String projectId);
    default Result reviseGraph(String project,String key,long expected,List<String> revisions,GraphEdit change) {
        throw new Rejected(400,"INVALID_REQUEST","EDIT");
    }
    Result selectScope(String projectId, String key, long expectedVersion, List<String> revisions);
    Original readOriginal(String projectId, String revisionId, long scopeVersion, String fragmentId, String page);
    FileDetail fileDetail(String projectId, String revisionId);
    default Object readMarkdownImages(String projectId, String revisionId, String image) {
        throw new Rejected(404,"RESOURCE_NOT_FOUND","EDIT");
    }
    Original readParsed(String projectId, String revisionId, String page);
    RawMarkdown readMarkdownSource(String projectId, String revisionId, int offset);
    enum SearchMode { KEYWORD_ONLY, HYBRID, SEMANTIC_ONLY }

    default Object search(String projectId, long scopeVersion, String query, int limit) {
        return search(projectId, scopeVersion, query, limit, SearchMode.KEYWORD_ONLY);
    }

    Object search(String projectId, long scopeVersion, String query, int limit, SearchMode mode);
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
