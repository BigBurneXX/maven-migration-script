package maven4migrate.rules;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.engine.RuleStep;
import maven4migrate.project.PomFile;
import maven4migrate.project.PomIndex;
import maven4migrate.project.PomInfo;
import maven4migrate.project.Poms;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.rules.support.Expressions;
import maven4migrate.rules.support.PomEditors;
import maven4migrate.rules.support.PomEdits;
import maven4migrate.settings.Settings;
import maven4migrate.xml.XmlEditor;
import maven4migrate.xml.XmlElement;
import maven4migrate.xml.XmlText;

/**
 * Moves the project to the Java release given by {@code --java-version} and uses {@code maven.compiler.release}.
 *
 * <p>Steps (each sees the result of the previous one):
 * <ol>
 *   <li><b>Raise</b> every literal Java level below the target: {@code maven.compiler.release/source/target} (and
 *       {@code test*}) properties, the same parameters in maven-compiler-plugin configurations, and properties they
 *       reference ({@code ${java.level}}), followed through up to five indirections. Higher levels are kept.
 *   <li><b>Convert</b> source/target pairs to {@code release} (unless {@code --keep-source-target}). Skipped for the
 *       whole project if the compiler uses {@code --add-exports}/{@code --add-reads}/{@code --patch-module}, which
 *       javac rejects together with {@code --release}.
 *   <li><b>Re-point references</b> to removed {@code maven.compiler.source/target} properties at the release property.
 *   <li><b>Add</b> a level to inheritance families that compile code but configure none (Spring Boot families get
 *       {@code java.version}, which the Spring Boot parent maps to the release).
 * </ol>
 *
 * <p>Why: the target Java version is a task decision; {@code --release} has replaced {@code -source/-target} since
 * JDK 9. Maven 4 itself only needs Java 17 to run (S4). Optional ({@code --no-java-upgrade}).
 */
public final class JavaReleaseRule implements Rule {

    private static final RuleInfo INFO = RuleInfo.optional(
                    "java-release",
                    "Raise the Java level to --java-version and use maven.compiler.release",
                    "Requested target Java version; --release replaces -source/-target since JDK 9",
                    "task decision (--java-version), S4 (Java 17 to run Maven)")
            .withOptOutFlag("--no-java-upgrade");

    private static final List<String> LEVEL_PROPERTIES = List.of(
            "maven.compiler.release",
            "maven.compiler.source",
            "maven.compiler.target",
            "maven.compiler.testRelease",
            "maven.compiler.testSource",
            "maven.compiler.testTarget");
    private static final List<String> LEVEL_PARAMETERS =
            List.of("release", "source", "target", "testRelease", "testSource", "testTarget");
    private static final String COMPILER_PLUGIN = "org.apache.maven.plugins:maven-compiler-plugin";
    private static final List<String> FLAGS_INCOMPATIBLE_WITH_RELEASE =
            List.of("--add-exports", "--add-reads", "--patch-module");

    /** An element that configures a Java level, and the POM it is in. */
    private record Site(PomFile pom, XmlElement element) {}

    /** The three names of a source/target/release triple (main or test). */
    private record Triple(String source, String target, String release) {}

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        raiseLevels(project, settings.javaVersion(), plan);
        return plan.then(settings.keepSourceTarget() ? this::addMissingLevels : this::convertToRelease)
                .build();
    }

    // ---------------------------------------------------------------------------------------- step 1: raise

    private static void raiseLevels(ProjectSnapshot project, int target, RulePlan.Builder plan) {
        PomIndex index = project.index();
        PomEditors editors = new PomEditors();
        Set<XmlElement> raised = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Site site : levelSites(project)) {
            Optional<Site> definition = followReferences(index, site, plan);
            if (definition.isEmpty() || raised.contains(definition.get().element())) {
                continue;
            }
            String value = definition.get().element().text();
            Optional<Integer> level = Expressions.javaLevel(value);
            if (level.isEmpty()) {
                if (Expressions.singlePropertyReference(value).isEmpty()) {
                    plan.warning(
                            definition.get().pom().display(),
                            "unrecognised Java level '" + value + "' in "
                                    + definition.get().element().pathString() + "; left unchanged");
                }
                continue;
            }
            if (level.get() < target) {
                raised.add(definition.get().element());
                editors.of(definition.get().pom())
                        .setTrimmedText(definition.get().element(), String.valueOf(target));
                plan.change(
                        definition.get().pom().display(),
                        "raised " + definition.get().element().pathString() + " from " + value + " to " + target);
            }
        }
        editors.addTo(plan);
    }

    /** Follows {@code ${property}} values to the defining element; empty if a reference cannot be resolved. */
    private static Optional<Site> followReferences(PomIndex index, Site site, RulePlan.Builder plan) {
        Site current = site;
        String value = site.element().text();
        for (int hop = 0; hop < 5; hop++) {
            Optional<String> name = Expressions.singlePropertyReference(value);
            if (name.isEmpty()) {
                break;
            }
            Optional<XmlElement> definition = index.propertyElement(current.pom(), name.get());
            Optional<PomInfo> owner = index.definingPom(current.pom(), name.get());
            if (definition.isEmpty() || owner.isEmpty()) {
                if (!LEVEL_PROPERTIES.contains(name.get())) {
                    plan.warning(
                            site.pom().display(),
                            "cannot resolve " + value + " used by "
                                    + site.element().pathString() + "; check the Java level manually");
                }
                return Optional.empty();
            }
            current = new Site(owner.get().pom(), definition.get());
            value = definition.get().text();
        }
        return Optional.of(current);
    }

    /** All elements that configure a Java level, in POM order: properties first, then compiler configurations. */
    private static List<Site> levelSites(ProjectSnapshot project) {
        PomIndex index = project.index();
        List<Site> sites = new ArrayList<>();
        for (PomFile pom : project.poms()) {
            boolean springBoot = isSpringBootFamily(index, pom);
            for (XmlElement base : Poms.bases(pom.root())) {
                for (XmlElement property :
                        base.child("properties").map(XmlElement::elements).orElse(List.of())) {
                    if (LEVEL_PROPERTIES.contains(property.name())
                            || (springBoot && property.name().equals("java.version"))) {
                        sites.add(new Site(pom, property));
                    }
                }
            }
            for (XmlElement plugin : Poms.plugins(pom.root(), COMPILER_PLUGIN)) {
                for (XmlElement configuration : Poms.configurations(plugin)) {
                    configuration.elements().stream()
                            .filter(e -> LEVEL_PARAMETERS.contains(e.name()))
                            .forEach(e -> sites.add(new Site(pom, e)));
                }
            }
        }
        return sites;
    }

    /** Whether the top-most in-project ancestor inherits from an external Spring Boot parent. */
    private static boolean isSpringBootFamily(PomIndex index, PomFile pom) {
        PomInfo top = index.top(pom);
        return top.externalParent()
                && top.pom()
                        .root()
                        .path("parent", "groupId")
                        .map(XmlElement::text)
                        .map("org.springframework.boot"::equals)
                        .orElse(false);
    }

    // ---------------------------------------------------------------------------------------- step 2: convert

    private RulePlan convertToRelease(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        Optional<PomFile> blocker = findIncompatibleCompilerFlags(project);
        if (blocker.isPresent()) {
            plan.warning(
                    blocker.get().display(),
                    "maven-compiler-plugin uses --add-exports/--add-reads/"
                            + "--patch-module, which javac rejects together with --release; source/target were not"
                            + " converted to release anywhere in the project");
            return plan.then(this::addMissingLevels).build();
        }
        PomIndex index = project.index();
        PomEditors editors = new PomEditors();
        Set<String> removedProperties = new LinkedHashSet<>();
        for (PomFile pom : project.poms()) {
            XmlEditor editor = editors.of(pom);
            for (XmlElement base : Poms.bases(pom.root())) {
                base.child("properties").ifPresent(properties -> {
                    for (Triple triple : List.of(
                            new Triple("maven.compiler.source", "maven.compiler.target", "maven.compiler.release"),
                            new Triple(
                                    "maven.compiler.testSource",
                                    "maven.compiler.testTarget",
                                    "maven.compiler.testRelease"))) {
                        if (convertTriple(index, pom, properties, triple, editor, plan)) {
                            removedProperties.add(triple.source());
                            removedProperties.add(triple.target());
                        }
                    }
                });
            }
            for (XmlElement plugin : Poms.plugins(pom.root(), COMPILER_PLUGIN)) {
                for (XmlElement configuration : Poms.configurations(plugin)) {
                    convertTriple(index, pom, configuration, new Triple("source", "target", "release"), editor, plan);
                    convertTriple(
                            index,
                            pom,
                            configuration,
                            new Triple("testSource", "testTarget", "testRelease"),
                            editor,
                            plan);
                }
            }
        }
        editors.addTo(plan);
        RuleStep next = removedProperties.isEmpty()
                ? this::addMissingLevels
                : (snapshot, s) -> repointReferences(snapshot, removedProperties);
        return plan.then(next).build();
    }

    private static Optional<PomFile> findIncompatibleCompilerFlags(ProjectSnapshot project) {
        for (PomFile pom : project.poms()) {
            for (XmlElement plugin : Poms.plugins(pom.root(), COMPILER_PLUGIN)) {
                String source = pom.document().source(plugin);
                if (FLAGS_INCOMPATIBLE_WITH_RELEASE.stream().anyMatch(source::contains)) {
                    return Optional.of(pom);
                }
            }
        }
        return Optional.empty();
    }

    /** Replaces source/target children of a container by one release child; true if anything changed. */
    private static boolean convertTriple(
            PomIndex index, PomFile pom, XmlElement container, Triple names, XmlEditor editor, RulePlan.Builder plan) {
        Optional<XmlElement> source = container.lastChild(names.source());
        Optional<XmlElement> target = container.lastChild(names.target());
        if (source.isEmpty() && target.isEmpty()) {
            return false;
        }
        if (container.lastChild(names.release()).isPresent()) {
            source.ifPresent(editor::remove);
            target.ifPresent(editor::remove);
            plan.change(
                    pom.display(),
                    "removed " + presentNames(names, source, target, " and ") + " from " + container.pathString()
                            + " (superseded by " + names.release() + ")");
            return true;
        }
        if (source.isPresent() && target.isPresent() && !sameLevel(index, pom, source.get(), target.get())) {
            plan.warning(
                    pom.display(),
                    names.source() + " (" + source.get().text() + ") and " + names.target() + " ("
                            + target.get().text() + ") differ in " + container.pathString() + "; not converted to "
                            + names.release());
            return false;
        }
        XmlElement kept = source.orElseGet(target::orElseThrow);
        editor.rename(kept, names.release());
        if (source.isPresent()) {
            target.ifPresent(editor::remove);
        }
        plan.change(
                pom.display(),
                "replaced " + presentNames(names, source, target, "/") + " with " + names.release() + "=" + kept.text()
                        + " in " + container.pathString());
        return true;
    }

    /** "source", "target" or "source{separator}target", depending on which elements exist. */
    private static String presentNames(
            Triple names, Optional<XmlElement> source, Optional<XmlElement> target, String separator) {
        if (source.isPresent() && target.isPresent()) {
            return names.source() + separator + names.target();
        }
        return source.isPresent() ? names.source() : names.target();
    }

    private static boolean sameLevel(PomIndex index, PomFile pom, XmlElement source, XmlElement target) {
        return source.text().equals(target.text())
                || index.resolve(pom, source.text()).equals(index.resolve(pom, target.text()));
    }

    // ---------------------------------------------------------------------------------------- step 3: references

    private RulePlan repointReferences(ProjectSnapshot project, Set<String> removedProperties) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        Set<String> stillDefined = definedPropertyNames(project);
        for (PomFile pom : project.poms()) {
            XmlEditor editor = new XmlEditor(pom.document());
            for (XmlText text : LegacyExpressionsRule.textsWithExpressions(pom.root())) {
                String updated = text.raw();
                for (String property : removedProperties) {
                    if (!stillDefined.contains(property)) {
                        String release =
                                property.contains("test") ? "maven.compiler.testRelease" : "maven.compiler.release";
                        updated = updated.replace(Expressions.reference(property), Expressions.reference(release));
                    }
                }
                if (!updated.equals(text.raw())) {
                    editor.replace(text.start(), text.end(), text.withRawContent(updated));
                    plan.change(
                            pom.display(),
                            "updated reference(s) to maven.compiler.source/target in "
                                    + text.parent().map(XmlElement::pathString).orElse("/")
                                    + " to the release property");
                }
            }
            if (!editor.isEmpty()) {
                plan.pomText(pom, editor.apply());
            }
        }
        return plan.then(this::addMissingLevels).build();
    }

    private static Set<String> definedPropertyNames(ProjectSnapshot project) {
        Set<String> names = new HashSet<>();
        for (PomFile pom : project.poms()) {
            for (XmlElement base : Poms.bases(pom.root())) {
                base.child("properties").ifPresent(p -> p.elements().forEach(e -> names.add(e.name())));
            }
        }
        return names;
    }

    // ---------------------------------------------------------------------------------------- step 4: add

    private RulePlan addMissingLevels(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        PomIndex index = project.index();
        Set<PomFile> configured = new HashSet<>();
        levelSites(project).forEach(site -> configured.add(index.top(site.pom()).pom()));
        for (Map.Entry<PomFile, Boolean> family : familiesCompilingCode(project).entrySet()) {
            PomFile top = family.getKey();
            if (!family.getValue() || configured.contains(top)) {
                continue;
            }
            boolean springBoot = isSpringBootFamily(index, top);
            String name = springBoot ? "java.version" : "maven.compiler.release";
            XmlEditor editor = new XmlEditor(top.document());
            PomEdits.addProperty(editor, top.root(), name, String.valueOf(settings.javaVersion()));
            plan.pomText(top, editor.apply());
            plan.change(
                    top.display(),
                    "added property " + name + "=" + settings.javaVersion() + " (no Java level was configured)");
            if (index.info(top).externalParent() && !springBoot) {
                plan.info(
                        top.display(),
                        "the external parent may configure the compiler differently; verify that"
                                + " maven.compiler.release=" + settings.javaVersion() + " takes effect");
            }
        }
        return plan.build();
    }

    /** For each family top (in POM order): whether any member has a packaging that compiles code. */
    private static Map<PomFile, Boolean> familiesCompilingCode(ProjectSnapshot project) {
        PomIndex index = project.index();
        Map<PomFile, Boolean> families = new LinkedHashMap<>();
        for (PomFile pom : project.poms()) {
            String packaging = index.info(pom).packaging();
            boolean compiles = !packaging.equals("pom") && !packaging.equals("bom");
            families.merge(index.top(pom).pom(), compiles, Boolean::logicalOr);
        }
        return families;
    }
}
