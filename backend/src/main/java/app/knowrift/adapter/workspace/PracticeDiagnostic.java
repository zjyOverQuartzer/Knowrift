package app.knowrift.adapter.workspace;

import java.util.LinkedHashMap;
import java.util.Map;
import java.io.IOException;
import java.sql.SQLException;

/** Only application-defined codes and metadata cross the desktop pipe. */
final class PracticeDiagnostic extends IllegalArgumentException {
    final String reason;
    final Map<String,Object> details;

    PracticeDiagnostic(String reason) { this(reason, Map.of()); }
    PracticeDiagnostic(String reason, Map<String,Object> details) {
        super(reason);
        this.reason=reason;
        this.details=Map.copyOf(details);
    }

    static Map<String,Object> response(String code,String reason,Map<String,Object> stage,Map<String,Object> details) {
        var diagnostic=new LinkedHashMap<String,Object>(stage);
        diagnostic.putAll(details);
        diagnostic.put("reason",reason);
        return Map.of("code",code,"diagnostic",diagnostic);
    }

    static Map<String,Object> location(Throwable error) {
        for (var frame : error.getStackTrace()) {
            if (frame.getClassName().startsWith("app.knowrift."))
                return Map.of("location",frame.getFileName()+":"+frame.getLineNumber());
        }
        return Map.of();
    }

    @FunctionalInterface
    interface Step<T> { T run() throws IOException, SQLException; }

    static <T> T at(String stage,int batch,Step<T> work) throws IOException, SQLException {
        try { return work.run(); }
        catch (Exception error) {
            throw new StageFailure(stage,batch,error);
        }
    }

    static final class StageFailure extends RuntimeException {
        final Map<String,Object> stage;
        StageFailure(String stage,int batch,Exception cause) {
            super(cause);
            this.stage=batch>0 ? Map.of("stage",stage,"batch",batch) : Map.of("stage",stage);
        }
    }
}
