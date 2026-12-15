package app.knowrift.bootstrap;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication(proxyBeanMethods = false)
public class KnowriftApplication {
    public static void main(String[] args) {
        if (args.length == 1 && "--desktop-core".equals(args[0])) {
            System.exit(CoreLauncher.run(System.in, System.out));
        }
        if (args.length != 1 || !"--self-check".equals(args[0])) {
            System.err.println("Usage: java -jar knowrift-core.jar --self-check");
            System.exit(2);
        }

        var app = new SpringApplication(KnowriftApplication.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        try (var context = app.run()) {
            context.getBean(SelfCheckRunner.class).check();
            System.out.println("KNOWRIFT_SELF_CHECK_OK mode=simulated");
        }
    }
}
