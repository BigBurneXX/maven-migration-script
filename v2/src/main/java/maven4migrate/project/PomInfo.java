package maven4migrate.project;

import java.util.Map;
import java.util.Optional;
import maven4migrate.util.Nullable;

/**
 * Coordinates and inheritance of one POM, derived from the current text of all POMs.
 *
 * @param pom the POM
 * @param groupId own groupId, else the one in {@code <parent>}, else the in-project parent's; null if unknown
 * @param artifactId own artifactId; null if missing
 * @param version like groupId; may contain expressions such as {@code ${revision}}; null if unknown
 * @param packaging own packaging, {@code jar} if not declared
 * @param parent the parent POM if it is part of the project and matches the declared coordinates
 * @param externalParent true if a {@code <parent>} is declared but is not a project POM
 * @param properties the top-level {@code <properties>} (profile properties are not included)
 */
public record PomInfo(
        PomFile pom,
        @Nullable String groupId,
        @Nullable String artifactId,
        @Nullable String version,
        String packaging,
        @Nullable PomInfo parent,
        boolean externalParent,
        Map<String, String> properties) {

    /** The in-project parent, if any. */
    public Optional<PomInfo> parentInfo() {
        return Optional.ofNullable(parent);
    }

    /** {@code groupId:artifactId}, with {@code null} for unknown parts (used in messages and as map key). */
    public String coordinates() {
        return groupId + ":" + artifactId;
    }
}
