package app.knowrift.agent.port;

/** Text capability only. The application never receives a provider client or credentials. */
@FunctionalInterface
public interface ModelPort {
    String complete(String prompt);
}
