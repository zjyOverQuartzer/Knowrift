package app.knowrift.bootstrap;

import app.knowrift.agent.port.ModelPort;

record SelfCheckRunner(ModelPort model) {
    void check() {
        if (!"pong".equals(model.complete("ping"))) {
            throw new IllegalStateException("Unexpected model adapter response");
        }
    }
}
