package app.knowrift.bootstrap;

import app.knowrift.adapter.agent.springai.SpringAiModelAdapter;
import app.knowrift.agent.port.ModelPort;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class ApplicationConfiguration {
    @Bean
    ModelPort modelPort(@Value("${knowrift.model.mode}") String mode) {
        if (!"simulated".equals(mode)) {
            throw new IllegalArgumentException("Only simulated model checks are available");
        }
        return SpringAiModelAdapter.forSelfCheck();
    }

    @Bean
    SelfCheckRunner selfCheckRunner(ModelPort port) {
        return new SelfCheckRunner(port);
    }
}
