package maven4migrate.project;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import maven4migrate.util.Nullable;
import maven4migrate.xml.XmlElement;

/**
 * Answers questions that need more than one POM: coordinates with inheritance, the in-project parent, which
 * reactor project has given coordinates, and what a {@code ${property}} resolves to.
 *
 * <p>Property resolution follows Maven's precedence for the cases that matter here: user properties (from
 * {@code .mvn/maven.config} {@code -D}, {@code .mvn/maven-user.properties} and the deprecated
 * {@code .mvn/maven.properties}) win over POM properties; POM properties are looked up in the POM and then its
 * in-project ancestors. Profile properties and properties of external parents are unknown (left unresolved).
 */
public final class PomIndex {

    private static final Pattern EXPRESSION = Pattern.compile("\\$\\{([^}]+)}");

    private final ProjectSnapshot project;
    private final Map<Path, PomInfo> infos = new HashMap<>();
    private final Map<String, PomInfo> reactorByCoordinates = new LinkedHashMap<>();
    private final Map<String, String> userProperties;

    private PomIndex(ProjectSnapshot project) {
        this.project = project;
        this.userProperties = readUserProperties(project);
    }

    /** Builds the index for a snapshot. Prefer {@link ProjectSnapshot#index()}, which caches it. */
    static PomIndex of(ProjectSnapshot project) {
        PomIndex index = new PomIndex(project);
        for (PomFile pom : project.poms()) {
            index.compute(pom, new HashSet<>());
        }
        for (PomFile pom : project.poms()) {
            PomInfo info = index.info(pom);
            if (pom.inReactor() && info.groupId() != null && info.artifactId() != null) {
                index.reactorByCoordinates.putIfAbsent(info.coordinates(), info);
            }
        }
        return index;
    }

    /** The information about a POM of the snapshot. */
    public PomInfo info(PomFile pom) {
        PomInfo info = infos.get(pom.path());
        if (info == null) {
            throw new IllegalArgumentException("not a POM of this snapshot: " + pom.display());
        }
        return info;
    }

    /** The reactor project with the given coordinates (both must be resolved, without expressions). */
    public Optional<PomInfo> reactorProject(String groupId, String artifactId) {
        return Optional.ofNullable(reactorByCoordinates.get(groupId + ":" + artifactId));
    }

    /** Whether some reactor project has the given {@code groupId:artifactId}. */
    public boolean isReactorProject(String coordinates) {
        return reactorByCoordinates.containsKey(coordinates);
    }

    /** User properties defined in {@code .mvn/}. */
    public Map<String, String> userProperties() {
        return userProperties;
    }

    /** The top-most in-project ancestor of a POM (the POM itself if it has no in-project parent). */
    public PomInfo top(PomFile pom) {
        PomInfo current = info(pom);
        while (current.parent() != null) {
            current = current.parent();
        }
        return current;
    }

    /** Whether no POM in the inheritance chain (inside the project) has an external parent. */
    public boolean isChainInsideProject(PomFile pom) {
        for (PomInfo i = info(pom); i != null; i = i.parent()) {
            if (i.externalParent()) {
                return false;
            }
        }
        return true;
    }

    /** The POM (the given one or an in-project ancestor) whose top-level properties define the name. */
    public Optional<PomInfo> definingPom(PomFile pom, String propertyName) {
        for (PomInfo i = info(pom); i != null; i = i.parent()) {
            if (i.properties().containsKey(propertyName)) {
                return Optional.of(i);
            }
        }
        return Optional.empty();
    }

    /** The element that defines a property for the given POM (last definition in the defining POM). */
    public Optional<XmlElement> propertyElement(PomFile pom, String propertyName) {
        return definingPom(pom, propertyName)
                .flatMap(owner -> owner.pom().root().child("properties"))
                .flatMap(properties -> properties.lastChild(propertyName));
    }

    /** The value of a property for the given POM: user property first, then the POM chain. */
    public Optional<String> property(PomFile pom, String propertyName) {
        String user = userProperties.get(propertyName);
        if (user != null) {
            return Optional.of(user);
        }
        return definingPom(pom, propertyName).map(owner -> owner.properties().get(propertyName));
    }

    /**
     * Expands {@code ${...}} expressions in the context of a POM: project coordinates, user properties and the
     * property chain. Unknown expressions are left as they are; nested expressions are expanded (max. 10 rounds).
     */
    public String resolve(PomFile pom, String value) {
        PomInfo info = info(pom);
        String current = value;
        for (int round = 0; round < 10 && current.contains("${"); round++) {
            Matcher matcher = EXPRESSION.matcher(current);
            StringBuilder sb = new StringBuilder();
            boolean changed = false;
            while (matcher.find()) {
                String replacement = lookup(pom, info, matcher.group(1));
                if (replacement != null && !replacement.equals(matcher.group(0))) {
                    changed = true;
                    matcher.appendReplacement(sb, Matcher.quoteReplacement(replacement));
                } else {
                    matcher.appendReplacement(sb, Matcher.quoteReplacement(matcher.group(0)));
                }
            }
            matcher.appendTail(sb);
            current = sb.toString();
            if (!changed) {
                break;
            }
        }
        return current;
    }

    private @Nullable String lookup(PomFile pom, PomInfo info, String name) {
        return switch (name) {
            case "project.version", "version", "pom.version" -> info.version();
            case "project.groupId", "groupId", "pom.groupId" -> info.groupId();
            case "project.artifactId", "artifactId", "pom.artifactId" -> info.artifactId();
            default -> property(pom, name).orElse(null);
        };
    }

    /**
     * The POM that the {@code <parent>} of the given POM points at via relativePath (default {@code ..}); empty if
     * there is no parent, the relativePath is empty ({@code <relativePath/>}) or no POM exists there.
     */
    public static Optional<Path> parentPomPath(PomFile pom, FileSystemView files) {
        Optional<XmlElement> parent = pom.root().child("parent");
        if (parent.isEmpty()) {
            return Optional.empty();
        }
        Optional<String> relativePath = Poms.relativePath(parent.get());
        if (relativePath.isPresent() && relativePath.get().isEmpty()) {
            return Optional.empty();
        }
        return ProjectPaths.resolvePom(files, pom.directory(), relativePath.orElse(".."));
    }

    private PomInfo compute(PomFile pom, Set<PomFile> visiting) {
        PomInfo existing = infos.get(pom.path());
        if (existing != null) {
            return existing;
        }
        XmlElement root = pom.root();
        Optional<XmlElement> parentElement = root.child("parent");
        PomInfo parentInfo = null;
        boolean externalParent = false;
        if (parentElement.isPresent() && visiting.add(pom)) {
            parentInfo = matchingParent(pom, parentElement.get(), visiting);
            externalParent = parentInfo == null;
        }
        String groupId = firstPresent(
                root.childText("groupId"),
                parentElement.flatMap(p -> p.childText("groupId")),
                parentInfo == null ? null : parentInfo.groupId());
        String version = firstPresent(
                root.childText("version"),
                parentElement.flatMap(p -> p.childText("version")),
                parentInfo == null ? null : parentInfo.version());
        PomInfo info = new PomInfo(
                pom,
                groupId,
                root.childText("artifactId").orElse(null),
                version,
                root.childText("packaging").orElse("jar"),
                parentInfo,
                externalParent,
                topLevelProperties(root));
        infos.put(pom.path(), info);
        return info;
    }

    private @Nullable PomInfo matchingParent(PomFile pom, XmlElement parentElement, Set<PomFile> visiting) {
        Optional<PomFile> parentPom = parentPomPath(pom, project.files()).flatMap(project::pom);
        if (parentPom.isEmpty() || parentPom.get().path().equals(pom.path())) {
            return null;
        }
        PomInfo candidate = compute(parentPom.get(), visiting);
        Optional<String> declaredArtifactId = parentElement.childText("artifactId");
        Optional<String> declaredGroupId = parentElement.childText("groupId");
        boolean matches = declaredArtifactId
                        .map(a -> a.equals(candidate.artifactId()))
                        .orElse(true)
                && declaredGroupId.map(g -> g.equals(candidate.groupId())).orElse(true);
        return matches ? candidate : null;
    }

    private static @Nullable String firstPresent(
            Optional<String> first, Optional<String> second, @Nullable String third) {
        return first.or(() -> second).orElse(third);
    }

    private static Map<String, String> topLevelProperties(XmlElement root) {
        Map<String, String> properties = new LinkedHashMap<>();
        root.child("properties").ifPresent(p -> p.elements().forEach(e -> properties.put(e.name(), e.text())));
        return properties;
    }

    private static Map<String, String> readUserProperties(ProjectSnapshot project) {
        Map<String, String> properties = new HashMap<>();
        for (String file : new String[] {".mvn/maven.properties", ".mvn/maven-user.properties"}) {
            project.textFile(Path.of(file)).ifPresent(text -> readPropertiesFile(text, properties));
        }
        project.textFile(Path.of(".mvn/maven.config")).ifPresent(text -> readMavenConfig(text, properties));
        return properties;
    }

    private static void readPropertiesFile(String text, Map<String, String> properties) {
        for (String line : text.lines().toList()) {
            String trimmed = line.trim();
            int equals = trimmed.indexOf('=');
            if (!trimmed.isEmpty() && !trimmed.startsWith("#") && equals > 0) {
                properties.put(
                        trimmed.substring(0, equals).trim(),
                        trimmed.substring(equals + 1).trim());
            }
        }
    }

    private static void readMavenConfig(String text, Map<String, String> properties) {
        for (String line : text.lines().toList()) {
            String trimmed = line.trim();
            int equals = trimmed.indexOf('=');
            if (trimmed.startsWith("-D") && equals > 2) {
                properties.put(trimmed.substring(2, equals), trimmed.substring(equals + 1));
            }
        }
    }
}
