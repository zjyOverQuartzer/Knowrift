package app.knowrift.session.api;

import java.util.List;

public interface Checks {
    record Result(int status, Object data) {}
    record Answer(Identity identity, long snapshotVersion, String segment, long inputVersion,
                  String confirmedText, long duration, long submittedAt, long deadline) {}
    record Identity(String project, String session, String draft, long version, String presentation, String question) {}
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

    Result submit(String key, Answer answer);
    Object resolve(String project, String session, String key);
    default Result start(String project, String scopeRef, String key) { return start(project,scopeRef,key,null); }
    Result start(String project, String scopeRef, String key, String retestFinding);
    Object read(String project, String session);
    Object visible(String project, String session, String draft, String presentation, long cv, long cp);
    List<String> checklist(String project, String session);
    Result present(Identity identity, String key, long tick);
    Result hint(Identity identity, String key, String hintId, String state, long tick);
    Result edit(Identity identity, String key, String segment, long version, String text);
    long clock(Identity identity, String segment, long delta);
    Result retry(String project, String session, String draft, long contentVersion, String answer,
                 String previousAttempt, String key, long submittedAt, long deadline);
    Object retryReceipt(String project, String session, String answer, String key);
    Result review(String project,String session,String draft,long cv,String aid,String prior,String reason,String key);
    Result progress(String project, String session, String draft, long contentVersion,
                    String question, String answer, String key);
    Result close(String project,String session,String draft,long cv,String base,String operation,String key,long sourceCp);
    Object operationReceipt(String project,String session,String draft,String operation,String key,Long sourceCp);
    Result restore(String project,String session,String draft,long cv,String base,long cp,String key);
    Result continueSession(String project,String session,String base,String key);
    Object history(String project,String cursor);
    Object savepoint(String project,String session,String savepoint);
    Result updateSummary(String project, String session, String savepoint, long version, String action, String markdown, String key);
}
