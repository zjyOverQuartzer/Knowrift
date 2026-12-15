import java.nio.file.Files;
import java.nio.file.Path;

/** Test-only launcher. The desktop uses the same Win32 call and starts the real JAR through this fixture. */
public final class JobProbe {
    public static void main(String[] args) throws Exception {
        var directory = Path.of(JobProbe.class.getProtectionDomain().getCodeSource().getLocation().toURI()).getParent();
        var java = ProcessHandle.current().info().command().orElseThrow();
        if (args.length == 1 && "--hold".equals(args[0])) {
            Thread.sleep(60_000);
            return;
        }
        var realCore = new ProcessBuilder(java, "-jar", directory.resolve("actual-core.jar").toString(),
                "--desktop-core").inheritIO().start();
        var sentinel = new ProcessBuilder(java, "-jar", directory.resolve("knowrift-core.jar").toString(), "--hold")
                .redirectInput(ProcessBuilder.Redirect.PIPE)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        Files.writeString(directory.resolve("job-processes.txt"),
                ProcessHandle.current().pid() + "\n" + realCore.pid() + "\n" + sentinel.pid() + "\n");
        int status = realCore.waitFor();
        sentinel.destroy();
        sentinel.waitFor();
        System.exit(status);
    }
}
