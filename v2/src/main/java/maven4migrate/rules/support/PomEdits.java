package maven4migrate.rules.support;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import maven4migrate.xml.XmlComment;
import maven4migrate.xml.XmlEditor;
import maven4migrate.xml.XmlElement;
import maven4migrate.xml.XmlEscaping;
import maven4migrate.xml.XmlText;

/** Edits that several rules need: adding properties and managed plugins, removing elements with their containers. */
public final class PomEdits {

    /** Top-level elements before which a new {@code <properties>} block is inserted, in priority order. */
    private static final List<String> PROPERTIES_BEFORE =
            List.of("dependencyManagement", "dependencies", "build", "reporting", "profiles");

    private PomEdits() {}

    /**
     * Adds {@code <name>value</name>} to the top-level {@code <properties>}; creates the block (before
     * dependencyManagement/dependencies/build/reporting/profiles, else at the end) if there is none.
     */
    public static void addProperty(XmlEditor editor, XmlElement project, String name, String value) {
        String property = "<" + name + ">" + XmlEscaping.escapeText(value) + "</" + name + ">";
        Optional<XmlElement> properties = project.child("properties");
        if (properties.isPresent()) {
            editor.append(properties.get(), property);
            return;
        }
        String block = "<properties>\n\t" + property + "\n</properties>";
        for (String successor : PROPERTIES_BEFORE) {
            Optional<XmlElement> before = project.child(successor);
            if (before.isPresent()) {
                editor.insertBefore(before.get(), block);
                return;
            }
        }
        editor.append(project, block);
    }

    /**
     * Adds plugin entries (a fragment of {@code <plugin>} elements) to {@code build/pluginManagement/plugins},
     * creating the missing containers. A new {@code <build>} goes before reporting/profiles, a new
     * {@code <pluginManagement>} before {@code <plugins>}.
     */
    public static void addManagedPlugins(XmlEditor editor, XmlElement project, String plugins) {
        Optional<XmlElement> build = project.child("build");
        if (build.isEmpty()) {
            String block = "<build>\n\t<pluginManagement>\n\t\t<plugins>\n" + indent(plugins, 3)
                    + "\n\t\t</plugins>\n\t</pluginManagement>\n</build>";
            insertBeforeFirstOrAppend(editor, project, block, "reporting", "profiles");
            return;
        }
        Optional<XmlElement> management = build.get().child("pluginManagement");
        if (management.isEmpty()) {
            String block =
                    "<pluginManagement>\n\t<plugins>\n" + indent(plugins, 2) + "\n\t</plugins>\n</pluginManagement>";
            insertBeforeFirstOrAppend(editor, build.get(), block, "plugins");
            return;
        }
        Optional<XmlElement> list = management.get().child("plugins");
        if (list.isEmpty()) {
            editor.append(management.get(), "<plugins>\n" + indent(plugins, 1) + "\n</plugins>");
        } else {
            editor.append(list.get(), plugins);
        }
    }

    /**
     * Removes the given elements. Containers whose name is in {@code prunable} and that would be left with nothing
     * but whitespace and comments are removed as well (the comments described the removed content). Only the
     * outermost removed element of each subtree produces an edit.
     */
    public static void removePruning(XmlEditor editor, Set<XmlElement> elements, Set<String> prunable) {
        Set<XmlElement> removed = Collections.newSetFromMap(new IdentityHashMap<>());
        removed.addAll(elements);
        boolean grew = true;
        while (grew) {
            grew = false;
            for (XmlElement element : new ArrayList<>(removed)) {
                Optional<XmlElement> parent = element.parent();
                if (parent.isPresent()
                        && !removed.contains(parent.get())
                        && prunable.contains(parent.get().name())
                        && isEmptyWithout(parent.get(), removed)) {
                    removed.add(parent.get());
                    grew = true;
                }
            }
        }
        for (XmlElement element : removed) {
            if (element.parent().map(p -> !removed.contains(p)).orElse(true)) {
                editor.remove(element);
            }
        }
    }

    private static boolean isEmptyWithout(XmlElement container, Set<XmlElement> removed) {
        return container.children().stream()
                .allMatch(node -> (node instanceof XmlElement e && removed.contains(e))
                        || (node instanceof XmlText t && t.isBlank())
                        || node instanceof XmlComment);
    }

    /** Inserts before the first child with one of the names, or appends to the parent. */
    private static void insertBeforeFirstOrAppend(XmlEditor editor, XmlElement parent, String block, String... names) {
        Optional<XmlElement> before = firstChild(parent, names);
        if (before.isPresent()) {
            editor.insertBefore(before.get(), block);
        } else {
            editor.append(parent, block);
        }
    }

    /** The first child element (in document order) whose name is one of the given names. */
    public static Optional<XmlElement> firstChild(XmlElement parent, String... names) {
        List<String> wanted = List.of(names);
        return parent.elements().stream().filter(e -> wanted.contains(e.name())).findFirst();
    }

    /** Prefixes every line of a fragment with the given number of indentation levels. */
    public static String indent(String fragment, int levels) {
        return fragment.replaceAll("(?m)^", "\t".repeat(levels));
    }
}
