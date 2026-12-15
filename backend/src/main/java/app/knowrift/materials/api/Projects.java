package app.knowrift.materials.api;

import java.util.List;

@FunctionalInterface
public interface Projects {
    Page read(String after) throws Unavailable;

    record Project(String projectId, String name) {}
    record Page(List<Project> items, String nextCursor) {}

    final class Unavailable extends RuntimeException {
        public Unavailable() { super("Project list unavailable"); }
    }
}
