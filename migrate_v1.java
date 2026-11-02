/*
 * migrate_v1.java - Phase 1 (functional) Maven 3 -> Maven 4 migration script.
 *
 * Run (JDK 17+, nothing else needed):
 *     java migrate_v1.java [options] <project-dir>
 *
 * The script migrates every POM of the reactor rooted at <project-dir> to POM model 4.1.0,
 * fixes everything Maven 4 rejects, removes what Maven 4 makes redundant and adopts Maven 4
 * features. Every rule carries a source reference (S<n>) that points into SOURCES.md.
 *
 * This is the Phase 1 version: one self-contained file. The Phase 2 rebuild (migrate_v2.java +
 * v2/) has the same behaviour with a rule-per-file architecture.
 */

import java.io.IOException;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.xml.parsers.SAXParserFactory;

public class migrate_v1 {

    static final String TOOL_VERSION = "1.0.0";
    static final String DEFAULT_MAVEN_VERSION = "4.0.0-rc-7"; // S1, S2: latest 4.x release on 2026-10-22
    static final int DEFAULT_JAVA_VERSION = 21;
    static final String MODEL_VERSION = "4.1.0";
    static final String NS_410 = "http://maven.apache.org/POM/4.1.0";
    static final String XSD_410 = "http://maven.apache.org/POM/4.1.0 https://maven.apache.org/xsd/maven-4.1.0.xsd";
    /** U+FEFF; written as a number so that this file stays pure ASCII (JDK 17 reads sources in the platform charset). */
    static final char BYTE_ORDER_MARK = 0xFEFF;

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        Options opts;
        try {
            opts = Options.parse(args);
        } catch (UsageException e) {
            err.println("error: " + e.getMessage());
            err.println();
            err.println(Options.USAGE);
            return 1;
        }
        if (opts.help) {
            out.println(Options.USAGE);
            return 0;
        }
        if (opts.listRules) {
            for (RuleInfo r : RULES) {
                out.printf("%-26s %-9s %s%n", r.id, r.optional ? "optional" : "required", r.description);
            }
            return 0;
        }
        Report report = new Report();
        Project project;
        try {
            project = Project.load(opts.projectDir, report);
        } catch (MigrationException e) {
            err.println("error: " + e.getMessage());
            return 2;
        }
        Ctx ctx = new Ctx(project, report, opts);
        try {
            for (RuleInfo rule : RULES) {
                if (opts.isEnabled(rule)) {
                    rule.action.accept(ctx);
                }
            }
            project.verify();
            if (!opts.dryRun) {
                project.writeAll();
            }
        } catch (MigrationException e) {
            err.println("error: " + e.getMessage());
            err.println("No files were modified.");
            return 2;
        }
        if (opts.json) {
            PrintStream utf8 = new PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true,
                    StandardCharsets.UTF_8);
            utf8.println(report.toJson(opts, project));
            utf8.flush();
        } else {
            report.printText(out, opts, project);
        }
        return 0;
    }

    // =====================================================================================
    // Options
    // =====================================================================================

    static final class UsageException extends Exception {
        UsageException(String m) {
            super(m);
        }
    }

    static final class MigrationException extends RuntimeException {
        MigrationException(String m) {
            super(m);
        }
    }

    static final class Options {
        static final String USAGE = String.join("\n",
                "Usage: java migrate_v1.java [options] <project-dir>",
                "",
                "Migrates the Maven 3 project in <project-dir> to Maven 4 (POM model 4.1.0).",
                "",
                "Options:",
                "  --dry-run                     show what would change, write nothing",
                "  --format text|json            output format of the change log (default: text)",
                "  --maven-version <version>     target Maven 4 version (default: " + DEFAULT_MAVEN_VERSION + ")",
                "  --java-version <n>            target Java release (default: " + DEFAULT_JAVA_VERSION + ")",
                "  --disable <rule-id>[,...]     disable optional rules by id (see --list-rules)",
                "  --list-rules                  list all rules and exit",
                "  --help                        show this help",
                "",
                "Opt-out flags for judgment-call modernizations (all enabled by default):",
                "  --no-subprojects              keep <modules> instead of <subprojects>",
                "  --no-subproject-discovery     keep explicit <subprojects> lists",
                "  --no-inherited-coordinates    keep groupId/version that equal the parent's",
                "  --no-parent-inference         keep full <parent> coordinates",
                "  --no-dependency-inference     keep versions of dependencies on reactor modules",
                "  --no-java-upgrade             do not touch the Java release level",
                "  --keep-source-target          raise source/target but do not convert them to release",
                "  --minimal-plugin-upgrades     only raise plugins to the Maven 4 minimum, not to Maven 4 defaults",
                "  --no-plugin-locking           do not add pluginManagement entries for default-binding plugins",
                "  --keep-flatten-plugin         keep flatten-maven-plugin",
                "  --keep-encoding-properties    keep UTF-8 encoding properties",
                "  --no-bom-packaging            keep packaging 'pom' for BOM POMs");

        Path projectDir;
        boolean dryRun;
        boolean json;
        boolean help;
        boolean listRules;
        String mavenVersion = DEFAULT_MAVEN_VERSION;
        int javaVersion = DEFAULT_JAVA_VERSION;
        boolean keepSourceTarget;
        boolean minimalPluginUpgrades;
        final Set<String> disabled = new LinkedHashSet<>();

        static final Map<String, String> FLAG_TO_RULE = Map.ofEntries(
                Map.entry("--no-subprojects", "subprojects"),
                Map.entry("--no-subproject-discovery", "subproject-discovery"),
                Map.entry("--no-inherited-coordinates", "inherited-coordinates"),
                Map.entry("--no-parent-inference", "parent-inference"),
                Map.entry("--no-dependency-inference", "dependency-inference"),
                Map.entry("--no-java-upgrade", "java-release"),
                Map.entry("--no-plugin-locking", "lock-plugin-versions"),
                Map.entry("--keep-flatten-plugin", "flatten-plugin"),
                Map.entry("--keep-encoding-properties", "encoding-properties"),
                Map.entry("--no-bom-packaging", "bom-packaging"));

        static Options parse(String[] args) throws UsageException {
            Options o = new Options();
            List<String> positional = new ArrayList<>();
            for (int i = 0; i < args.length; i++) {
                String a = args[i];
                String value = null;
                int eq = a.indexOf('=');
                if (a.startsWith("--") && eq > 0) {
                    value = a.substring(eq + 1);
                    a = a.substring(0, eq);
                }
                switch (a) {
                    case "--dry-run" -> o.dryRun = true;
                    case "--help", "-h" -> o.help = true;
                    case "--list-rules" -> o.listRules = true;
                    case "--keep-source-target" -> o.keepSourceTarget = true;
                    case "--minimal-plugin-upgrades" -> o.minimalPluginUpgrades = true;
                    case "--format" -> {
                        String f = value != null ? value : next(args, ++i, a);
                        if (f.equals("json")) {
                            o.json = true;
                        } else if (!f.equals("text")) {
                            throw new UsageException("--format must be 'text' or 'json'");
                        }
                    }
                    case "--maven-version" -> {
                        o.mavenVersion = value != null ? value : next(args, ++i, a);
                        if (!o.mavenVersion.matches("4\\.[0-9].*")) {
                            throw new UsageException("--maven-version must be a Maven 4.x version, got " + o.mavenVersion);
                        }
                    }
                    case "--java-version" -> {
                        String v = value != null ? value : next(args, ++i, a);
                        try {
                            o.javaVersion = Integer.parseInt(v);
                        } catch (NumberFormatException e) {
                            throw new UsageException("--java-version must be a number, got " + v);
                        }
                        if (o.javaVersion < 8 || o.javaVersion > 99) {
                            throw new UsageException("--java-version must be between 8 and 99");
                        }
                    }
                    case "--disable" -> {
                        String v = value != null ? value : next(args, ++i, a);
                        for (String id : v.split(",")) {
                            o.disable(id.trim());
                        }
                    }
                    default -> {
                        if (FLAG_TO_RULE.containsKey(a)) {
                            o.disable(FLAG_TO_RULE.get(a));
                        } else if (a.startsWith("-")) {
                            throw new UsageException("unknown option " + a);
                        } else {
                            positional.add(a);
                        }
                    }
                }
            }
            if (o.help || o.listRules) {
                return o;
            }
            if (positional.size() != 1) {
                throw new UsageException("exactly one <project-dir> is required");
            }
            o.projectDir = Path.of(positional.get(0)).toAbsolutePath().normalize();
            return o;
        }

        private void disable(String id) throws UsageException {
            RuleInfo r = RULES.stream().filter(x -> x.id.equals(id)).findFirst().orElse(null);
            if (r == null) {
                throw new UsageException("unknown rule id '" + id + "' (see --list-rules)");
            }
            if (!r.optional) {
                throw new UsageException("rule '" + id + "' is required for Maven 4 and cannot be disabled");
            }
            disabled.add(id);
        }

        private static String next(String[] args, int i, String opt) throws UsageException {
            if (i >= args.length) {
                throw new UsageException(opt + " requires a value");
            }
            return args[i];
        }

        boolean isEnabled(RuleInfo r) {
            if (r.id.equals("subproject-discovery") && disabled.contains("subprojects")) {
                return false;
            }
            return !disabled.contains(r.id);
        }
    }

    // =====================================================================================
    // Report
    // =====================================================================================

    record Change(String file, String rule, String message) {}

    record Finding(String file, String rule, String severity, String message) {}

    static final class Report {
        final List<Change> changes = new ArrayList<>();
        final List<Finding> findings = new ArrayList<>();
        final Set<String> findingKeys = new HashSet<>();

        void change(String file, String rule, String message) {
            changes.add(new Change(file, rule, message));
        }

        void warn(String file, String rule, String message) {
            finding(file, rule, "warning", message);
        }

        void info(String file, String rule, String message) {
            finding(file, rule, "info", message);
        }

        private void finding(String file, String rule, String severity, String message) {
            if (findingKeys.add(file + "|" + rule + "|" + severity + "|" + message)) {
                findings.add(new Finding(file, rule, severity, message));
            }
        }

        long count(String severity) {
            return findings.stream().filter(f -> f.severity.equals(severity)).count();
        }

        Set<String> changedFiles() {
            return changes.stream().map(Change::file).collect(Collectors.toCollection(TreeSet::new));
        }

        void printText(PrintStream out, Options o, Project p) {
            out.println("Maven 4 migration of " + p.root);
            out.println("  target: Maven " + o.mavenVersion + ", POM model " + MODEL_VERSION + ", Java " + o.javaVersion
                    + (o.dryRun ? "  [DRY RUN - nothing is written]" : ""));
            out.println();
            for (Change c : changes) {
                out.println("CHANGE  " + c.file + " [" + c.rule + "] " + c.message);
            }
            if (!changes.isEmpty()) {
                out.println();
            }
            out.println("Summary");
            out.println("  files " + (o.dryRun ? "that would change" : "changed") + ": " + changedFiles().size()
                    + ", changes: " + changes.size());
            List<Finding> warnings = findings.stream().filter(f -> f.severity.equals("warning")).toList();
            List<Finding> infos = findings.stream().filter(f -> f.severity.equals("info")).toList();
            out.println("  problems that need manual attention: " + warnings.size());
            for (Finding f : warnings) {
                out.println("    WARNING " + f.file + " [" + f.rule + "] " + f.message);
            }
            out.println("  notes: " + infos.size());
            for (Finding f : infos) {
                out.println("    INFO    " + f.file + " [" + f.rule + "] " + f.message);
            }
            out.println();
            out.println("Rules (why each change was made; sources in SOURCES.md):");
            Set<String> used = new LinkedHashSet<>();
            changes.forEach(c -> used.add(c.rule));
            findings.forEach(f -> used.add(f.rule));
            for (RuleInfo r : RULES) {
                if (used.contains(r.id)) {
                    out.println("  " + r.id + ": " + r.rationale + " [" + r.source + "]");
                }
            }
            if (o.dryRun) {
                out.println();
                out.println("Dry run: no files were written.");
            }
        }

        String toJson(Options o, Project p) {
            StringBuilder sb = new StringBuilder();
            sb.append("{\n");
            sb.append("  \"tool\": \"maven4-migrate\",\n");
            sb.append("  \"toolVersion\": ").append(Json.str(TOOL_VERSION)).append(",\n");
            sb.append("  \"projectDir\": ").append(Json.str(p.root.toString())).append(",\n");
            sb.append("  \"dryRun\": ").append(o.dryRun).append(",\n");
            sb.append("  \"mavenVersion\": ").append(Json.str(o.mavenVersion)).append(",\n");
            sb.append("  \"modelVersion\": ").append(Json.str(MODEL_VERSION)).append(",\n");
            sb.append("  \"javaVersion\": ").append(o.javaVersion).append(",\n");
            sb.append("  \"rules\": [\n");
            for (int i = 0; i < RULES.size(); i++) {
                RuleInfo r = RULES.get(i);
                sb.append("    {\"id\": ").append(Json.str(r.id))
                        .append(", \"required\": ").append(!r.optional)
                        .append(", \"enabled\": ").append(o.isEnabled(r))
                        .append(", \"description\": ").append(Json.str(r.description))
                        .append(", \"rationale\": ").append(Json.str(r.rationale))
                        .append(", \"source\": ").append(Json.str(r.source)).append("}")
                        .append(i + 1 < RULES.size() ? ",\n" : "\n");
            }
            sb.append("  ],\n");
            sb.append("  \"changes\": [\n");
            for (int i = 0; i < changes.size(); i++) {
                Change c = changes.get(i);
                sb.append("    {\"file\": ").append(Json.str(c.file))
                        .append(", \"rule\": ").append(Json.str(c.rule))
                        .append(", \"message\": ").append(Json.str(c.message)).append("}")
                        .append(i + 1 < changes.size() ? ",\n" : "\n");
            }
            sb.append("  ],\n");
            sb.append("  \"findings\": [\n");
            for (int i = 0; i < findings.size(); i++) {
                Finding f = findings.get(i);
                sb.append("    {\"file\": ").append(Json.str(f.file))
                        .append(", \"rule\": ").append(Json.str(f.rule))
                        .append(", \"severity\": ").append(Json.str(f.severity))
                        .append(", \"message\": ").append(Json.str(f.message)).append("}")
                        .append(i + 1 < findings.size() ? ",\n" : "\n");
            }
            sb.append("  ],\n");
            sb.append("  \"summary\": {\"filesChanged\": ").append(changedFiles().size())
                    .append(", \"changes\": ").append(changes.size())
                    .append(", \"warnings\": ").append(count("warning"))
                    .append(", \"infos\": ").append(count("info")).append("}\n");
            sb.append("}");
            return sb.toString();
        }
    }

    static final class Json {
        static String str(String s) {
            StringBuilder sb = new StringBuilder("\"");
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"' -> sb.append("\\\"");
                    case '\\' -> sb.append("\\\\");
                    case '\n' -> sb.append("\\n");
                    case '\r' -> sb.append("\\r");
                    case '\t' -> sb.append("\\t");
                    default -> {
                        if (c < 0x20) {
                            sb.append(String.format("\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                    }
                }
            }
            return sb.append('"').toString();
        }
    }

    // =====================================================================================
    // Lossless XML: tokenizer with exact source offsets, edits as text splices
    // =====================================================================================

    static final class XmlException extends Exception {
        XmlException(String m) {
            super(m);
        }
    }

    abstract static class Node {
        int start;
        int end;
        Element parent;
    }

    static final class Text extends Node {
        boolean cdata;
        String raw;

        String value() {
            return cdata ? raw : Xml.decode(raw);
        }

        boolean isBlank() {
            return !cdata && raw.isBlank();
        }
    }

    static final class Comment extends Node {}

    static final class Misc extends Node {}

    static final class Attr {
        String name;
        String value;
        int start;
        int end;
        int valueStart;
        int valueEnd;
    }

    static final class Element extends Node {
        String name;
        int nameStart;
        int nameEnd;
        int startTagEnd;
        int endTagStart = -1;
        int endNameStart = -1;
        int endNameEnd = -1;
        boolean selfClosing;
        final List<Attr> attrs = new ArrayList<>();
        final List<Node> children = new ArrayList<>();

        List<Element> elements() {
            List<Element> r = new ArrayList<>();
            for (Node n : children) {
                if (n instanceof Element e) {
                    r.add(e);
                }
            }
            return r;
        }

        Element child(String n) {
            for (Node c : children) {
                if (c instanceof Element e && e.name.equals(n)) {
                    return e;
                }
            }
            return null;
        }

        List<Element> children(String n) {
            List<Element> r = new ArrayList<>();
            for (Node c : children) {
                if (c instanceof Element e && e.name.equals(n)) {
                    r.add(e);
                }
            }
            return r;
        }

        Element path(String... names) {
            Element cur = this;
            for (String n : names) {
                if (cur == null) {
                    return null;
                }
                cur = cur.child(n);
            }
            return cur;
        }

        String text() {
            StringBuilder sb = new StringBuilder();
            for (Node c : children) {
                if (c instanceof Text t) {
                    sb.append(t.value());
                }
            }
            return sb.toString().trim();
        }

        String childText(String n) {
            Element c = child(n);
            return c == null ? null : c.text();
        }

        String attr(String n) {
            Attr a = attrNode(n);
            return a == null ? null : a.value;
        }

        Attr attrNode(String n) {
            for (Attr a : attrs) {
                if (a.name.equals(n)) {
                    return a;
                }
            }
            return null;
        }

        boolean hasComments() {
            return children.stream().anyMatch(c -> c instanceof Comment);
        }

        boolean hasOnlyWhitespace() {
            for (Node c : children) {
                if (!(c instanceof Text t) || !t.isBlank()) {
                    return false;
                }
            }
            return true;
        }

        String pathString() {
            Deque<String> names = new ArrayDeque<>();
            for (Element e = this; e != null; e = e.parent) {
                names.addFirst(e.name);
            }
            return "/" + String.join("/", names);
        }

        void walk(java.util.function.Consumer<Element> f) {
            f.accept(this);
            for (Element c : elements()) {
                c.walk(f);
            }
        }
    }

    static final class XmlDoc {
        final String text;
        final Element root;

        XmlDoc(String text, Element root) {
            this.text = text;
            this.root = root;
        }
    }

    static final class Xml {
        static XmlDoc parse(String s) throws XmlException {
            return new XmlParser(s).parse();
        }

        static String decode(String raw) {
            if (raw.indexOf('&') < 0) {
                return raw;
            }
            StringBuilder sb = new StringBuilder();
            int i = 0;
            while (i < raw.length()) {
                char c = raw.charAt(i);
                if (c == '&') {
                    int semi = raw.indexOf(';', i);
                    if (semi > i) {
                        String ent = raw.substring(i + 1, semi);
                        String rep = switch (ent) {
                            case "lt" -> "<";
                            case "gt" -> ">";
                            case "amp" -> "&";
                            case "quot" -> "\"";
                            case "apos" -> "'";
                            default -> numericEntity(ent);
                        };
                        if (rep != null) {
                            sb.append(rep);
                            i = semi + 1;
                            continue;
                        }
                    }
                }
                sb.append(c);
                i++;
            }
            return sb.toString();
        }

        private static String numericEntity(String ent) {
            try {
                if (ent.startsWith("#x") || ent.startsWith("#X")) {
                    return new String(Character.toChars(Integer.parseInt(ent.substring(2), 16)));
                }
                if (ent.startsWith("#")) {
                    return new String(Character.toChars(Integer.parseInt(ent.substring(1))));
                }
            } catch (IllegalArgumentException e) {
                return null;
            }
            return null;
        }

        static String escape(String s) {
            return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        }

        static String escapeAttr(String s) {
            return escape(s).replace("\"", "&quot;");
        }
    }

    static final class XmlParser {
        private final String s;
        private int i;
        private Element root;
        private final Deque<Element> stack = new ArrayDeque<>();

        XmlParser(String s) {
            this.s = s;
        }

        XmlDoc parse() throws XmlException {
            int n = s.length();
            if (n > 0 && s.charAt(0) == BYTE_ORDER_MARK) {
                i = 1;
            }
            while (i < n) {
                if (s.charAt(i) == '<') {
                    if (s.startsWith("<!--", i)) {
                        int e = s.indexOf("-->", i + 4);
                        if (e < 0) {
                            fail("unterminated comment");
                        }
                        Comment c = new Comment();
                        c.start = i;
                        c.end = e + 3;
                        add(c);
                        i = e + 3;
                    } else if (s.startsWith("<![CDATA[", i)) {
                        if (stack.isEmpty()) {
                            fail("CDATA outside of the root element");
                        }
                        int e = s.indexOf("]]>", i + 9);
                        if (e < 0) {
                            fail("unterminated CDATA section");
                        }
                        Text t = new Text();
                        t.cdata = true;
                        t.raw = s.substring(i + 9, e);
                        t.start = i;
                        t.end = e + 3;
                        add(t);
                        i = e + 3;
                    } else if (s.startsWith("<?", i)) {
                        int e = s.indexOf("?>", i + 2);
                        if (e < 0) {
                            fail("unterminated processing instruction");
                        }
                        Misc m = new Misc();
                        m.start = i;
                        m.end = e + 2;
                        add(m);
                        i = e + 2;
                    } else if (s.startsWith("<!", i)) {
                        int depth = 0;
                        int j = i + 2;
                        while (j < n) {
                            char ch = s.charAt(j);
                            if (ch == '[') {
                                depth++;
                            } else if (ch == ']') {
                                depth--;
                            } else if (ch == '>' && depth <= 0) {
                                break;
                            }
                            j++;
                        }
                        if (j >= n) {
                            fail("unterminated declaration");
                        }
                        Misc m = new Misc();
                        m.start = i;
                        m.end = j + 1;
                        add(m);
                        i = j + 1;
                    } else if (s.startsWith("</", i)) {
                        endTag();
                    } else {
                        startTag();
                    }
                } else {
                    int e = s.indexOf('<', i);
                    if (e < 0) {
                        e = n;
                    }
                    Text t = new Text();
                    t.raw = s.substring(i, e);
                    t.start = i;
                    t.end = e;
                    if (stack.isEmpty()) {
                        if (!t.raw.isBlank()) {
                            fail("text outside of the root element");
                        }
                    } else {
                        add(t);
                    }
                    i = e;
                }
            }
            if (!stack.isEmpty()) {
                fail("element <" + stack.peek().name + "> is not closed");
            }
            if (root == null) {
                fail("no root element");
            }
            return new XmlDoc(s, root);
        }

        private void add(Node node) {
            Element p = stack.peek();
            if (p != null) {
                node.parent = p;
                p.children.add(node);
            }
        }

        private int scanName(int from) {
            int j = from;
            while (j < s.length()) {
                char c = s.charAt(j);
                if (Character.isLetterOrDigit(c) || c == '_' || c == ':' || c == '-' || c == '.' || c > 0x7f) {
                    j++;
                } else {
                    break;
                }
            }
            return j;
        }

        private int skipWs(int j) {
            while (j < s.length() && Character.isWhitespace(s.charAt(j))) {
                j++;
            }
            return j;
        }

        private void endTag() throws XmlException {
            int ns = i + 2;
            int ne = scanName(ns);
            String name = s.substring(ns, ne);
            int j = skipWs(ne);
            if (j >= s.length() || s.charAt(j) != '>') {
                fail("malformed end tag </" + name + ">");
            }
            Element cur = stack.poll();
            if (cur == null) {
                fail("unexpected end tag </" + name + ">");
            }
            if (!cur.name.equals(name)) {
                fail("end tag </" + name + "> does not match <" + cur.name + ">");
            }
            cur.endTagStart = i;
            cur.endNameStart = ns;
            cur.endNameEnd = ne;
            cur.end = j + 1;
            i = j + 1;
        }

        private void startTag() throws XmlException {
            Element el = new Element();
            el.start = i;
            el.nameStart = i + 1;
            el.nameEnd = scanName(i + 1);
            if (el.nameEnd == el.nameStart) {
                fail("malformed start tag");
            }
            el.name = s.substring(el.nameStart, el.nameEnd);
            int j = el.nameEnd;
            while (true) {
                int k = skipWs(j);
                if (k >= s.length()) {
                    fail("unterminated start tag <" + el.name + ">");
                }
                char c = s.charAt(k);
                if (c == '/' && k + 1 < s.length() && s.charAt(k + 1) == '>') {
                    el.selfClosing = true;
                    j = k + 2;
                    break;
                }
                if (c == '>') {
                    j = k + 1;
                    break;
                }
                if (k == j) {
                    fail("missing whitespace before attribute in <" + el.name + ">");
                }
                Attr a = new Attr();
                a.start = k;
                int an = scanName(k);
                if (an == k) {
                    fail("malformed attribute in <" + el.name + ">");
                }
                a.name = s.substring(k, an);
                int eq = skipWs(an);
                if (eq >= s.length() || s.charAt(eq) != '=') {
                    fail("attribute " + a.name + " without value in <" + el.name + ">");
                }
                int q = skipWs(eq + 1);
                if (q >= s.length() || (s.charAt(q) != '"' && s.charAt(q) != '\'')) {
                    fail("unquoted attribute " + a.name + " in <" + el.name + ">");
                }
                int qe = s.indexOf(s.charAt(q), q + 1);
                if (qe < 0) {
                    fail("unterminated attribute value in <" + el.name + ">");
                }
                a.valueStart = q + 1;
                a.valueEnd = qe;
                a.value = Xml.decode(s.substring(q + 1, qe));
                a.end = qe + 1;
                el.attrs.add(a);
                j = qe + 1;
            }
            el.startTagEnd = j;
            if (stack.isEmpty()) {
                if (root != null) {
                    fail("more than one root element");
                }
                root = el;
            } else {
                add(el);
            }
            if (el.selfClosing) {
                el.end = j;
            } else {
                stack.push(el);
            }
            i = j;
        }

        private void fail(String msg) throws XmlException {
            int line = 1;
            int col = 1;
            for (int k = 0; k < Math.min(i, s.length()); k++) {
                if (s.charAt(k) == '\n') {
                    line++;
                    col = 1;
                } else {
                    col++;
                }
            }
            throw new XmlException(msg + " (line " + line + ", column " + col + ")");
        }
    }

    record Edit(int start, int end, String text, int seq) {}

    /** Collects text-splice edits against one parsed document and applies them in one go. */
    static final class Editor {
        final XmlDoc doc;
        final String s;
        final List<Edit> edits = new ArrayList<>();
        private int seq;
        final String nl;
        final String unit;

        Editor(XmlDoc doc) {
            this.doc = doc;
            this.s = doc.text;
            this.nl = s.contains("\r\n") ? "\r\n" : "\n";
            this.unit = detectUnit();
        }

        boolean isEmpty() {
            return edits.isEmpty();
        }

        void replace(int start, int end, String text) {
            edits.add(new Edit(start, end, text, seq++));
        }

        String apply() {
            List<Edit> sorted = new ArrayList<>(edits);
            sorted.sort(Comparator.comparingInt(Edit::start).thenComparingInt(Edit::seq));
            for (int k = 1; k < sorted.size(); k++) {
                Edit a = sorted.get(k - 1);
                Edit b = sorted.get(k);
                if (b.start < a.end) {
                    throw new MigrationException("internal error: overlapping edits at offset " + b.start);
                }
            }
            StringBuilder sb = new StringBuilder(s.length() + 256);
            int pos = 0;
            for (Edit e : sorted) {
                sb.append(s, pos, e.start).append(e.text);
                pos = e.end;
            }
            sb.append(s, pos, s.length());
            return sb.toString();
        }

        private String detectUnit() {
            Element root = doc.root;
            String rootIndent = indentOf(root);
            for (Element c : root.elements()) {
                String ci = indentOf(c);
                if (ci.length() > rootIndent.length() && ci.startsWith(rootIndent)) {
                    return ci.substring(rootIndent.length());
                }
            }
            return "  ";
        }

        /** Whitespace between the start of the node's line and the node, or "" if other text precedes it. */
        String indentOf(Node n) {
            int k = n.start;
            while (k > 0 && (s.charAt(k - 1) == ' ' || s.charAt(k - 1) == '\t')) {
                k--;
            }
            if (k == 0 || s.charAt(k - 1) == '\n' || s.charAt(k - 1) == '\r') {
                return s.substring(k, n.start);
            }
            return "";
        }

        boolean atLineStart(Node n) {
            int k = n.start;
            while (k > 0 && (s.charAt(k - 1) == ' ' || s.charAt(k - 1) == '\t')) {
                k--;
            }
            return k == 0 || s.charAt(k - 1) == '\n' || s.charAt(k - 1) == '\r';
        }

        String childIndent(Element parent) {
            List<Element> kids = parent.elements();
            if (!kids.isEmpty()) {
                String ind = indentOf(kids.get(kids.size() - 1));
                if (!ind.isEmpty()) {
                    return ind;
                }
            }
            return indentOf(parent) + unit;
        }

        /** Renders a fragment whose lines are indented with '\t' per level into document style. */
        String render(String fragment, String baseIndent) {
            String[] lines = fragment.split("\n", -1);
            StringBuilder sb = new StringBuilder();
            for (int k = 0; k < lines.length; k++) {
                String line = lines[k];
                int tabs = 0;
                while (tabs < line.length() && line.charAt(tabs) == '\t') {
                    tabs++;
                }
                if (k > 0) {
                    sb.append(nl);
                }
                sb.append(baseIndent).append(unit.repeat(tabs)).append(line.substring(tabs));
            }
            return sb.toString();
        }

        void setText(Element el, String value) {
            String esc = Xml.escape(value);
            if (el.selfClosing) {
                String open = s.substring(el.start, el.startTagEnd - 2).stripTrailing() + ">";
                replace(el.start, el.end, open + esc + "</" + el.name + ">");
            } else {
                replace(el.startTagEnd, el.endTagStart, esc);
            }
        }

        /** Replaces only the trimmed text, keeping surrounding whitespace inside the element. */
        void setTrimmedText(Element el, String value) {
            if (el.selfClosing || el.children.size() != 1 || !(el.children.get(0) instanceof Text t) || t.cdata) {
                setText(el, value);
                return;
            }
            String raw = t.raw;
            int lead = 0;
            while (lead < raw.length() && Character.isWhitespace(raw.charAt(lead))) {
                lead++;
            }
            int trail = raw.length();
            while (trail > lead && Character.isWhitespace(raw.charAt(trail - 1))) {
                trail--;
            }
            replace(t.start + lead, t.start + trail, Xml.escape(value));
        }

        void rename(Element el, String newName) {
            replace(el.nameStart, el.nameEnd, newName);
            if (!el.selfClosing) {
                replace(el.endNameStart, el.endNameEnd, newName);
            }
        }

        /** Removes a node; if it sits alone on its line(s), the whole line is removed. */
        void remove(Node n) {
            int[] r = lineRange(n);
            replace(r[0], r[1], "");
        }

        int[] lineRange(Node n) {
            int st = n.start;
            int en = n.end;
            int ls = st;
            while (ls > 0 && (s.charAt(ls - 1) == ' ' || s.charAt(ls - 1) == '\t')) {
                ls--;
            }
            boolean atLineStart = ls == 0 || s.charAt(ls - 1) == '\n' || s.charAt(ls - 1) == '\r';
            int le = en;
            while (le < s.length() && (s.charAt(le) == ' ' || s.charAt(le) == '\t')) {
                le++;
            }
            boolean atLineEnd = le == s.length() || s.charAt(le) == '\n' || s.charAt(le) == '\r';
            if (atLineStart && atLineEnd) {
                st = ls;
                en = skipNewline(le);
                // Avoid leaving two blank lines where the removed element was surrounded by blank lines.
                int next = blankLineEnd(en);
                if (next > en && previousLineBlank(st)) {
                    en = next;
                }
            }
            return new int[] {st, en};
        }

        private int skipNewline(int k) {
            if (k < s.length() && s.charAt(k) == '\r') {
                k++;
            }
            if (k < s.length() && s.charAt(k) == '\n') {
                k++;
            }
            return k;
        }

        /** If the line starting at k is blank, the index after its newline; otherwise -1. */
        private int blankLineEnd(int k) {
            int j = k;
            while (j < s.length() && (s.charAt(j) == ' ' || s.charAt(j) == '\t')) {
                j++;
            }
            if (j < s.length() && (s.charAt(j) == '\n' || s.charAt(j) == '\r')) {
                return skipNewline(j);
            }
            return -1;
        }

        /** Whether the line before the line that starts at lineStart is blank. */
        private boolean previousLineBlank(int lineStart) {
            int k = lineStart - 1;
            if (k < 0) {
                return false;
            }
            if (s.charAt(k) == '\n') {
                k--;
            }
            if (k >= 0 && s.charAt(k) == '\r') {
                k--;
            }
            while (k >= 0 && (s.charAt(k) == ' ' || s.charAt(k) == '\t')) {
                k--;
            }
            return k >= 0 && (s.charAt(k) == '\n' || s.charAt(k) == '\r');
        }

        void replaceElement(Element el, String xml) {
            replace(el.start, el.end, xml);
        }

        void setAttr(Element el, String name, String value) {
            Attr a = el.attrNode(name);
            if (a != null) {
                replace(a.valueStart, a.valueEnd, Xml.escapeAttr(value));
                return;
            }
            int pos = el.attrs.isEmpty() ? el.nameEnd : el.attrs.get(el.attrs.size() - 1).end;
            replace(pos, pos, " " + name + "=\"" + Xml.escapeAttr(value) + "\"");
        }

        void removeAttr(Element el, String name) {
            Attr a = el.attrNode(name);
            if (a == null) {
                return;
            }
            int st = a.start;
            while (st > 0 && Character.isWhitespace(s.charAt(st - 1))) {
                st--;
            }
            replace(st, a.end, "");
        }

        /** Appends a fragment ('\t'-indented, '\n'-separated) as the last child of parent. */
        void append(Element parent, String fragment) {
            String ci = childIndent(parent);
            String body = render(fragment, ci);
            if (parent.selfClosing) {
                String open = s.substring(parent.start, parent.startTagEnd - 2).stripTrailing() + ">";
                replace(parent.start, parent.end,
                        open + nl + body + nl + indentOf(parent) + "</" + parent.name + ">");
                return;
            }
            Node last = null;
            for (Node c : parent.children) {
                if (!(c instanceof Text t && t.isBlank())) {
                    last = c;
                }
            }
            if (last == null) {
                replace(parent.startTagEnd, parent.endTagStart, nl + body + nl + indentOf(parent));
            } else {
                replace(last.end, last.end, nl + body);
            }
        }

        /** Inserts a fragment before the given sibling, on its own line. */
        void insertBefore(Node ref, String fragment) {
            String ind = indentOf(ref);
            if (ind.isEmpty() && !atLineStart(ref)) {
                replace(ref.start, ref.start, render(fragment, "") + " ");
                return;
            }
            int ls = ref.start - ind.length();
            replace(ls, ls, render(fragment, ind) + nl);
        }
    }

    // =====================================================================================
    // Project model: POM files, discovery, index, property resolution
    // =====================================================================================

    static final class Pom {
        final Path file;
        final String rel;
        final Charset charset;
        final boolean bom;
        final String originalText;
        String text;
        XmlDoc doc;
        boolean inReactor;
        final boolean saxOkOriginally;

        Pom(Path file, String rel, Charset charset, boolean bom, String text) throws XmlException {
            this.file = file;
            this.rel = rel;
            this.charset = charset;
            this.bom = bom;
            this.originalText = text;
            this.text = text;
            this.doc = Xml.parse(text);
            this.saxOkOriginally = saxWellFormed(text);
        }

        Element root() {
            return doc.root;
        }

        Path dir() {
            return file.getParent();
        }

        void update(String newText, String rule) {
            if (newText.equals(text)) {
                return;
            }
            try {
                doc = Xml.parse(newText);
            } catch (XmlException e) {
                throw new MigrationException("internal error: rule " + rule + " produced invalid XML in " + rel + ": "
                        + e.getMessage());
            }
            text = newText;
        }

        boolean changed() {
            return !text.equals(originalText);
        }
    }

    /** A non-POM text file inside the project (e.g. .mvn/maven.config), possibly created by the migration. */
    static final class ProjectFile {
        final Path file;
        final String rel;
        final String originalText; // null if the file does not exist yet
        String text;

        ProjectFile(Path file, String rel, String originalText) {
            this.file = file;
            this.rel = rel;
            this.originalText = originalText;
            this.text = originalText;
        }

        boolean changed() {
            return !Objects.equals(text, originalText);
        }
    }

    static boolean saxWellFormed(String text) {
        try {
            SAXParserFactory f = SAXParserFactory.newInstance();
            f.setNamespaceAware(true);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", false);
            f.setFeature("http://xml.org/sax/features/external-general-entities", false);
            f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            String body = !text.isEmpty() && text.charAt(0) == BYTE_ORDER_MARK ? text.substring(1) : text;
            f.newSAXParser().parse(new org.xml.sax.InputSource(new java.io.StringReader(body)),
                    new org.xml.sax.helpers.DefaultHandler());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    static final class Project {
        final Path root;
        final List<Pom> poms = new ArrayList<>();
        final Map<Path, Pom> byFile = new HashMap<>();
        final Map<Path, ProjectFile> files = new LinkedHashMap<>();
        final boolean mvnDirExisted;
        final Map<Path, Element> externalCache = new HashMap<>();

        Project(Path root) {
            this.root = root;
            this.mvnDirExisted = Files.isDirectory(root.resolve(".mvn"));
        }

        static Project load(Path dir, Report report) {
            if (!Files.isDirectory(dir)) {
                throw new MigrationException("project directory does not exist: " + dir);
            }
            Path real;
            try {
                real = dir.toRealPath();
            } catch (IOException e) {
                throw new MigrationException("cannot resolve project directory " + dir + ": " + e.getMessage());
            }
            Project p = new Project(real);
            Path rootPom = real.resolve("pom.xml");
            if (!Files.isRegularFile(rootPom)) {
                throw new MigrationException("no pom.xml in " + real);
            }
            p.discover(rootPom, report);
            return p;
        }

        String rel(Path file) {
            String r = root.relativize(file).toString().replace('\\', '/');
            return r.isEmpty() ? "." : r;
        }

        boolean inside(Path file) {
            Path n = file.toAbsolutePath().normalize();
            return n.startsWith(root);
        }

        Pom pom(Path file) {
            return byFile.get(file.toAbsolutePath().normalize());
        }

        Pom rootPom() {
            return poms.get(0);
        }

        /** Breadth-first discovery of reactor POMs via modules/subprojects, then in-project parents. */
        private void discover(Path rootPom, Report report) {
            Deque<Path> queue = new ArrayDeque<>();
            queue.add(rootPom.toAbsolutePath().normalize());
            Set<Path> seen = new HashSet<>();
            while (!queue.isEmpty()) {
                Path f = queue.poll();
                if (!seen.add(f)) {
                    continue;
                }
                Pom pom = loadPom(f);
                pom.inReactor = true;
                List<String> entries = moduleEntries(pom.root());
                if (entries.isEmpty()) {
                    entries = discoveredSubprojects(pom);
                }
                for (String entry : entries) {
                    if (entry.contains("${")) {
                        report.info(pom.rel, "discovery", "subproject path '" + entry
                                + "' contains a property expression; it was not migrated - run the script on it separately if needed");
                        continue;
                    }
                    Path target = pom.dir().resolve(entry).normalize();
                    if (Files.isDirectory(target)) {
                        target = target.resolve("pom.xml");
                    }
                    if (!inside(target)) {
                        report.warn(pom.rel, "discovery", "subproject '" + entry
                                + "' lies outside the project directory and was not migrated");
                        continue;
                    }
                    if (!Files.isRegularFile(target)) {
                        report.warn(pom.rel, "discovery", "subproject '" + entry + "' does not exist (no POM found)");
                        continue;
                    }
                    queue.add(target);
                }
            }
            // Parents inside the project that are not part of the reactor (Maven reads them via relativePath).
            for (int k = 0; k < poms.size(); k++) {
                Pom pom = poms.get(k);
                Path parentFile = parentFile(pom);
                if (parentFile == null || !inside(parentFile) || pom(parentFile) != null) {
                    continue;
                }
                Element parentRoot = externalRoot(parentFile);
                String aid = pom.root().child("parent").childText("artifactId");
                if (parentRoot != null && parentRoot.name.equals("project")
                        && (aid == null || aid.equals(parentRoot.childText("artifactId")))) {
                    loadPom(parentFile);
                }
            }
        }

        private Pom loadPom(Path f) {
            Pom existing = pom(f);
            if (existing != null) {
                return existing;
            }
            byte[] bytes;
            try {
                bytes = Files.readAllBytes(f);
            } catch (IOException e) {
                throw new MigrationException("cannot read " + rel(f) + ": " + e.getMessage());
            }
            boolean bom = bytes.length >= 3 && (bytes[0] & 0xff) == 0xEF && (bytes[1] & 0xff) == 0xBB
                    && (bytes[2] & 0xff) == 0xBF;
            Charset cs = detectCharset(bytes);
            String text;
            try {
                text = cs.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes, bom ? 3 : 0, bytes.length - (bom ? 3 : 0))).toString();
            } catch (CharacterCodingException e) {
                throw new MigrationException("cannot decode " + rel(f) + " as " + cs + ": " + e.getMessage());
            }
            Pom pom;
            try {
                pom = new Pom(f, rel(f), cs, bom, text);
            } catch (XmlException e) {
                throw new MigrationException("cannot parse " + rel(f) + ": " + e.getMessage());
            }
            if (!pom.root().name.equals("project")) {
                throw new MigrationException(rel(f) + " is not a POM (root element <" + pom.root().name + ">)");
            }
            poms.add(pom);
            byFile.put(f, pom);
            return pom;
        }

        static Charset detectCharset(byte[] bytes) {
            String head = new String(bytes, 0, Math.min(bytes.length, 200), StandardCharsets.ISO_8859_1);
            Matcher m = Pattern.compile("^(?:\\xEF\\xBB\\xBF)?<\\?xml[^>]*encoding=[\"']([A-Za-z0-9._-]+)[\"']").matcher(head);
            if (m.find()) {
                try {
                    return Charset.forName(m.group(1));
                } catch (IllegalArgumentException e) {
                    throw new MigrationException("unsupported encoding " + m.group(1));
                }
            }
            return StandardCharsets.UTF_8;
        }

        static List<String> moduleEntries(Element project) {
            List<String> r = new ArrayList<>();
            List<Element> holders = new ArrayList<>();
            holders.add(project);
            Element profiles = project.child("profiles");
            if (profiles != null) {
                holders.addAll(profiles.children("profile"));
            }
            for (Element h : holders) {
                for (String[] pair : new String[][] {{"modules", "module"}, {"subprojects", "subproject"}}) {
                    Element list = h.child(pair[0]);
                    if (list != null) {
                        for (Element m : list.children(pair[1])) {
                            if (!m.text().isEmpty()) {
                                r.add(m.text());
                            }
                        }
                    }
                }
            }
            return r;
        }

        /**
         * Maven 4 discovers subprojects of a pom-packaged 4.1.0 POM without modules/subprojects: every direct
         * subdirectory containing a pom.xml (S11b, DefaultModelBuilder). Needed to re-run on migrated projects.
         */
        static List<String> discoveredSubprojects(Pom pom) {
            Element root = pom.root();
            String mv = root.childText("modelVersion");
            boolean model41 = MODEL_VERSION.equals(mv) || (mv == null && NS_410.equals(root.attr("xmlns")));
            if (!model41 || !"pom".equals(root.childText("packaging"))) {
                return List.of();
            }
            try (Stream<Path> kids = Files.list(pom.dir())) {
                return kids.filter(d -> Files.isDirectory(d) && Files.isRegularFile(d.resolve("pom.xml")))
                        .map(d -> d.getFileName().toString()).sorted().toList();
            } catch (IOException e) {
                throw new MigrationException("cannot list " + pom.dir() + ": " + e.getMessage());
            }
        }

        /** The file the parent's relativePath (or the default ..) points at, or null. */
        Path parentFile(Pom pom) {
            Element parent = pom.root().child("parent");
            if (parent == null) {
                return null;
            }
            String rp = parent.childText("relativePath");
            if (rp != null && rp.isEmpty()) {
                return null;
            }
            return pomPath(pom.dir(), rp == null ? ".." : rp);
        }

        static Path pomPath(Path dir, String relative) {
            Path p;
            try {
                p = dir.resolve(relative.replace('\\', '/')).normalize();
            } catch (RuntimeException e) {
                return null;
            }
            if (Files.isDirectory(p)) {
                p = p.resolve("pom.xml");
            }
            return Files.isRegularFile(p) ? p : null;
        }

        /** Root element of a POM that is not part of the migration (outside the project); read-only. */
        Element externalRoot(Path f) {
            return externalCache.computeIfAbsent(f, k -> {
                try {
                    byte[] bytes = Files.readAllBytes(k);
                    Charset cs = detectCharset(bytes);
                    boolean bom = bytes.length >= 3 && (bytes[0] & 0xff) == 0xEF && (bytes[1] & 0xff) == 0xBB
                            && (bytes[2] & 0xff) == 0xBF;
                    String text = cs.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(bytes, bom ? 3 : 0, bytes.length - (bom ? 3 : 0))).toString();
                    return Xml.parse(text).root;
                } catch (Exception e) {
                    return null;
                }
            });
        }

        ProjectFile file(String relPath) {
            Path f = root.resolve(relPath).normalize();
            return files.computeIfAbsent(f, k -> {
                String content = null;
                if (Files.isRegularFile(k)) {
                    try {
                        content = Files.readString(k, StandardCharsets.UTF_8);
                    } catch (IOException e) {
                        throw new MigrationException("cannot read " + relPath + ": " + e.getMessage());
                    }
                }
                return new ProjectFile(k, relPath, content);
            });
        }

        /** Re-checks every modified POM before anything is written. */
        void verify() {
            for (Pom p : poms) {
                if (!p.changed()) {
                    continue;
                }
                try {
                    Xml.parse(p.text);
                } catch (XmlException e) {
                    throw new MigrationException("verification failed for " + p.rel + ": " + e.getMessage());
                }
                if (p.saxOkOriginally && !saxWellFormed(p.text)) {
                    throw new MigrationException("verification failed for " + p.rel + ": result is not well-formed XML");
                }
                if (!p.charset.newEncoder().canEncode(p.text)) {
                    throw new MigrationException("verification failed for " + p.rel + ": cannot encode as " + p.charset);
                }
            }
        }

        void writeAll() {
            for (Pom p : poms) {
                if (p.changed()) {
                    byte[] body = p.text.getBytes(p.charset);
                    byte[] out = body;
                    if (p.bom) {
                        out = new byte[body.length + 3];
                        out[0] = (byte) 0xEF;
                        out[1] = (byte) 0xBB;
                        out[2] = (byte) 0xBF;
                        System.arraycopy(body, 0, out, 3, body.length);
                    }
                    write(p.file, out);
                }
            }
            for (ProjectFile f : files.values()) {
                if (f.changed() && f.text != null) {
                    write(f.file, f.text.getBytes(StandardCharsets.UTF_8));
                }
            }
            for (ProjectFile f : files.values()) {
                if (f.changed() && f.text == null) {
                    delete(f.file);
                }
            }
        }

        private void delete(Path target) {
            Path norm = target.toAbsolutePath().normalize();
            if (!norm.startsWith(root)) {
                throw new MigrationException("refusing to delete outside the project directory: " + norm);
            }
            try {
                Files.deleteIfExists(norm);
            } catch (IOException e) {
                throw new MigrationException("cannot delete " + rel(norm) + ": " + e.getMessage());
            }
        }

        private void write(Path target, byte[] content) {
            Path norm = target.toAbsolutePath().normalize();
            if (!norm.startsWith(root)) {
                throw new MigrationException("refusing to write outside the project directory: " + norm);
            }
            try {
                Files.createDirectories(norm.getParent());
                if (!norm.getParent().toRealPath().startsWith(root)) {
                    throw new MigrationException("refusing to write through a link outside the project: " + norm);
                }
                Path tmp = norm.resolveSibling(norm.getFileName() + ".maven4-migrate.tmp");
                Files.write(tmp, content);
                try {
                    Files.move(tmp, norm, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, norm, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException e) {
                throw new MigrationException("cannot write " + rel(norm) + ": " + e.getMessage());
            }
        }

        /** User properties from .mvn/maven.config (-Dk=v) and .mvn/maven.properties. */
        Map<String, String> userProperties() {
            Map<String, String> r = new HashMap<>();
            for (String name : new String[] {".mvn/maven.properties", ".mvn/maven-user.properties"}) {
                ProjectFile props = file(name);
                if (props.text == null) {
                    continue;
                }
                for (String line : props.text.split("\\R")) {
                    String l = line.trim();
                    int eq = l.indexOf('=');
                    if (!l.isEmpty() && !l.startsWith("#") && eq > 0) {
                        r.put(l.substring(0, eq).trim(), l.substring(eq + 1).trim());
                    }
                }
            }
            ProjectFile cfg = file(".mvn/maven.config");
            if (cfg.text != null) {
                for (String line : cfg.text.split("\\R")) {
                    String l = line.trim();
                    if (l.startsWith("-D") && l.indexOf('=') > 2) {
                        r.put(l.substring(2, l.indexOf('=')), l.substring(l.indexOf('=') + 1));
                    }
                }
            }
            return r;
        }
    }

    /** Coordinates and inheritance of one POM, computed from the current text of all POMs. */
    static final class PomInfo {
        Pom pom;
        String groupId;
        String artifactId;
        String version;
        String packaging;
        PomInfo parent; // parent POM inside the project, or null
        boolean externalParent; // has <parent> that is not a project POM
        Map<String, String> props = new LinkedHashMap<>();
    }

    static final class Index {
        final Project project;
        final Map<Pom, PomInfo> infos = new IdentityHashMap<>();
        final Map<String, PomInfo> reactorByGa = new LinkedHashMap<>();
        final Map<String, String> userProps;

        Index(Project project) {
            this.project = project;
            this.userProps = project.userProperties();
            for (Pom p : project.poms) {
                info(p, new HashSet<>());
            }
            for (Pom p : project.poms) {
                PomInfo i = infos.get(p);
                if (p.inReactor && i.groupId != null && i.artifactId != null) {
                    reactorByGa.putIfAbsent(i.groupId + ":" + i.artifactId, i);
                }
            }
        }

        PomInfo get(Pom p) {
            return infos.get(p);
        }

        private PomInfo info(Pom p, Set<Pom> visiting) {
            PomInfo existing = infos.get(p);
            if (existing != null) {
                return existing;
            }
            PomInfo i = new PomInfo();
            i.pom = p;
            Element root = p.root();
            Element props = root.child("properties");
            if (props != null) {
                for (Element e : props.elements()) {
                    i.props.put(e.name, e.text());
                }
            }
            Element parentEl = root.child("parent");
            if (parentEl != null && visiting.add(p)) {
                Path pf = project.parentFile(p);
                Pom parentPom = pf == null ? null : project.pom(pf);
                String declaredA = parentEl.childText("artifactId");
                String declaredG = parentEl.childText("groupId");
                if (parentPom != null && parentPom != p) {
                    PomInfo pi = info(parentPom, visiting);
                    boolean match = (declaredA == null || declaredA.equals(pi.artifactId))
                            && (declaredG == null || declaredG.equals(pi.groupId));
                    if (match) {
                        i.parent = pi;
                    }
                }
                i.externalParent = i.parent == null;
            }
            i.artifactId = root.childText("artifactId");
            i.groupId = firstNonNull(root.childText("groupId"),
                    parentEl == null ? null : parentEl.childText("groupId"),
                    i.parent == null ? null : i.parent.groupId);
            i.version = firstNonNull(root.childText("version"),
                    parentEl == null ? null : parentEl.childText("version"),
                    i.parent == null ? null : i.parent.version);
            i.packaging = firstNonNull(root.childText("packaging"), "jar");
            infos.put(p, i);
            return i;
        }

        /** The POM (this or an ancestor inside the project) whose top-level properties define name. */
        PomInfo definingPom(Pom p, String name) {
            for (PomInfo i = get(p); i != null; i = i.parent) {
                if (i.props.containsKey(name)) {
                    return i;
                }
            }
            return null;
        }

        Element propertyElement(Pom p, String name) {
            PomInfo d = definingPom(p, name);
            if (d == null) {
                return null;
            }
            Element props = d.pom.root().child("properties");
            List<Element> els = props.children(name);
            return els.get(els.size() - 1);
        }

        String property(Pom p, String name) {
            if (userProps.containsKey(name)) {
                return userProps.get(name);
            }
            PomInfo d = definingPom(p, name);
            return d == null ? null : d.props.get(name);
        }

        static final Pattern EXPR = Pattern.compile("\\$\\{([^}]+)}");

        /** Expands ${...} using project coordinates, user properties and the property chain. */
        String resolve(Pom p, String value) {
            if (value == null) {
                return null;
            }
            PomInfo info = get(p);
            String cur = value;
            for (int round = 0; round < 10 && cur.contains("${"); round++) {
                Matcher m = EXPR.matcher(cur);
                StringBuilder sb = new StringBuilder();
                boolean changed = false;
                while (m.find()) {
                    String name = m.group(1);
                    String rep = switch (name) {
                        case "project.version", "version", "pom.version" -> info.version;
                        case "project.groupId", "groupId", "pom.groupId" -> info.groupId;
                        case "project.artifactId", "artifactId", "pom.artifactId" -> info.artifactId;
                        default -> property(p, name);
                    };
                    if (rep != null && !rep.equals(m.group(0))) {
                        changed = true;
                        m.appendReplacement(sb, Matcher.quoteReplacement(rep));
                    } else {
                        m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
                    }
                }
                m.appendTail(sb);
                cur = sb.toString();
                if (!changed) {
                    break;
                }
            }
            return cur;
        }

        /** Top-most ancestor reachable inside the project. */
        PomInfo top(Pom p) {
            PomInfo i = get(p);
            while (i.parent != null) {
                i = i.parent;
            }
            return i;
        }

        /** Whether the inheritance chain of p ends inside the project (no external parent anywhere). */
        boolean chainInside(Pom p) {
            for (PomInfo i = get(p); i != null; i = i.parent) {
                if (i.externalParent) {
                    return false;
                }
            }
            return true;
        }
    }

    @SafeVarargs
    static <T> T firstNonNull(T... values) {
        for (T v : values) {
            if (v != null) {
                return v;
            }
        }
        return null;
    }

    // =====================================================================================
    // POM navigation helpers
    // =====================================================================================

    static final String DEFAULT_PLUGIN_GROUP = "org.apache.maven.plugins";

    static String pluginKey(Element plugin) {
        String g = plugin.childText("groupId");
        return (g == null || g.isEmpty() ? DEFAULT_PLUGIN_GROUP : g) + ":" + plugin.childText("artifactId");
    }

    /** project and every profile: the "model bases" that can hold build, dependencies, properties... */
    static List<Element> bases(Element project) {
        List<Element> r = new ArrayList<>();
        r.add(project);
        Element profiles = project.child("profiles");
        if (profiles != null) {
            r.addAll(profiles.children("profile"));
        }
        return r;
    }

    static List<Element> pluginLists(Element project, boolean includeReporting) {
        List<Element> r = new ArrayList<>();
        for (Element b : bases(project)) {
            Element build = b.child("build");
            if (build != null) {
                addIfNotNull(r, build.child("plugins"));
                addIfNotNull(r, build.path("pluginManagement", "plugins"));
            }
            if (includeReporting) {
                addIfNotNull(r, b.path("reporting", "plugins"));
            }
        }
        return r;
    }

    static List<Element> plugins(Element project, boolean includeReporting) {
        List<Element> r = new ArrayList<>();
        for (Element list : pluginLists(project, includeReporting)) {
            r.addAll(list.children("plugin"));
        }
        return r;
    }

    static List<Element> dependencyLists(Element project) {
        List<Element> r = new ArrayList<>();
        for (Element b : bases(project)) {
            addIfNotNull(r, b.child("dependencies"));
            addIfNotNull(r, b.path("dependencyManagement", "dependencies"));
        }
        return r;
    }

    static void addIfNotNull(List<Element> list, Element e) {
        if (e != null) {
            list.add(e);
        }
    }

    /** All configuration elements of a plugin (plugin level and per execution). */
    static List<Element> configurations(Element plugin) {
        List<Element> r = new ArrayList<>();
        addIfNotNull(r, plugin.child("configuration"));
        Element execs = plugin.child("executions");
        if (execs != null) {
            for (Element ex : execs.children("execution")) {
                addIfNotNull(r, ex.child("configuration"));
            }
        }
        return r;
    }

    static String depKey(Element dep) {
        return dep.childText("groupId") + ":" + dep.childText("artifactId") + ":"
                + Objects.requireNonNullElse(dep.childText("type"), "jar") + ":"
                + Objects.requireNonNullElse(dep.childText("classifier"), "");
    }

    static String canonical(XmlDoc doc, Element e) {
        return doc.text.substring(e.start, e.end).replaceAll("\\s+", "");
    }

    /**
     * Removes the given elements; containers (with one of the prunable names) that would be left without any
     * element content are removed as well, together with comments they contain (those described the removed
     * elements). Only the outermost removed element of each subtree produces an edit.
     */
    static void removePruning(Editor ed, Set<Element> elements, Set<String> prunable) {
        Set<Element> removed = Collections.newSetFromMap(new IdentityHashMap<>());
        removed.addAll(elements);
        boolean grew = true;
        while (grew) {
            grew = false;
            for (Element e : new ArrayList<>(removed)) {
                Element p = e.parent;
                if (p == null || removed.contains(p) || !prunable.contains(p.name)) {
                    continue;
                }
                boolean empty = p.children.stream().allMatch(n -> (n instanceof Element k && removed.contains(k))
                        || (n instanceof Text t && t.isBlank()) || n instanceof Comment);
                if (empty) {
                    removed.add(p);
                    grew = true;
                }
            }
        }
        for (Element e : removed) {
            if (e.parent == null || !removed.contains(e.parent)) {
                ed.remove(e);
            }
        }
    }

    // =====================================================================================
    // Versions and version ranges (simplified org.apache.maven.artifact.versioning.ComparableVersion)
    // =====================================================================================

    static final class Versions {
        private static final List<String> QUALIFIERS = List.of("alpha", "beta", "milestone", "rc", "snapshot", "", "sp");

        static int compare(String a, String b) {
            List<Object> x = items(a);
            List<Object> y = items(b);
            int n = Math.max(x.size(), y.size());
            for (int i = 0; i < n; i++) {
                Object p = i < x.size() ? x.get(i) : null;
                Object q = i < y.size() ? y.get(i) : null;
                int c = compareItem(p, q);
                if (c != 0) {
                    return c;
                }
            }
            return 0;
        }

        private static int compareItem(Object p, Object q) {
            if (p == null && q == null) {
                return 0;
            }
            if (p == null) {
                return -compareItem(q, null);
            }
            if (q == null) {
                if (p instanceof Long l) {
                    return l == 0 ? 0 : 1;
                }
                return compareQualifier((String) p, "");
            }
            if (p instanceof Long l1 && q instanceof Long l2) {
                return Long.compare(l1, l2);
            }
            if (p instanceof Long) {
                return 1;
            }
            if (q instanceof Long) {
                return -1;
            }
            return compareQualifier((String) p, (String) q);
        }

        private static int compareQualifier(String a, String b) {
            int ia = QUALIFIERS.indexOf(a);
            int ib = QUALIFIERS.indexOf(b);
            if (ia >= 0 && ib >= 0) {
                return Integer.compare(ia, ib);
            }
            if (ia >= 0) {
                return -1;
            }
            if (ib >= 0) {
                return 1;
            }
            return a.compareTo(b);
        }

        static List<Object> items(String v) {
            List<Object> r = new ArrayList<>();
            String s = v.trim().toLowerCase(Locale.ROOT);
            StringBuilder cur = new StringBuilder();
            Boolean digit = null;
            for (int i = 0; i <= s.length(); i++) {
                char c = i < s.length() ? s.charAt(i) : '.';
                boolean sep = c == '.' || c == '-' || c == '_';
                boolean isDigit = Character.isDigit(c);
                if (sep || (digit != null && cur.length() > 0 && isDigit != digit)) {
                    if (cur.length() > 0) {
                        r.add(item(cur.toString()));
                        cur.setLength(0);
                    }
                    digit = null;
                    if (sep) {
                        continue;
                    }
                }
                cur.append(c);
                digit = isDigit;
            }
            while (!r.isEmpty() && (Objects.equals(r.get(r.size() - 1), 0L) || "".equals(r.get(r.size() - 1)))) {
                r.remove(r.size() - 1);
            }
            return r;
        }

        private static Object item(String t) {
            if (Character.isDigit(t.charAt(0))) {
                try {
                    return Long.parseLong(t);
                } catch (NumberFormatException e) {
                    return Long.MAX_VALUE;
                }
            }
            return switch (t) {
                case "a" -> "alpha";
                case "b" -> "beta";
                case "m" -> "milestone";
                case "cr" -> "rc";
                case "ga", "final", "release" -> "";
                default -> t;
            };
        }

        static String max(String a, String b) {
            return compare(a, b) >= 0 ? a : b;
        }
    }

    /** A Maven/enforcer version range set such as "[3.6.3,4)" or "[1.8,9),[11,)" or a plain minimum "3.6.3". */
    static final class Range {
        record Part(boolean lowerInclusive, String lower, String upper, boolean upperInclusive, int start, int end) {}

        final String spec;
        final List<Part> parts = new ArrayList<>();
        final boolean plainMinimum;

        private Range(String spec, boolean plain) {
            this.spec = spec;
            this.plainMinimum = plain;
        }

        static Range parse(String spec) {
            String s = spec.trim();
            if (s.isEmpty() || s.contains("${")) {
                return null;
            }
            if (s.charAt(0) != '[' && s.charAt(0) != '(') {
                return s.matches("[0-9A-Za-z._-]+") ? new Range(s, true) : null;
            }
            Range r = new Range(s, false);
            int i = 0;
            while (i < s.length()) {
                char open = s.charAt(i);
                if (open != '[' && open != '(') {
                    return null;
                }
                int close = i + 1;
                while (close < s.length() && s.charAt(close) != ']' && s.charAt(close) != ')') {
                    close++;
                }
                if (close >= s.length()) {
                    return null;
                }
                String inner = s.substring(i + 1, close);
                int comma = inner.indexOf(',');
                String lower;
                String upper;
                if (comma < 0) {
                    lower = inner.trim();
                    upper = inner.trim();
                } else {
                    lower = inner.substring(0, comma).trim();
                    upper = inner.substring(comma + 1).trim();
                }
                r.parts.add(new Part(open == '[', lower, upper, s.charAt(close) == ']', i, close + 1));
                i = close + 1;
                while (i < s.length() && (s.charAt(i) == ',' || Character.isWhitespace(s.charAt(i)))) {
                    i++;
                }
            }
            return r.parts.isEmpty() ? null : r;
        }

        boolean contains(String v) {
            if (plainMinimum) {
                return Versions.compare(v, spec) >= 0;
            }
            for (Part p : parts) {
                boolean lowerOk = p.lower.isEmpty()
                        || (p.lowerInclusive ? Versions.compare(v, p.lower) >= 0 : Versions.compare(v, p.lower) > 0);
                boolean upperOk = p.upper.isEmpty()
                        || (p.upperInclusive ? Versions.compare(v, p.upper) <= 0 : Versions.compare(v, p.upper) < 0);
                if (lowerOk && upperOk) {
                    return true;
                }
            }
            return false;
        }

        /** Replaces the upper bound of the last part (highest range) with newUpper; "" means unbounded. */
        String withLastUpper(String newUpper, boolean inclusive) {
            Part last = parts.get(parts.size() - 1);
            String rebuilt = (last.lowerInclusive ? "[" : "(") + last.lower + "," + newUpper
                    + (inclusive && !newUpper.isEmpty() ? "]" : ")");
            return spec.substring(0, last.start) + rebuilt + spec.substring(last.end);
        }
    }

    // =====================================================================================
    // Rules
    // =====================================================================================

    static final class Ctx {
        final Project project;
        final Report report;
        final Options opts;
        boolean consumerFlatten;
        String consumerFlattenMode;

        Ctx(Project project, Report report, Options opts) {
            this.project = project;
            this.report = report;
            this.opts = opts;
        }

        Index index() {
            return new Index(project);
        }
    }

    record RuleInfo(String id, boolean optional, String description, String rationale, String source,
            java.util.function.Consumer<Ctx> action) {}

    static final List<RuleInfo> RULES = List.of(
            new RuleInfo("duplicate-elements", false,
                    "Remove duplicate single-valued POM elements (last one wins)",
                    "Maven 4's stricter POM reader rejects duplicate elements that Maven 3 accepted with last-wins semantics",
                    "S11a (DuplicateElementStrategy, apache/maven#12530)", migrate_v1::ruleDuplicateElements),
            new RuleInfo("duplicate-declarations", false,
                    "Remove duplicate dependency, plugin and execution declarations",
                    "Duplicate dependencies/plugins/executions are validation errors in Maven 4 (warnings in Maven 3)",
                    "S5, S11c (DefaultModelValidator), S11a (DeduplicateDependenciesStrategy)",
                    migrate_v1::ruleDuplicateDeclarations),
            new RuleInfo("combine-attributes", false,
                    "Remove invalid combine.children / combine.self attribute values",
                    "Maven 4 only accepts combine.children=append|merge and combine.self=override|merge|remove; Maven 3 ignored other values",
                    "S11a (CompatibilityFixStrategy)", migrate_v1::ruleCombineAttributes),
            new RuleInfo("model-version", false,
                    "Upgrade modelVersion, namespace and schemaLocation to POM model 4.1.0",
                    "Model 4.1.0 is required for every Maven 4 feature used below (subprojects, inference, bom, root)",
                    "S4, S5, S6, S11a (ModelUpgradeStrategy)", migrate_v1::ruleModelVersion),
            new RuleInfo("deprecated-elements", false,
                    "Remove model elements that are ignored or deprecated in Maven 4",
                    "<reports> and plugin-level <goals> are ignored since Maven 3 and not part of model 4.1.0; notifier <address> is deprecated",
                    "S11h (maven.mdo)", migrate_v1::ruleDeprecatedElements),
            new RuleInfo("legacy-expressions", false,
                    "Replace removed or deprecated expressions (${pom.*}, ${version}, ${basedir}, ...)",
                    "Maven 4 no longer resolves ${pom.*} in project builds; un-prefixed and directory workaround properties are deprecated",
                    "S4, S5, S11g (DefaultModelInterpolator), S11m (MavenSession)", migrate_v1::ruleLegacyExpressions),
            new RuleInfo("phase-aliases", false,
                    "Replace deprecated pre-*/post-* phases with before:/after: phases",
                    "pre-/post- phases are deprecated aliases in Maven 4 and will be removed",
                    "S4, S5, S11f (DefaultLifecycleRegistry), S11a (ModelUpgradeStrategy)", migrate_v1::rulePhaseAliases),
            new RuleInfo("parent-relative-path", false,
                    "Fix parent relativePath values that point at a missing or different POM",
                    "An explicit relativePath that does not resolve to the declared parent is a fatal error in Maven 4",
                    "S11b (DefaultModelBuilder#mismatchRelativePathAndGA), S11a (CompatibilityFixStrategy)",
                    migrate_v1::ruleParentRelativePath),
            new RuleInfo("subprojects", true,
                    "Convert <modules> to <subprojects>",
                    "<modules> is deprecated in model 4.1.0 in favour of <subprojects>",
                    "S4, S5, S11c, S11a (ModelUpgradeStrategy)", migrate_v1::ruleSubprojects),
            new RuleInfo("subproject-discovery", true,
                    "Remove <subprojects> lists that Maven 4 discovers automatically",
                    "Maven 4 discovers subprojects (direct subdirectories with a pom.xml) of a pom-packaged 4.1.0 project",
                    "S4, S11b (DefaultModelBuilder subprojects discovery)", migrate_v1::ruleSubprojectDiscovery),
            new RuleInfo("inherited-coordinates", true,
                    "Remove project groupId/version that equal the parent's",
                    "They are inherited from the parent anyway",
                    "S6, S11a (InferenceStrategy)", migrate_v1::ruleInheritedCoordinates),
            new RuleInfo("parent-inference", true,
                    "Reduce <parent> of in-project parents to <parent/> or a relativePath",
                    "Model 4.1.0 infers parent groupId, artifactId and version from relativePath; 4.1.0 warns when relativePath and coordinates are both given",
                    "S4, S5, S11b (DefaultModelBuilder parent inference), S11c", migrate_v1::ruleParentInference),
            new RuleInfo("dependency-inference", true,
                    "Remove versions of dependencies on reactor subprojects",
                    "Maven 4 infers the version of a dependency on a reactor project",
                    "S4, S5, S11b (DefaultModelBuilder#inferDependencyVersion)", migrate_v1::ruleDependencyInference),
            new RuleInfo("java-release", true,
                    "Raise the Java level to --java-version and use maven.compiler.release",
                    "Requested target Java version; --release replaces -source/-target since JDK 9",
                    "task decision (--java-version), S4 (Java 17 to run Maven)", migrate_v1::ruleJavaRelease),
            new RuleInfo("plugin-upgrades", false,
                    "Upgrade plugins to Maven 4 compatible versions (and Maven 4 defaults)",
                    "Older plugin versions fail under Maven 4; Maven 4 binds newer default versions of lifecycle plugins",
                    "S11a (PluginUpgradeStrategy), S11e (maven-core lifecycle.* versions)", migrate_v1::rulePluginUpgrades),
            new RuleInfo("lock-plugin-versions", true,
                    "Lock Maven 4's default plugin versions in pluginManagement",
                    "Maven 4 warns 'Version not locked for default bindings plugins'; locking the versions Maven 4"
                            + " would use anyway removes the warning without changing the build",
                    "S4 (always specify plugin versions), S11e, S11r (BuilderCommon, lifecycle providers)",
                    migrate_v1::ruleLockPluginVersions),
            new RuleInfo("automatic-module-name", false,
                    "Fix Automatic-Module-Name manifest entries that contain dashes",
                    "Upgraded archivers reject invalid Java module names",
                    "S11a (ModuleNameFixStrategy, apache/maven#12984)", migrate_v1::ruleAutomaticModuleName),
            new RuleInfo("antrun-nashorn", false,
                    "Add standalone Nashorn to maven-antrun-plugin running JavaScript",
                    "Maven 4 runs on JDK 17+, which has no built-in JavaScript engine",
                    "S11a (NashornCompatibilityStrategy, apache/maven#12988)", migrate_v1::ruleAntrunNashorn),
            new RuleInfo("enforcer-ranges", false,
                    "Widen requireMavenVersion/requireJavaVersion ranges that exclude the targets",
                    "An enforcer range with an upper bound below Maven 4 (or the target Java) fails every build",
                    "S5, S11a (EnforcerVersionRangeStrategy), S11g (DefaultModelInterpolator)",
                    migrate_v1::ruleEnforcerRanges),
            new RuleInfo("maven-properties-file", false,
                    "Rename the deprecated .mvn/maven.properties to .mvn/maven-user.properties",
                    "Maven 4 warns that .mvn/maven.properties is deprecated and will no longer be read in Maven 4.1.0",
                    "S11t (BaseParser), S11l, S12", migrate_v1::ruleMavenPropertiesFile),
            new RuleInfo("flatten-plugin", true,
                    "Remove flatten-maven-plugin setups that Maven 4 makes unnecessary",
                    "Maven 4 resolves CI-friendly versions itself and generates a flattened consumer POM",
                    "S4, S5 (CI-friendly without flatten plugin), S11i (DefaultConsumerPomBuilder)", migrate_v1::ruleFlattenPlugin),
            new RuleInfo("encoding-properties", true,
                    "Remove project.build.sourceEncoding / project.reporting.outputEncoding = UTF-8",
                    "The model 4.1.0 super POM sets both to UTF-8",
                    "S11d (pom-4.1.0.xml super POM)", migrate_v1::ruleEncodingProperties),
            new RuleInfo("bom-packaging", true,
                    "Use packaging 'bom' for POMs that only manage dependencies",
                    "Model 4.1.0 bom packaging separates BOMs from parents; Maven generates a 4.0.0 consumer POM",
                    "S4, S5, S11i, S11p", migrate_v1::ruleBomPackaging),
            new RuleInfo("repository-https", false,
                    "Switch well-known repository URLs to HTTPS",
                    "HTTP repositories are blocked since Maven 3.8.1",
                    "S11a (RepositoryHttpsUpgradeStrategy)", migrate_v1::ruleRepositoryHttps),
            new RuleInfo("root-marker", false,
                    "Mark the root project with root=\"true\" when there is no .mvn directory",
                    "Maven 4 warns when it cannot find the root directory; root=\"true\" needs model 4.1.0",
                    "S4, S5", migrate_v1::ruleRootMarker),
            new RuleInfo("maven-config", false,
                    "Remove or rename .mvn/maven.config options that Maven 4 rejects or deprecates",
                    "Maven 4 fails on unknown options in maven.config (one argument per line)",
                    "S11k (CommonsCliOptions, MavenParser), S12 (experiments)", migrate_v1::ruleMavenConfig),
            new RuleInfo("maven-wrapper", false,
                    "Point the Maven Wrapper at the target Maven 4 distribution",
                    "The wrapper decides which Maven version builds the project",
                    "S5, S8, S12", migrate_v1::ruleMavenWrapper),
            new RuleInfo("nohttp-allowlist", true,
                    "Allow the POM 4.1.0 namespace in nohttp checkstyle configurations",
                    "nohttp's built-in allowlist only knows http://maven.apache.org/POM/4.0.0; the build fails otherwise",
                    "S21", migrate_v1::ruleNoHttpAllowlist),
            new RuleInfo("check-extensions", true,
                    "Report core and build extensions",
                    "Extensions hook deep into Maven; the release notes ask to verify their Maven 4 support",
                    "S3", migrate_v1::checkExtensions),
            new RuleInfo("check-encrypted-passwords", true,
                    "Report Maven 3 encrypted passwords in settings files of the project",
                    "Maven 4 has a new password encryption (mvnenc, settings-security4.xml)",
                    "S7", migrate_v1::checkEncryptedPasswords),
            new RuleInfo("check-reactor-bom-import", true,
                    "Report BOM imports from the same reactor",
                    "Maven 4.0 warns about importing a BOM of the same reactor; later versions will fail",
                    "S4", migrate_v1::checkReactorBomImports),
            new RuleInfo("check-jdk-profiles", true,
                    "Report profiles whose JDK activation can never match on Java 17+",
                    "Maven 4 runs on Java 17+, so profiles for older JDKs are dead",
                    "S4, S11n", migrate_v1::checkJdkProfiles),
            new RuleInfo("check-legacy-layout", true,
                    "Report repositories with the Maven 1 'legacy' layout",
                    "The legacy layout is not supported (since Maven 3)",
                    "S11h", migrate_v1::checkLegacyLayouts),
            new RuleInfo("check-filtered-resources", true,
                    "Report non-UTF-8 files in filtered resource directories",
                    "Model 4.1.0 defaults project.build.sourceEncoding to UTF-8; filtering non-UTF-8 files fails",
                    "S11d, S11a (ResourceFilteringStrategy)", migrate_v1::checkFilteredResources),
            new RuleInfo("check-unresolved-parent", true,
                    "Report <parent> elements without coordinates that do not resolve to a project POM",
                    "Maven can only infer the parent from a POM at relativePath",
                    "S11b", migrate_v1::checkUnresolvedParent));

    // ---------------------------------------------------------------- duplicate-elements

    static final Set<String> LIST_CONTAINERS = Set.of("dependencies", "plugins", "executions", "goals", "modules",
            "subprojects", "profiles", "repositories", "pluginRepositories", "licenses", "developers", "contributors",
            "mailingLists", "exclusions", "resources", "testResources", "includes", "excludes", "filters", "extensions",
            "roles", "otherArchives", "notifiers", "reportSets", "reports", "sources");

    static void ruleDuplicateElements(Ctx c) {
        for (Pom pom : c.project.poms) {
            Editor ed = new Editor(pom.doc);
            dedupe(ed, pom.root(), c, pom);
            pom.update(ed.apply(), "duplicate-elements");
        }
    }

    static void dedupe(Editor ed, Element el, Ctx c, Pom pom) {
        if (el.name.equals("configuration")) {
            return;
        }
        Set<Element> removed = new HashSet<>();
        if (!LIST_CONTAINERS.contains(el.name)) {
            Map<String, List<Element>> byName = new LinkedHashMap<>();
            for (Element k : el.elements()) {
                byName.computeIfAbsent(k.name, x -> new ArrayList<>()).add(k);
            }
            for (List<Element> group : byName.values()) {
                for (int i = 0; i < group.size() - 1; i++) {
                    Element dup = group.get(i);
                    ed.remove(dup);
                    removed.add(dup);
                    c.report.change(pom.rel, "duplicate-elements", "removed duplicate <" + dup.name + "> in "
                            + el.pathString() + " (kept the last occurrence)");
                }
            }
        }
        for (Element k : el.elements()) {
            if (!removed.contains(k)) {
                dedupe(ed, k, c, pom);
            }
        }
    }

    // ---------------------------------------------------------------- duplicate-declarations

    static void ruleDuplicateDeclarations(Ctx c) {
        for (Pom pom : c.project.poms) {
            Editor ed = new Editor(pom.doc);
            for (Element list : dependencyLists(pom.root())) {
                Map<String, List<Element>> groups = new LinkedHashMap<>();
                for (Element d : list.children("dependency")) {
                    if (d.childText("artifactId") != null) {
                        groups.computeIfAbsent(depKey(d), k -> new ArrayList<>()).add(d);
                    }
                }
                for (Map.Entry<String, List<Element>> g : groups.entrySet()) {
                    List<Element> ds = g.getValue();
                    Element kept = ds.get(ds.size() - 1);
                    for (int i = 0; i < ds.size() - 1; i++) {
                        Element dup = ds.get(i);
                        ed.remove(dup);
                        String ga = dup.childText("groupId") + ":" + dup.childText("artifactId");
                        if (canonical(pom.doc, dup).equals(canonical(pom.doc, kept))) {
                            c.report.change(pom.rel, "duplicate-declarations", "removed duplicate dependency " + ga
                                    + " in " + list.pathString() + " (identical declaration)");
                        } else {
                            c.report.change(pom.rel, "duplicate-declarations", "removed duplicate dependency " + ga
                                    + " in " + list.pathString() + " (kept the last declaration)");
                            c.report.warn(pom.rel, "duplicate-declarations", "dependency " + ga + " was declared twice with"
                                    + " different content in " + list.pathString()
                                    + "; the last declaration was kept - verify version and scope");
                        }
                    }
                }
            }
            for (Element list : pluginLists(pom.root(), true)) {
                Map<String, List<Element>> groups = new LinkedHashMap<>();
                for (Element p : list.children("plugin")) {
                    groups.computeIfAbsent(pluginKey(p), k -> new ArrayList<>()).add(p);
                }
                Set<Element> removedPlugins = new HashSet<>();
                for (Map.Entry<String, List<Element>> g : groups.entrySet()) {
                    List<Element> ps = g.getValue();
                    Element kept = ps.get(ps.size() - 1);
                    for (int i = 0; i < ps.size() - 1; i++) {
                        Element dup = ps.get(i);
                        if (canonical(pom.doc, dup).equals(canonical(pom.doc, kept))) {
                            ed.remove(dup);
                            removedPlugins.add(dup);
                            c.report.change(pom.rel, "duplicate-declarations", "removed duplicate plugin " + g.getKey()
                                    + " in " + list.pathString() + " (identical declaration)");
                        } else {
                            c.report.warn(pom.rel, "duplicate-declarations", "plugin " + g.getKey()
                                    + " is declared more than once with different content in " + list.pathString()
                                    + "; Maven 4 rejects this - merge the declarations manually");
                        }
                    }
                }
                for (Element p : list.children("plugin")) {
                    if (removedPlugins.contains(p)) {
                        continue;
                    }
                    Element execs = p.child("executions");
                    if (execs == null) {
                        continue;
                    }
                    Map<String, List<Element>> byId = new LinkedHashMap<>();
                    for (Element ex : execs.children("execution")) {
                        byId.computeIfAbsent(Objects.requireNonNullElse(ex.childText("id"), "default"),
                                k -> new ArrayList<>()).add(ex);
                    }
                    for (Map.Entry<String, List<Element>> g : byId.entrySet()) {
                        List<Element> xs = g.getValue();
                        Element kept = xs.get(xs.size() - 1);
                        for (int i = 0; i < xs.size() - 1; i++) {
                            Element dup = xs.get(i);
                            if (canonical(pom.doc, dup).equals(canonical(pom.doc, kept))) {
                                ed.remove(dup);
                                c.report.change(pom.rel, "duplicate-declarations", "removed duplicate execution '"
                                        + g.getKey() + "' of plugin " + pluginKey(p) + " (identical declaration)");
                            } else {
                                c.report.warn(pom.rel, "duplicate-declarations", "plugin " + pluginKey(p)
                                        + " has several executions with id '" + g.getKey()
                                        + "'; Maven 4 rejects this - give them distinct ids or merge them");
                            }
                        }
                    }
                }
            }
            pom.update(ed.apply(), "duplicate-declarations");
        }
    }

    // ---------------------------------------------------------------- combine-attributes

    static void ruleCombineAttributes(Ctx c) {
        for (Pom pom : c.project.poms) {
            Editor ed = new Editor(pom.doc);
            pom.root().walk(el -> {
                String ch = el.attr("combine.children");
                if (ch != null && !ch.equals("append") && !ch.equals("merge")) {
                    ed.removeAttr(el, "combine.children");
                    c.report.change(pom.rel, "combine-attributes", "removed invalid combine.children=\"" + ch
                            + "\" from " + el.pathString() + " (only append|merge are valid)");
                }
                String self = el.attr("combine.self");
                if (self != null && !self.equals("override") && !self.equals("merge") && !self.equals("remove")) {
                    ed.removeAttr(el, "combine.self");
                    c.report.change(pom.rel, "combine-attributes", "removed invalid combine.self=\"" + self
                            + "\" from " + el.pathString() + " (only override|merge|remove are valid)");
                }
            });
            pom.update(ed.apply(), "combine-attributes");
        }
    }

    // ---------------------------------------------------------------- model-version

    static void ruleModelVersion(Ctx c) {
        for (Pom pom : c.project.poms) {
            Element root = pom.root();
            Editor ed = new Editor(pom.doc);
            Element mv = root.child("modelVersion");
            if (mv == null) {
                List<Element> kids = root.elements();
                if (kids.isEmpty()) {
                    ed.append(root, "<modelVersion>" + MODEL_VERSION + "</modelVersion>");
                } else {
                    ed.insertBefore(kids.get(0), "<modelVersion>" + MODEL_VERSION + "</modelVersion>");
                }
                c.report.change(pom.rel, "model-version", "added <modelVersion>" + MODEL_VERSION + "</modelVersion>");
            } else if (!mv.text().equals(MODEL_VERSION)) {
                if (!mv.text().equals("4.0.0")) {
                    c.report.warn(pom.rel, "model-version", "unexpected modelVersion '" + mv.text() + "'; left unchanged");
                    continue;
                }
                ed.setTrimmedText(mv, MODEL_VERSION);
                c.report.change(pom.rel, "model-version", "modelVersion " + mv.text() + " -> " + MODEL_VERSION);
            }
            String ns = root.attr("xmlns");
            if (ns != null && !ns.equals(NS_410)) {
                ed.setAttr(root, "xmlns", NS_410);
                c.report.change(pom.rel, "model-version", "namespace " + ns + " -> " + NS_410);
            }
            Attr loc = root.attrNode("xsi:schemaLocation");
            if (loc != null) {
                String raw = pom.text.substring(loc.valueStart, loc.valueEnd);
                String neu = raw.replace("http://maven.apache.org/POM/4.0.0", NS_410)
                        .replaceAll("https?://maven\\.apache\\.org/(?:xsd/maven-4\\.0\\.0|maven-v4_0_0)\\.xsd",
                                "https://maven.apache.org/xsd/maven-4.1.0.xsd");
                if (!neu.equals(raw)) {
                    ed.replace(loc.valueStart, loc.valueEnd, neu);
                    c.report.change(pom.rel, "model-version", "xsi:schemaLocation -> " + XSD_410);
                }
            }
            pom.update(ed.apply(), "model-version");
        }
    }

    // ---------------------------------------------------------------- deprecated-elements

    static void ruleDeprecatedElements(Ctx c) {
        for (Pom pom : c.project.poms) {
            Editor ed = new Editor(pom.doc);
            for (Element base : bases(pom.root())) {
                Element reports = base.child("reports");
                if (reports != null) {
                    ed.remove(reports);
                    c.report.change(pom.rel, "deprecated-elements", "removed " + reports.pathString()
                            + " (ignored by Maven; use <reporting> instead)");
                }
            }
            for (Element plugin : plugins(pom.root(), false)) {
                Element goals = plugin.child("goals");
                if (goals != null) {
                    ed.remove(goals);
                    c.report.change(pom.rel, "deprecated-elements", "removed plugin-level <goals> of " + pluginKey(plugin)
                            + " (unused by Maven; use <executions>)");
                }
            }
            Element notifiers = pom.root().path("ciManagement", "notifiers");
            if (notifiers != null) {
                for (Element n : notifiers.children("notifier")) {
                    Element address = n.child("address");
                    if (address == null) {
                        continue;
                    }
                    Element conf = n.child("configuration");
                    String value = address.text();
                    if (conf == null) {
                        ed.replaceElement(address, ed.render("<configuration>\n\t<address>" + Xml.escape(value)
                                + "</address>\n</configuration>", "").replace(ed.nl, ed.nl + ed.indentOf(address)));
                    } else {
                        ed.remove(address);
                        if (conf.child("address") == null) {
                            ed.append(conf, "<address>" + Xml.escape(value) + "</address>");
                        }
                    }
                    c.report.change(pom.rel, "deprecated-elements",
                            "moved deprecated notifier <address> into <configuration>");
                }
            }
            pom.update(ed.apply(), "deprecated-elements");
        }
    }

    // ---------------------------------------------------------------- legacy-expressions

    static final Pattern POM_PREFIX = Pattern.compile("\\$\\{pom\\.([^}]+)}");
    static final Map<String, String> EXPRESSION_REPLACEMENTS = createExpressionReplacements();

    static Map<String, String> createExpressionReplacements() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("${version}", "${project.version}");
        m.put("${groupId}", "${project.groupId}");
        m.put("${artifactId}", "${project.artifactId}");
        m.put("${basedir}", "${project.basedir}");
        m.put("${session.executionRootDirectory}", "${session.topDirectory}");
        m.put("${executionRootDirectory}", "${session.topDirectory}");
        m.put("${maven.multiModuleProjectDirectory}", "${project.rootDirectory}");
        m.put("${multiModuleProjectDirectory}", "${project.rootDirectory}");
        return m;
    }

    static void ruleLegacyExpressions(Ctx c) {
        Set<String> defined = new HashSet<>();
        for (Pom pom : c.project.poms) {
            for (Element base : bases(pom.root())) {
                Element props = base.child("properties");
                if (props != null) {
                    props.elements().forEach(e -> defined.add(e.name));
                }
            }
        }
        for (Pom pom : c.project.poms) {
            Editor ed = new Editor(pom.doc);
            List<Text> texts = new ArrayList<>();
            collectTexts(pom.root(), texts);
            for (Text t : texts) {
                Set<String> applied = new LinkedHashSet<>();
                String updated = modernizeExpressions(t.raw, defined, applied);
                if (!updated.equals(t.raw)) {
                    ed.replace(t.start, t.end, t.cdata ? "<![CDATA[" + updated + "]]>" : updated);
                    c.report.change(pom.rel, "legacy-expressions", "replaced " + String.join(", ", applied) + " in "
                            + t.parent.pathString());
                }
            }
            pom.root().walk(el -> {
                for (Attr a : el.attrs) {
                    String raw = pom.text.substring(a.valueStart, a.valueEnd);
                    Set<String> applied = new LinkedHashSet<>();
                    String updated = raw.contains("${") ? modernizeExpressions(raw, defined, applied) : raw;
                    if (!updated.equals(raw)) {
                        ed.replace(a.valueStart, a.valueEnd, updated);
                        c.report.change(pom.rel, "legacy-expressions", "replaced " + String.join(", ", applied)
                                + " in attribute " + a.name + " of " + el.pathString());
                    }
                }
            });
            pom.update(ed.apply(), "legacy-expressions");
        }
    }

    /** Rewrites deprecated expressions in raw XML text; records "old -> new" pairs in applied. */
    static String modernizeExpressions(String raw, Set<String> defined, Set<String> applied) {
        Matcher m = POM_PREFIX.matcher(raw);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            if (defined.contains("pom." + m.group(1))) {
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
            } else {
                String rep = "${project." + m.group(1) + "}";
                applied.add(m.group(0) + " -> " + rep);
                m.appendReplacement(sb, Matcher.quoteReplacement(rep));
            }
        }
        m.appendTail(sb);
        String updated = sb.toString();
        for (Map.Entry<String, String> r : EXPRESSION_REPLACEMENTS.entrySet()) {
            String name = r.getKey().substring(2, r.getKey().length() - 1);
            if (updated.contains(r.getKey()) && !defined.contains(name)) {
                updated = updated.replace(r.getKey(), r.getValue());
                applied.add(r.getKey() + " -> " + r.getValue());
            }
        }
        return updated;
    }

    static void collectTexts(Element el, List<Text> out) {
        for (Node n : el.children) {
            if (n instanceof Text t && t.raw.contains("${")) {
                out.add(t);
            } else if (n instanceof Element e) {
                collectTexts(e, out);
            }
        }
    }

    // ---------------------------------------------------------------- phase-aliases

    static final Map<String, String> PHASES = Map.of(
            "pre-clean", "before:clean",
            "post-clean", "after:clean",
            "pre-integration-test", "before:integration-test",
            "post-integration-test", "after:integration-test",
            "pre-site", "before:site",
            "post-site", "after:site");

    static void rulePhaseAliases(Ctx c) {
        for (Pom pom : c.project.poms) {
            Editor ed = new Editor(pom.doc);
            for (Element plugin : plugins(pom.root(), false)) {
                Element execs = plugin.child("executions");
                if (execs == null) {
                    continue;
                }
                for (Element ex : execs.children("execution")) {
                    Element phase = ex.child("phase");
                    if (phase == null || !PHASES.containsKey(phase.text())) {
                        continue;
                    }
                    String old = phase.text();
                    String neu = PHASES.get(old);
                    ed.setTrimmedText(phase, neu);
                    String id = Objects.requireNonNullElse(ex.childText("id"), "default");
                    c.report.change(pom.rel, "phase-aliases", "phase " + old + " -> " + neu + " (execution '" + id
                            + "' of " + pluginKey(plugin) + ")");
                    if (old.startsWith("post-")) {
                        String main = old.substring(5);
                        c.report.info(pom.rel, "phase-aliases", "execution '" + id + "' of " + pluginKey(plugin)
                                + " now runs whenever the '" + main + "' phase runs (after: phases always run with"
                                + " their phase in Maven 4; post-" + main + " did not)");
                    }
                }
            }
            pom.update(ed.apply(), "phase-aliases");
        }
    }

    // ---------------------------------------------------------------- parent-relative-path

    record Ga(String groupId, String artifactId) {}

    /** groupId:artifactId of a POM file (project POM via the index, other files read-only). */
    static Ga gaOf(Ctx c, Index idx, Path file) {
        Pom p = c.project.pom(file);
        if (p != null) {
            PomInfo i = idx.get(p);
            return new Ga(i.groupId, i.artifactId);
        }
        Element root = c.project.externalRoot(file);
        if (root == null) {
            return null;
        }
        String g = root.childText("groupId");
        if (g == null && root.child("parent") != null) {
            g = root.child("parent").childText("groupId");
        }
        return new Ga(g, root.childText("artifactId"));
    }

    static boolean isDefaultRelativePath(String rp) {
        String n = rp.trim().replace('\\', '/');
        while (n.endsWith("/")) {
            n = n.substring(0, n.length() - 1);
        }
        return n.equals("..") || n.equals("../pom.xml");
    }

    static void ruleParentRelativePath(Ctx c) {
        Index idx = c.index();
        for (Pom pom : c.project.poms) {
            Element parent = pom.root().child("parent");
            if (parent == null) {
                continue;
            }
            Element rpEl = parent.child("relativePath");
            String rp = rpEl == null ? null : rpEl.text();
            if (rp != null && rp.isEmpty()) {
                continue;
            }
            String g = parent.childText("groupId");
            String a = parent.childText("artifactId");
            Path candidate = Project.pomPath(pom.dir(), rp == null ? ".." : rp);
            Ga cand = candidate == null ? null : gaOf(c, idx, candidate);
            boolean matches = cand != null && (a == null || a.equals(cand.artifactId))
                    && (g == null || g.equals(cand.groupId));
            if (matches || (rp == null && candidate == null)) {
                continue;
            }
            if (a == null) {
                c.report.warn(pom.rel, "parent-relative-path", "the parent declares no artifactId and relativePath '"
                        + (rp == null ? ".." : rp) + "' does not resolve to a POM; fix the <parent> manually");
                continue;
            }
            String parentVersion = parent.childText("version");
            PomInfo inProject = null;
            for (Pom other : c.project.poms) {
                PomInfo oi = idx.get(other);
                if (other != pom && a.equals(oi.artifactId) && (g == null || g.equals(oi.groupId))
                        && (parentVersion == null || parentVersion.equals(oi.version))) {
                    inProject = oi;
                    break;
                }
            }
            Editor ed = new Editor(pom.doc);
            String what = candidate == null ? "points at no POM" : "points at " + (cand == null ? "an unreadable POM"
                    : cand.groupId + ":" + cand.artifactId);
            if (inProject != null) {
                String newRp = pom.dir().relativize(inProject.pom.file).toString().replace('\\', '/');
                if (isDefaultRelativePath(newRp) && rpEl == null) {
                    c.report.warn(pom.rel, "parent-relative-path", "the <parent> coordinates " + g + ":" + a
                            + " do not match ../pom.xml (" + (cand == null ? "?" : cand.groupId + ":" + cand.artifactId)
                            + "); fix the <parent> manually");
                    continue;
                }
                if (isDefaultRelativePath(newRp)) {
                    ed.remove(rpEl);
                    c.report.change(pom.rel, "parent-relative-path", "removed <relativePath>" + rp
                            + "</relativePath> (it " + what + "; the parent is ../pom.xml)");
                } else if (rpEl == null) {
                    ed.append(parent, "<relativePath>" + newRp + "</relativePath>");
                    c.report.change(pom.rel, "parent-relative-path", "added <relativePath>" + newRp
                            + "</relativePath> (../pom.xml is not the parent " + g + ":" + a + ")");
                } else {
                    ed.setTrimmedText(rpEl, newRp);
                    c.report.change(pom.rel, "parent-relative-path", "relativePath " + rp + " -> " + newRp
                            + " (it " + what + " instead of the parent " + g + ":" + a + ")");
                }
            } else if (rpEl == null) {
                ed.append(parent, "<relativePath/>");
                c.report.change(pom.rel, "parent-relative-path", "added <relativePath/> (../pom.xml is "
                        + (cand == null ? "not a readable POM" : cand.groupId + ":" + cand.artifactId)
                        + ", not the parent " + g + ":" + a + ", which is resolved from the repository)");
            } else {
                ed.replaceElement(rpEl, "<relativePath/>");
                c.report.change(pom.rel, "parent-relative-path", "relativePath " + rp + " -> <relativePath/> (it "
                        + what + "; the parent " + g + ":" + a + " is not part of this project)");
            }
            pom.update(ed.apply(), "parent-relative-path");
        }
    }

    // ---------------------------------------------------------------- subprojects

    static void ruleSubprojects(Ctx c) {
        for (Pom pom : c.project.poms) {
            Editor ed = new Editor(pom.doc);
            for (Element base : bases(pom.root())) {
                Element modules = base.child("modules");
                if (modules == null) {
                    continue;
                }
                if (base.child("subprojects") != null) {
                    c.report.warn(pom.rel, "subprojects", base.pathString()
                            + " has both <modules> and <subprojects>; merge them into <subprojects> manually");
                    continue;
                }
                ed.rename(modules, "subprojects");
                List<Element> mods = modules.children("module");
                for (Element m : mods) {
                    ed.rename(m, "subproject");
                }
                c.report.change(pom.rel, "subprojects", "converted " + modules.pathString() + " to <subprojects> ("
                        + mods.size() + (mods.size() == 1 ? " entry)" : " entries)"));
            }
            pom.update(ed.apply(), "subprojects");
        }
    }

    // ---------------------------------------------------------------- subproject-discovery

    static void ruleSubprojectDiscovery(Ctx c) {
        for (Pom pom : c.project.poms) {
            Element root = pom.root();
            Element subs = root.child("subprojects");
            if (subs == null || !"pom".equals(root.childText("packaging"))) {
                continue;
            }
            Element profiles = root.child("profiles");
            boolean profileModules = profiles != null && profiles.children("profile").stream()
                    .anyMatch(p -> p.child("modules") != null || p.child("subprojects") != null);
            if (profileModules) {
                continue;
            }
            List<String> declared = new ArrayList<>();
            for (Element s : subs.children("subproject")) {
                declared.add(s.text());
            }
            if (declared.isEmpty() || subs.elements().size() != declared.size()) {
                continue;
            }
            boolean simple = declared.stream().allMatch(d -> d.matches("[^/\\\\$]+") && !d.equals(".") && !d.equals(".."));
            if (!simple || new HashSet<>(declared).size() != declared.size()) {
                continue;
            }
            Set<String> actual = new TreeSet<>();
            try (Stream<Path> kids = Files.list(pom.dir())) {
                kids.filter(Files::isDirectory).filter(d -> Files.isRegularFile(d.resolve("pom.xml")))
                        .forEach(d -> actual.add(d.getFileName().toString()));
            } catch (IOException e) {
                continue;
            }
            if (!actual.equals(new TreeSet<>(declared))) {
                continue;
            }
            Editor ed = new Editor(pom.doc);
            ed.remove(subs);
            c.report.change(pom.rel, "subproject-discovery", "removed <subprojects> (" + String.join(", ", declared)
                    + "); Maven 4 discovers exactly these subdirectories");
            c.report.info(pom.rel, "subproject-discovery", "the build order of subprojects without mutual"
                    + " dependencies may now follow the directory listing instead of the removed list");
            pom.update(ed.apply(), "subproject-discovery");
        }
    }

    // ---------------------------------------------------------------- inherited-coordinates

    static void ruleInheritedCoordinates(Ctx c) {
        for (Pom pom : c.project.poms) {
            Element root = pom.root();
            Element parent = root.child("parent");
            if (parent == null) {
                continue;
            }
            Editor ed = new Editor(pom.doc);
            for (String n : new String[] {"groupId", "version"}) {
                Element own = root.child(n);
                String pv = parent.childText(n);
                if (own != null && pv != null && own.text().equals(pv)) {
                    ed.remove(own);
                    c.report.change(pom.rel, "inherited-coordinates", "removed <" + n + ">" + own.text() + "</" + n
                            + "> (same as the parent's, inherited)");
                }
            }
            pom.update(ed.apply(), "inherited-coordinates");
        }
    }

    // ---------------------------------------------------------------- parent-inference

    static void ruleParentInference(Ctx c) {
        Index idx = c.index();
        for (Pom pom : c.project.poms) {
            Element parent = pom.root().child("parent");
            if (parent == null) {
                continue;
            }
            Element rpEl = parent.child("relativePath");
            String rp = rpEl == null ? null : rpEl.text();
            if (rp != null && rp.isEmpty()) {
                continue;
            }
            Path pf = Project.pomPath(pom.dir(), rp == null ? ".." : rp);
            Pom parentPom = pf == null ? null : c.project.pom(pf);
            if (parentPom == null || parentPom == pom) {
                continue;
            }
            PomInfo pi = idx.get(parentPom);
            String g = parent.childText("groupId");
            String a = parent.childText("artifactId");
            String v = parent.childText("version");
            boolean match = (a == null || a.equals(pi.artifactId)) && (g == null || g.equals(pi.groupId))
                    && (v == null || v.equals(pi.version)
                            || Objects.equals(idx.resolve(pom, v), idx.resolve(parentPom, pi.version)));
            if (!match) {
                continue;
            }
            List<Element> remove = new ArrayList<>();
            for (String n : new String[] {"groupId", "artifactId", "version"}) {
                addIfNotNull(remove, parent.child(n));
            }
            boolean dropRp = rpEl != null && isDefaultRelativePath(rp);
            if (dropRp) {
                remove.add(rpEl);
            }
            if (remove.isEmpty()) {
                continue;
            }
            Editor ed = new Editor(pom.doc);
            boolean onlyRemoved = parent.children.stream().allMatch(n -> (n instanceof Element e && remove.contains(e))
                    || (n instanceof Text t && t.isBlank()));
            String result;
            if (onlyRemoved) {
                ed.replaceElement(parent, "<parent/>");
                result = "<parent/>";
            } else {
                remove.forEach(ed::remove);
                result = rpEl != null && !dropRp ? "<parent><relativePath>" + rp + "</relativePath></parent>"
                        : "<parent> without coordinates";
            }
            c.report.change(pom.rel, "parent-inference", "reduced <parent> " + pi.groupId + ":" + pi.artifactId
                    + " to " + result + " (inferred from " + c.project.rel(parentPom.file) + ")");
            pom.update(ed.apply(), "parent-inference");
        }
    }

    // ---------------------------------------------------------------- dependency-inference

    static void ruleDependencyInference(Ctx c) {
        Index idx = c.index();
        for (Pom pom : c.project.poms) {
            Element deps = pom.root().child("dependencies");
            if (deps == null) {
                continue;
            }
            Editor ed = new Editor(pom.doc);
            for (Element d : deps.children("dependency")) {
                Element ver = d.child("version");
                if (ver == null) {
                    continue;
                }
                String g = idx.resolve(pom, d.childText("groupId"));
                String a = idx.resolve(pom, d.childText("artifactId"));
                PomInfo module = idx.reactorByGa.get(g + ":" + a);
                if (module == null || module.pom == pom) {
                    continue;
                }
                String declared = idx.resolve(pom, ver.text());
                String actual = idx.resolve(module.pom, module.version);
                if (declared == null || !declared.equals(actual)) {
                    continue;
                }
                ed.remove(ver);
                c.report.change(pom.rel, "dependency-inference", "removed <version>" + ver.text()
                        + "</version> of reactor dependency " + g + ":" + a + " (inferred by Maven 4)");
            }
            pom.update(ed.apply(), "dependency-inference");
        }
    }

    // ---------------------------------------------------------------- java-release

    static final List<String> COMPILER_PROPS = List.of("maven.compiler.release", "maven.compiler.source",
            "maven.compiler.target", "maven.compiler.testRelease", "maven.compiler.testSource",
            "maven.compiler.testTarget");
    static final List<String> COMPILER_PARAMS = List.of("release", "source", "target", "testRelease", "testSource",
            "testTarget");
    static final String COMPILER_KEY = "org.apache.maven.plugins:maven-compiler-plugin";

    record Site(Pom pom, Element element) {}

    static int javaLevel(String v) {
        String t = v.trim();
        if (t.startsWith("1.")) {
            t = t.substring(2);
        }
        try {
            return Integer.parseInt(t);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** Whether the top-most project ancestor of pom inherits from an external Spring Boot parent. */
    static boolean isSpringBootFamily(Index idx, Pom pom) {
        PomInfo top = idx.top(pom);
        Element parent = top.pom.root().child("parent");
        return parent != null && top.externalParent
                && "org.springframework.boot".equals(parent.childText("groupId"));
    }

    static List<Site> compilerSites(Ctx c, Index idx) {
        List<Site> sites = new ArrayList<>();
        for (Pom pom : c.project.poms) {
            boolean springBoot = isSpringBootFamily(idx, pom);
            for (Element base : bases(pom.root())) {
                Element props = base.child("properties");
                if (props != null) {
                    for (Element e : props.elements()) {
                        if (COMPILER_PROPS.contains(e.name) || (springBoot && e.name.equals("java.version"))) {
                            sites.add(new Site(pom, e));
                        }
                    }
                }
            }
            for (Element plugin : plugins(pom.root(), false)) {
                if (!pluginKey(plugin).equals(COMPILER_KEY)) {
                    continue;
                }
                for (Element conf : configurations(plugin)) {
                    for (Element e : conf.elements()) {
                        if (COMPILER_PARAMS.contains(e.name)) {
                            sites.add(new Site(pom, e));
                        }
                    }
                }
            }
        }
        return sites;
    }

    static final Pattern SINGLE_EXPR = Pattern.compile("^\\$\\{([^}]+)}$");

    static void ruleJavaRelease(Ctx c) {
        int target = c.opts.javaVersion;
        Index idx = c.index();
        List<Site> sites = compilerSites(c, idx);
        // Phase 1: raise every literal level (following ${property} references) below the target.
        Map<Pom, Editor> editors = new LinkedHashMap<>();
        Set<Element> raised = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Site s : sites) {
            Site def = s;
            String v = s.element.text();
            for (int hop = 0; hop < 5; hop++) {
                Matcher m = SINGLE_EXPR.matcher(v);
                if (!m.matches()) {
                    break;
                }
                Element pe = idx.propertyElement(def.pom, m.group(1));
                if (pe == null) {
                    if (!COMPILER_PROPS.contains(m.group(1))) {
                        c.report.warn(s.pom.rel, "java-release", "cannot resolve " + v + " used by "
                                + s.element.pathString() + "; check the Java level manually");
                    }
                    def = null;
                    break;
                }
                Pom owner = idx.definingPom(def.pom, m.group(1)).pom;
                def = new Site(owner, pe);
                v = pe.text();
            }
            if (def == null || raised.contains(def.element)) {
                continue;
            }
            int level = javaLevel(v);
            if (level < 0) {
                if (!SINGLE_EXPR.matcher(v).matches()) {
                    c.report.warn(def.pom.rel, "java-release", "unrecognised Java level '" + v + "' in "
                            + def.element.pathString() + "; left unchanged");
                }
                continue;
            }
            if (level < target) {
                raised.add(def.element);
                editors.computeIfAbsent(def.pom, p -> new Editor(p.doc)).setTrimmedText(def.element,
                        String.valueOf(target));
                c.report.change(def.pom.rel, "java-release", "raised " + def.element.pathString() + " from " + v
                        + " to " + target);
            }
        }
        editors.forEach((pom, ed) -> pom.update(ed.apply(), "java-release"));

        // Phase 2: replace source/target pairs by release.
        if (!c.opts.keepSourceTarget) {
            convertToRelease(c);
        }

        // Phase 3: an inheritance family that compiles code but configures no Java level gets one at its top.
        idx = c.index();
        Set<Pom> configured = new HashSet<>();
        for (Site s : compilerSites(c, idx)) {
            configured.add(idx.top(s.pom).pom);
        }
        Map<Pom, Boolean> compiles = new LinkedHashMap<>();
        for (Pom pom : c.project.poms) {
            String packaging = idx.get(pom).packaging;
            boolean code = !packaging.equals("pom") && !packaging.equals("bom");
            compiles.merge(idx.top(pom).pom, code, Boolean::logicalOr);
        }
        for (Map.Entry<Pom, Boolean> family : compiles.entrySet()) {
            Pom top = family.getKey();
            if (!family.getValue() || configured.contains(top)) {
                continue;
            }
            boolean springBoot = isSpringBootFamily(idx, top);
            String name = springBoot ? "java.version" : "maven.compiler.release";
            Editor ed = new Editor(top.doc);
            addProperty(ed, top.root(), name, String.valueOf(target));
            c.report.change(top.rel, "java-release", "added property " + name + "=" + target
                    + " (no Java level was configured)");
            if (idx.get(top).externalParent && !springBoot) {
                c.report.info(top.rel, "java-release", "the external parent may configure the compiler differently;"
                        + " verify that maven.compiler.release=" + target + " takes effect");
            }
            top.update(ed.apply(), "java-release");
        }
    }

    static void convertToRelease(Ctx c) {
        for (Pom pom : c.project.poms) {
            for (Element plugin : plugins(pom.root(), false)) {
                if (pluginKey(plugin).equals(COMPILER_KEY)) {
                    String all = pom.text.substring(plugin.start, plugin.end);
                    if (all.contains("--add-exports") || all.contains("--add-reads") || all.contains("--patch-module")) {
                        c.report.warn(pom.rel, "java-release", "maven-compiler-plugin uses --add-exports/--add-reads/"
                                + "--patch-module, which javac rejects together with --release; source/target were"
                                + " not converted to release anywhere in the project");
                        return;
                    }
                }
            }
        }
        boolean propsConverted = false;
        Set<String> removedProps = new HashSet<>();
        Index idx = c.index();
        for (Pom pom : c.project.poms) {
            Editor ed = new Editor(pom.doc);
            for (Element base : bases(pom.root())) {
                Element props = base.child("properties");
                if (props != null) {
                    for (String prefix : new String[] {"maven.compiler.", "maven.compiler.test"}) {
                        boolean test = prefix.endsWith("test");
                        String src = test ? "maven.compiler.testSource" : "maven.compiler.source";
                        String tgt = test ? "maven.compiler.testTarget" : "maven.compiler.target";
                        String rel = test ? "maven.compiler.testRelease" : "maven.compiler.release";
                        if (convertPair(c, idx, pom, ed, props, src, tgt, rel)) {
                            propsConverted = true;
                            removedProps.add(src);
                            removedProps.add(tgt);
                        }
                    }
                }
            }
            for (Element plugin : plugins(pom.root(), false)) {
                if (!pluginKey(plugin).equals(COMPILER_KEY)) {
                    continue;
                }
                for (Element conf : configurations(plugin)) {
                    convertPair(c, idx, pom, ed, conf, "source", "target", "release");
                    convertPair(c, idx, pom, ed, conf, "testSource", "testTarget", "testRelease");
                }
            }
            pom.update(ed.apply(), "java-release");
        }
        if (!propsConverted) {
            return;
        }
        // References to removed properties now point at the release property.
        Set<String> stillDefined = new HashSet<>();
        for (Pom pom : c.project.poms) {
            for (Element base : bases(pom.root())) {
                Element props = base.child("properties");
                if (props != null) {
                    props.elements().forEach(e -> stillDefined.add(e.name));
                }
            }
        }
        for (Pom pom : c.project.poms) {
            Editor ed = new Editor(pom.doc);
            List<Text> texts = new ArrayList<>();
            collectTexts(pom.root(), texts);
            for (Text t : texts) {
                String updated = t.raw;
                for (String p : removedProps) {
                    if (stillDefined.contains(p)) {
                        continue;
                    }
                    String rel = p.contains("test") ? "maven.compiler.testRelease" : "maven.compiler.release";
                    updated = updated.replace("${" + p + "}", "${" + rel + "}");
                }
                if (!updated.equals(t.raw)) {
                    ed.replace(t.start, t.end, t.cdata ? "<![CDATA[" + updated + "]]>" : updated);
                    c.report.change(pom.rel, "java-release", "updated reference(s) to maven.compiler.source/target in "
                            + t.parent.pathString() + " to the release property");
                }
            }
            pom.update(ed.apply(), "java-release");
        }
    }

    /** Replaces src/tgt children of container by a single rel child; returns true if changed. */
    static boolean convertPair(Ctx c, Index idx, Pom pom, Editor ed, Element container, String src, String tgt,
            String rel) {
        Element s = lastChild(container, src);
        Element t = lastChild(container, tgt);
        Element r = lastChild(container, rel);
        if (s == null && t == null) {
            return false;
        }
        if (r != null) {
            if (s != null) {
                ed.remove(s);
            }
            if (t != null) {
                ed.remove(t);
            }
            c.report.change(pom.rel, "java-release", "removed " + (s != null ? src : "") + (s != null && t != null
                    ? " and " : "") + (t != null ? tgt : "") + " from " + container.pathString() + " (superseded by "
                    + rel + ")");
            return true;
        }
        if (s != null && t != null && !s.text().equals(t.text())
                && !idx.resolve(pom, s.text()).equals(idx.resolve(pom, t.text()))) {
            c.report.warn(pom.rel, "java-release", src + " (" + s.text() + ") and " + tgt + " (" + t.text()
                    + ") differ in " + container.pathString() + "; not converted to " + rel);
            return false;
        }
        Element keep = s != null ? s : t;
        ed.rename(keep, rel);
        if (s != null && t != null) {
            ed.remove(t);
        }
        c.report.change(pom.rel, "java-release", "replaced " + (s != null ? src : "") + (s != null && t != null ? "/"
                : "") + (t != null ? tgt : "") + " with " + rel + "=" + keep.text() + " in " + container.pathString());
        return true;
    }

    static Element lastChild(Element parent, String name) {
        List<Element> l = parent.children(name);
        return l.isEmpty() ? null : l.get(l.size() - 1);
    }

    static final List<String> PROPERTIES_BEFORE = List.of("dependencyManagement", "dependencies", "build",
            "reporting", "profiles");

    static void addProperty(Editor ed, Element project, String name, String value) {
        Element props = project.child("properties");
        String frag = "<" + name + ">" + Xml.escape(value) + "</" + name + ">";
        if (props != null) {
            ed.append(props, frag);
            return;
        }
        String block = "<properties>\n\t" + frag + "\n</properties>";
        for (String n : PROPERTIES_BEFORE) {
            Element before = project.child(n);
            if (before != null) {
                ed.insertBefore(before, block);
                return;
            }
        }
        ed.append(project, block);
    }

    // ---------------------------------------------------------------- plugin-upgrades

    record PluginUpgrade(String key, String minVersion, String latestPreRelease, String reason, int minJdk) {}

    // S11a: mvnup PluginUpgradeStrategy.PLUGIN_UPGRADES (Maven 4.0.0-rc-7)
    static final List<PluginUpgrade> PLUGIN_UPGRADES = List.of(
            new PluginUpgrade("org.apache.maven.plugins:maven-compiler-plugin", "3.11.0", "4.0.0-beta-4",
                    "versions before 3.11 cannot find ErrorProne under Maven 4 classloading", 0),
            new PluginUpgrade("org.codehaus.mojo:exec-maven-plugin", "3.5.0", null, "Maven 4 compatibility", 0),
            new PluginUpgrade("org.apache.maven.plugins:maven-enforcer-plugin", "3.5.0", null, "Maven 4 compatibility", 0),
            new PluginUpgrade("org.codehaus.mojo:flatten-maven-plugin", "1.2.7", null, "Maven 4 compatibility", 0),
            new PluginUpgrade("org.apache.maven.plugins:maven-shade-plugin", "3.5.0", null, "Maven 4 compatibility", 0),
            new PluginUpgrade("org.apache.maven.plugins:maven-remote-resources-plugin", "3.0.0", null,
                    "Maven 4 compatibility", 0),
            new PluginUpgrade("org.apache.maven.plugins:maven-surefire-plugin", "3.5.2", null, "Maven 4 compatibility", 0),
            new PluginUpgrade("org.apache.maven.plugins:maven-failsafe-plugin", "3.5.2", null, "Maven 4 compatibility", 0),
            new PluginUpgrade("org.apache.maven.plugins:maven-surefire-report-plugin", "3.5.2", null,
                    "Maven 4 compatibility", 0),
            new PluginUpgrade("net.alchim31.maven:scala-maven-plugin", "4.9.5", null,
                    "older versions mutate immutable Maven 4 API lists", 0),
            new PluginUpgrade("org.apache.maven.plugins:maven-resources-plugin", "3.3.1", null,
                    "Maven 4 compatibility", 0),
            new PluginUpgrade("org.apache.maven.plugins:maven-jar-plugin", "3.4.1", "4.0.0-beta-1",
                    "pre-release versions were compiled against a different Maven 4 API", 0),
            new PluginUpgrade("org.apache.maven.plugins:maven-install-plugin", "3.1.4", "4.0.0-beta-2",
                    "pre-release versions were compiled against a different Maven 4 API", 0),
            new PluginUpgrade("org.apache.maven.plugins:maven-deploy-plugin", "3.1.4", "4.0.0-beta-2",
                    "pre-release versions were compiled against a different Maven 4 API", 0),
            new PluginUpgrade("org.apache.maven.plugins:maven-clean-plugin", "3.5.0", "4.0.0-beta-2",
                    "pre-release versions were compiled against a different Maven 4 API", 0),
            new PluginUpgrade("org.codehaus.mojo:jaxb2-maven-plugin", "3.2.0", null,
                    "older versions depend on a parent POM that Maven 4 rejects", 0),
            new PluginUpgrade("io.quarkus:quarkus-maven-plugin", "3.26.0", null, "Maven 4 compatibility", 0),
            new PluginUpgrade("io.quarkus.platform:quarkus-maven-plugin", "3.26.0", null, "Maven 4 compatibility", 0),
            new PluginUpgrade("org.codehaus.gmavenplus:gmavenplus-plugin", "4.2.0", null,
                    "older versions mutate immutable Maven 4 API lists", 0),
            new PluginUpgrade("org.apache.maven.plugins:maven-war-plugin", "3.4.0", null,
                    "older versions use reflection blocked on JDK 17+", 0),
            new PluginUpgrade("org.apache.maven.plugins:maven-ear-plugin", "3.4.0", null,
                    "older versions use reflection blocked on JDK 17+", 0),
            new PluginUpgrade("org.apache.felix:maven-bundle-plugin", "5.1.1", null,
                    "older bndlib throws ConcurrentModificationException on JDK 17+", 0),
            new PluginUpgrade("biz.aQute.bnd:bnd-maven-plugin", "5.1.0", null,
                    "older versions throw ConcurrentModificationException on JDK 17+", 0),
            new PluginUpgrade("org.apache.maven.plugins:maven-checkstyle-plugin", "3.6.0", null,
                    "Maven 4 compatibility", 21),
            new PluginUpgrade("org.apache.maven.plugins:maven-toolchains-plugin", "3.2.0", null,
                    "older versions lack the select-jdk-toolchain goal", 0));

    // S11e: default lifecycle plugin versions bound by Maven 4.0.0-rc-7 (impl/maven-core/pom.xml lifecycle.*)
    static final Map<String, String> MAVEN4_DEFAULT_VERSIONS = Map.ofEntries(
            Map.entry("org.apache.maven.plugins:maven-clean-plugin", "3.5.0"),
            Map.entry("org.apache.maven.plugins:maven-compiler-plugin", "3.16.0"),
            Map.entry("org.apache.maven.plugins:maven-deploy-plugin", "3.2.0"),
            Map.entry("org.apache.maven.plugins:maven-ear-plugin", "3.4.0"),
            Map.entry("org.apache.maven.plugins:maven-ejb-plugin", "3.3.0"),
            Map.entry("org.apache.maven.plugins:maven-install-plugin", "3.2.0"),
            Map.entry("org.apache.maven.plugins:maven-jar-plugin", "3.5.1"),
            Map.entry("org.apache.maven.plugins:maven-plugin-plugin", "3.16.0"),
            Map.entry("org.apache.maven.plugins:maven-rar-plugin", "3.1.0"),
            Map.entry("org.apache.maven.plugins:maven-resources-plugin", "3.5.0"),
            Map.entry("org.apache.maven.plugins:maven-site-plugin", "3.22.0"),
            Map.entry("org.apache.maven.plugins:maven-surefire-plugin", "3.6.0"),
            Map.entry("org.apache.maven.plugins:maven-war-plugin", "3.5.1"));

    record UpgradeTarget(String version, String preRelease, String reason, int minJdk) {}

    static Map<String, UpgradeTarget> upgradeTargets(boolean minimal) {
        Map<String, UpgradeTarget> r = new LinkedHashMap<>();
        for (PluginUpgrade u : PLUGIN_UPGRADES) {
            r.put(u.key, new UpgradeTarget(u.minVersion, u.latestPreRelease, u.reason, u.minJdk));
        }
        if (!minimal) {
            for (Map.Entry<String, String> e : MAVEN4_DEFAULT_VERSIONS.entrySet()) {
                UpgradeTarget t = r.get(e.getKey());
                if (t == null) {
                    r.put(e.getKey(), new UpgradeTarget(e.getValue(), null, "default version bound by Maven 4", 0));
                } else if (Versions.compare(e.getValue(), t.version) > 0) {
                    r.put(e.getKey(), new UpgradeTarget(e.getValue(), t.preRelease, "default version bound by Maven 4",
                            t.minJdk));
                }
            }
        }
        return r;
    }

    /** New version for the plugin, or null if the current version is fine. */
    static String upgradedVersion(String current, UpgradeTarget t) {
        if (current.startsWith("4.0.0-")) {
            if (t.preRelease != null) {
                return Versions.compare(current, t.preRelease) < 0 ? t.preRelease : null;
            }
            return t.version;
        }
        return Versions.compare(current, t.version) < 0 ? t.version : null;
    }

    static String quarkusPlatformVersion(Index idx, Pom pom) {
        for (PomInfo i = idx.get(pom); i != null; i = i.parent) {
            for (Element list : dependencyLists(i.pom.root())) {
                for (Element d : list.children("dependency")) {
                    String g = d.childText("groupId");
                    String a = d.childText("artifactId");
                    if (("io.quarkus".equals(g) || "io.quarkus.platform".equals(g)) && a != null
                            && a.startsWith("quarkus") && a.endsWith("bom")) {
                        return idx.resolve(i.pom, d.childText("version"));
                    }
                }
            }
        }
        return null;
    }

    static void rulePluginUpgrades(Ctx c) {
        Map<String, UpgradeTarget> targets = upgradeTargets(c.opts.minimalPluginUpgrades);
        Index idx = c.index();
        Map<Pom, Editor> editors = new LinkedHashMap<>();
        Set<Element> done = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Pom pom : c.project.poms) {
            for (Element plugin : plugins(pom.root(), true)) {
                String key = pluginKey(plugin);
                if (key.equals("org.scala-tools:maven-scala-plugin")) {
                    Editor ed = editors.computeIfAbsent(pom, p -> new Editor(p.doc));
                    ed.setTrimmedText(plugin.child("groupId"), "net.alchim31.maven");
                    ed.setTrimmedText(plugin.child("artifactId"), "scala-maven-plugin");
                    Element v = plugin.child("version");
                    if (v != null) {
                        ed.setTrimmedText(v, "4.9.5");
                    }
                    c.report.change(pom.rel, "plugin-upgrades", "replaced unmaintained org.scala-tools:maven-scala-plugin"
                            + " with net.alchim31.maven:scala-maven-plugin" + (v != null ? ":4.9.5" : ""));
                    continue;
                }
                upgradePluginDependencies(c, idx, pom, plugin, editors, done);
                UpgradeTarget t = targets.get(key);
                if (t == null) {
                    continue;
                }
                Element ver = plugin.child("version");
                if (ver == null) {
                    continue;
                }
                if (key.endsWith(":maven-shade-plugin")) {
                    List<String> custom = new ArrayList<>();
                    plugin.walk(e -> {
                        String impl = e.attr("implementation");
                        if (e.name.equals("transformer") && impl != null
                                && !impl.startsWith("org.apache.maven.plugins.shade.resource.")) {
                            custom.add(impl);
                        }
                    });
                    if (!custom.isEmpty()) {
                        c.report.warn(pom.rel, "plugin-upgrades", "maven-shade-plugin was not upgraded because it uses"
                                + " custom transformers " + custom + "; upgrade it to >= " + t.version + " manually");
                        continue;
                    }
                }
                if (key.endsWith(":quarkus-maven-plugin")) {
                    String platform = quarkusPlatformVersion(idx, pom);
                    if (platform == null || platform.contains("${") || javaLevel(platform.split("\\.")[0]) < 3) {
                        c.report.warn(pom.rel, "plugin-upgrades", key + " was not upgraded: the Quarkus platform"
                                + " version (" + (platform == null ? "not found" : platform)
                                + ") is unknown or older than 3.x; upgrade Quarkus manually");
                        continue;
                    }
                }
                if (t.minJdk > c.opts.javaVersion) {
                    c.report.warn(pom.rel, "plugin-upgrades", key + " needs version >= " + t.version + " for Maven 4,"
                            + " which requires Java " + t.minJdk + "; not upgraded for --java-version "
                            + c.opts.javaVersion);
                    continue;
                }
                upgradeVersionElement(c, idx, pom, ver, key, t, editors, done);
            }
        }
        editors.forEach((pom, ed) -> pom.update(ed.apply(), "plugin-upgrades"));
        Pom root = c.project.rootPom();
        if (idx.get(root).externalParent) {
            Element parent = root.root().child("parent");
            c.report.info(root.rel, "plugin-upgrades", "plugin versions managed by the external parent "
                    + parent.childText("groupId") + ":" + parent.childText("artifactId") + ":"
                    + parent.childText("version") + " were not checked; run `mvnup check --plugins` with Maven 4"
                    + " to analyse the effective POM");
        }
    }

    static void upgradeVersionElement(Ctx c, Index idx, Pom pom, Element ver, String key, UpgradeTarget t,
            Map<Pom, Editor> editors, Set<Element> done) {
        String v = ver.text();
        Matcher m = SINGLE_EXPR.matcher(v);
        if (m.matches()) {
            Element def = idx.propertyElement(pom, m.group(1));
            if (def == null) {
                if (!idx.userProps.containsKey(m.group(1))) {
                    c.report.warn(pom.rel, "plugin-upgrades", "version of " + key + " is " + v + ", which is not"
                            + " defined in this project; make sure it is >= " + t.version);
                }
                return;
            }
            if (done.contains(def)) {
                return;
            }
            String current = def.text();
            String neu = current.contains("${") ? null : upgradedVersion(current, t);
            if (neu != null) {
                done.add(def);
                Pom owner = idx.definingPom(pom, m.group(1)).pom;
                editors.computeIfAbsent(owner, p -> new Editor(p.doc)).setTrimmedText(def, neu);
                c.report.change(owner.rel, "plugin-upgrades", "set property " + m.group(1) + " (version of " + key
                        + ") from " + current + " to " + neu + " (" + t.reason + ")");
            }
            return;
        }
        if (v.contains("${") || done.contains(ver)) {
            return;
        }
        String neu = upgradedVersion(v, t);
        if (neu != null) {
            done.add(ver);
            editors.computeIfAbsent(pom, p -> new Editor(p.doc)).setTrimmedText(ver, neu);
            String verb = v.startsWith("4.0.0-") ? "replaced pre-release " : "upgraded ";
            c.report.change(pom.rel, "plugin-upgrades", verb + key + " " + v + " with " + neu + " (" + t.reason + ")");
        }
    }

    static void upgradePluginDependencies(Ctx c, Index idx, Pom pom, Element plugin, Map<Pom, Editor> editors,
            Set<Element> done) {
        Element deps = plugin.child("dependencies");
        if (deps == null || !pluginKey(plugin).equals("org.apache.maven.plugins:maven-enforcer-plugin")) {
            return;
        }
        for (Element d : deps.children("dependency")) {
            if ("org.codehaus.mojo".equals(d.childText("groupId")) && "extra-enforcer-rules".equals(d.childText("artifactId"))
                    && d.child("version") != null) {
                upgradeVersionElement(c, idx, pom, d.child("version"), "org.codehaus.mojo:extra-enforcer-rules",
                        new UpgradeTarget("1.4", null, "older versions use an API removed in Maven 4", 0), editors, done);
            }
        }
    }

    // ---------------------------------------------------------------- lock-plugin-versions

    // S11r: impl/maven-core/.../lifecycle/providers/packaging/*LifecycleMappingProvider (Maven 4.0.0-rc-7)
    static final Map<String, List<String>> PACKAGING_PLUGINS = Map.of(
            "pom", List.of("install", "deploy"),
            "bom", List.of("install", "deploy"),
            "jar", List.of("resources", "compiler", "surefire", "jar", "install", "deploy"),
            "war", List.of("resources", "compiler", "surefire", "war", "install", "deploy"),
            "ear", List.of("resources", "ear", "install", "deploy"),
            "ejb", List.of("resources", "compiler", "surefire", "ejb", "install", "deploy"),
            "rar", List.of("resources", "compiler", "surefire", "rar", "install", "deploy"),
            "maven-plugin", List.of("resources", "compiler", "surefire", "jar", "plugin", "install", "deploy"));
    static final List<String> LIFECYCLE_ORDER = List.of("clean", "resources", "compiler", "surefire", "jar", "war",
            "ear", "ejb", "rar", "plugin", "install", "deploy");

    static void ruleLockPluginVersions(Ctx c) {
        Index idx = c.index();
        Map<Pom, Set<String>> missingByTop = new LinkedHashMap<>();
        for (Pom pom : c.project.poms) {
            PomInfo top = idx.top(pom);
            if (top.externalParent) {
                continue;
            }
            Set<String> needed = new LinkedHashSet<>();
            needed.add("clean");
            needed.addAll(PACKAGING_PLUGINS.getOrDefault(idx.get(pom).packaging, List.of()));
            Set<String> locked = new HashSet<>();
            for (PomInfo i = idx.get(pom); i != null; i = i.parent) {
                Element build = i.pom.root().child("build");
                if (build == null) {
                    continue;
                }
                for (Element list : new Element[] {build.child("plugins"), build.path("pluginManagement", "plugins")}) {
                    if (list == null) {
                        continue;
                    }
                    for (Element p : list.children("plugin")) {
                        String v = p.childText("version");
                        if (v != null && !v.isEmpty()) {
                            locked.add(pluginKey(p));
                        }
                    }
                }
            }
            for (String n : needed) {
                if (!locked.contains(DEFAULT_PLUGIN_GROUP + ":maven-" + n + "-plugin")) {
                    missingByTop.computeIfAbsent(top.pom, k -> new TreeSet<>(
                            Comparator.comparingInt(LIFECYCLE_ORDER::indexOf))).add(n);
                }
            }
        }
        for (Map.Entry<Pom, Set<String>> e : missingByTop.entrySet()) {
            Pom top = e.getKey();
            List<String> entries = new ArrayList<>();
            for (String n : e.getValue()) {
                String a = "maven-" + n + "-plugin";
                String v = MAVEN4_DEFAULT_VERSIONS.get(DEFAULT_PLUGIN_GROUP + ":" + a);
                entries.add("<plugin>\n\t<groupId>" + DEFAULT_PLUGIN_GROUP + "</groupId>\n\t<artifactId>" + a
                        + "</artifactId>\n\t<version>" + v + "</version>\n</plugin>");
                c.report.change(top.rel, "lock-plugin-versions", "locked " + a + " to " + v
                        + " in <pluginManagement> (the version Maven 4 binds by default)");
            }
            Editor ed = new Editor(top.doc);
            addManagedPlugins(ed, top.root(), String.join("\n", entries));
            top.update(ed.apply(), "lock-plugin-versions");
        }
    }

    static String indentFragment(String fragment, int levels) {
        return fragment.replaceAll("(?m)^", "\t".repeat(levels));
    }

    static void addManagedPlugins(Editor ed, Element project, String plugins) {
        Element build = project.child("build");
        if (build == null) {
            String block = "<build>\n\t<pluginManagement>\n\t\t<plugins>\n" + indentFragment(plugins, 3)
                    + "\n\t\t</plugins>\n\t</pluginManagement>\n</build>";
            Element before = firstChild(project, "reporting", "profiles");
            if (before != null) {
                ed.insertBefore(before, block);
            } else {
                ed.append(project, block);
            }
            return;
        }
        Element pm = build.child("pluginManagement");
        if (pm == null) {
            String block = "<pluginManagement>\n\t<plugins>\n" + indentFragment(plugins, 2)
                    + "\n\t</plugins>\n</pluginManagement>";
            Element before = build.child("plugins");
            if (before != null) {
                ed.insertBefore(before, block);
            } else {
                ed.append(build, block);
            }
            return;
        }
        Element list = pm.child("plugins");
        if (list == null) {
            ed.append(pm, "<plugins>\n" + indentFragment(plugins, 1) + "\n</plugins>");
        } else {
            ed.append(list, plugins);
        }
    }

    static Element firstChild(Element parent, String... names) {
        for (Element k : parent.elements()) {
            for (String n : names) {
                if (k.name.equals(n)) {
                    return k;
                }
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- automatic-module-name

    static void ruleAutomaticModuleName(Ctx c) {
        Index idx = c.index();
        for (Pom pom : c.project.poms) {
            Editor ed = new Editor(pom.doc);
            pom.root().walk(el -> {
                if (!el.name.equals("Automatic-Module-Name")) {
                    return;
                }
                String v = el.text();
                if (v.contains("${")) {
                    String resolved = idx.resolve(pom, v);
                    if (resolved.contains("-") && !resolved.contains("${")) {
                        c.report.warn(pom.rel, "automatic-module-name", "Automatic-Module-Name " + v + " resolves to "
                                + resolved + ", which is not a valid Java module name");
                    }
                } else if (v.contains("-")) {
                    String fixed = v.replace('-', '.');
                    ed.setTrimmedText(el, fixed);
                    c.report.change(pom.rel, "automatic-module-name", "Automatic-Module-Name " + v + " -> " + fixed);
                }
            });
            pom.update(ed.apply(), "automatic-module-name");
        }
    }

    // ---------------------------------------------------------------- antrun-nashorn

    static final Set<String> JS_LANGUAGES = Set.of("javascript", "js", "ecmascript");
    static final List<String> PLUGIN_ELEMENTS_AFTER_DEPENDENCIES = List.of("goals", "inherited", "configuration");

    static void ruleAntrunNashorn(Ctx c) {
        for (Pom pom : c.project.poms) {
            Editor ed = new Editor(pom.doc);
            for (Element plugin : plugins(pom.root(), false)) {
                if (!pluginKey(plugin).equals("org.apache.maven.plugins:maven-antrun-plugin")) {
                    continue;
                }
                boolean[] js = {false};
                plugin.walk(e -> {
                    String lang = e.attr("language");
                    if (e.name.equals("script") && lang != null && JS_LANGUAGES.contains(lang.toLowerCase(Locale.ROOT))) {
                        js[0] = true;
                    }
                });
                if (!js[0]) {
                    continue;
                }
                Element deps = plugin.child("dependencies");
                if (deps != null && deps.children("dependency").stream()
                        .anyMatch(d -> "nashorn-core".equals(d.childText("artifactId")))) {
                    continue;
                }
                String dep = "<dependency>\n\t<groupId>org.openjdk.nashorn</groupId>\n\t<artifactId>nashorn-core"
                        + "</artifactId>\n\t<version>15.7</version>\n</dependency>";
                if (deps != null) {
                    ed.append(deps, dep);
                } else {
                    String block = "<dependencies>\n" + dep.replaceAll("(?m)^", "\t") + "\n</dependencies>";
                    Element before = null;
                    for (String n : PLUGIN_ELEMENTS_AFTER_DEPENDENCIES) {
                        Element e = plugin.child(n);
                        if (e != null && (before == null || e.start < before.start)) {
                            before = e;
                        }
                    }
                    if (before != null) {
                        ed.insertBefore(before, block);
                    } else {
                        ed.append(plugin, block);
                    }
                }
                c.report.change(pom.rel, "antrun-nashorn", "added org.openjdk.nashorn:nashorn-core:15.7 to"
                        + " maven-antrun-plugin (JavaScript <script> needs a script engine on JDK 17+)");
                c.report.info(pom.rel, "antrun-nashorn", "Nashorn is unmaintained; consider GraalJS"
                        + " (org.graalvm.js:js-scriptengine) or replacing the JavaScript");
            }
            pom.update(ed.apply(), "antrun-nashorn");
        }
    }

    // ---------------------------------------------------------------- enforcer-ranges

    static void ruleEnforcerRanges(Ctx c) {
        String target = c.opts.mavenVersion;
        String targetRelease = target.replaceFirst("-.*$", "");
        String java = String.valueOf(c.opts.javaVersion);
        Index idx = c.index();
        for (Pom pom : c.project.poms) {
            Editor ed = new Editor(pom.doc);
            for (Element plugin : plugins(pom.root(), false)) {
                if (!pluginKey(plugin).equals("org.apache.maven.plugins:maven-enforcer-plugin")) {
                    continue;
                }
                plugin.walk(e -> {
                    boolean maven = e.name.equals("requireMavenVersion");
                    if (!maven && !e.name.equals("requireJavaVersion")) {
                        return;
                    }
                    Element ver = e.child("version");
                    if (ver == null) {
                        return;
                    }
                    String spec = ver.text();
                    // Maven interpolates plugin configuration with the project's properties before the enforcer runs.
                    String resolved = idx.resolve(pom, spec);
                    Range r = Range.parse(resolved);
                    if (r == null) {
                        if (!spec.isEmpty()) {
                            c.report.warn(pom.rel, "enforcer-ranges", "cannot evaluate " + e.name + " '" + spec
                                    + "'; make sure it allows " + (maven ? "Maven " + target : "Java " + java));
                        }
                        return;
                    }
                    boolean ok = maven ? r.contains(target) && r.contains(targetRelease) : r.contains(java);
                    if (ok) {
                        return;
                    }
                    if (!resolved.equals(spec)) {
                        c.report.warn(pom.rel, "enforcer-ranges", e.name + " '" + spec + "' resolves to '" + resolved
                                + "', which excludes " + (maven ? "Maven " + target : "Java " + java)
                                + "; change the property it uses");
                        return;
                    }
                    if (r.plainMinimum) {
                        c.report.warn(pom.rel, "enforcer-ranges", e.name + " requires at least " + spec
                                + ", which excludes " + (maven ? "Maven " + target : "Java " + java));
                        return;
                    }
                    Range.Part last = r.parts.get(r.parts.size() - 1);
                    String probe = maven ? target : java;
                    boolean lowerOk = last.lower().isEmpty() || Versions.compare(probe, last.lower()) >= 0;
                    if (!lowerOk) {
                        c.report.warn(pom.rel, "enforcer-ranges", e.name + " '" + spec + "' requires a newer version"
                                + " than " + (maven ? "Maven " + target : "Java " + java) + "; left unchanged");
                        return;
                    }
                    String neu = maven ? r.withLastUpper("5", false) : r.withLastUpper("", false);
                    ed.setTrimmedText(ver, neu);
                    c.report.change(pom.rel, "enforcer-ranges", e.name + " " + spec + " -> " + neu + " (excluded "
                            + (maven ? "Maven " + target : "Java " + java) + ")");
                });
            }
            pom.update(ed.apply(), "enforcer-ranges");
        }
    }

    // ---------------------------------------------------------------- maven-properties-file

    static void ruleMavenPropertiesFile(Ctx c) {
        ProjectFile old = c.project.file(".mvn/maven.properties");
        if (old.text == null) {
            return;
        }
        ProjectFile neu = c.project.file(".mvn/maven-user.properties");
        if (neu.text != null) {
            c.report.warn(".mvn/maven.properties", "maven-properties-file", "both .mvn/maven.properties and"
                    + " .mvn/maven-user.properties exist; merge maven.properties into maven-user.properties manually");
            return;
        }
        neu.text = old.text;
        old.text = null;
        c.report.change(".mvn/maven.properties", "maven-properties-file", "renamed to .mvn/maven-user.properties"
                + " (maven.properties is deprecated)");
    }

    // ---------------------------------------------------------------- flatten-plugin

    static final Set<String> FLATTEN_KEYS = Set.of("flattenMode", "updatePomFile", "outputDirectory",
            "flattenedPomFilename");
    static final Set<String> FLATTEN_PLUGIN_CHILDREN = Set.of("groupId", "artifactId", "version", "configuration",
            "executions", "inherited");
    static final Set<String> FLATTEN_EXECUTION_CHILDREN = Set.of("id", "phase", "goals", "configuration", "inherited");
    static final Set<String> PRUNABLE = Set.of("plugins", "pluginManagement", "build");

    static void ruleFlattenPlugin(Ctx c) {
        Set<String> versionProps = new LinkedHashSet<>();
        for (Pom pom : c.project.poms) {
            Editor ed = new Editor(pom.doc);
            Set<Element> removing = new LinkedHashSet<>();
            List<Element> flattenPlugins = new ArrayList<>();
            for (Element plugin : plugins(pom.root(), false)) {
                if (pluginKey(plugin).equals("org.codehaus.mojo:flatten-maven-plugin")) {
                    flattenPlugins.add(plugin);
                }
            }
            Set<String> modes = new LinkedHashSet<>();
            for (Element plugin : flattenPlugins) {
                for (Element conf : configurations(plugin)) {
                    String m = conf.childText("flattenMode");
                    if (m != null) {
                        modes.add(m);
                    }
                }
            }
            String mode = modes.isEmpty() ? "defaults" : String.join("/", modes);
            String reason = null;
            for (Element plugin : flattenPlugins) {
                reason = reason != null ? reason : flattenCustomization(plugin);
            }
            if (reason != null) {
                c.report.warn(pom.rel, "flatten-plugin", "flatten-maven-plugin kept because of " + reason
                        + "; check whether the Maven 4 consumer POM (maven.consumer.pom.flatten) covers it");
                continue;
            }
            for (Element plugin : flattenPlugins) {
                if (!mode.equals("resolveCiFriendliesOnly")) {
                    c.consumerFlatten = true;
                    c.consumerFlattenMode = mode;
                }
                String v = plugin.childText("version");
                if (v != null) {
                    Matcher m = SINGLE_EXPR.matcher(v);
                    if (m.matches()) {
                        versionProps.add(m.group(1));
                    }
                }
                removing.add(plugin);
                c.report.change(pom.rel, "flatten-plugin", "removed flatten-maven-plugin (flattenMode " + mode
                        + ") from " + plugin.parent.pathString() + "; Maven 4 resolves CI-friendly versions and builds"
                        + " the consumer POM itself");
            }
            removePruning(ed, removing, PRUNABLE);
            pom.update(ed.apply(), "flatten-plugin");
        }
        removeUnusedProperties(c, versionProps, "flatten-plugin");
        if (c.consumerFlatten) {
            ProjectFile f = c.project.file(".mvn/maven-user.properties");
            String existing = f.text == null ? "" : f.text;
            if (!Pattern.compile("(?m)^\\s*maven\\.consumer\\.pom\\.flatten\\s*[=:]").matcher(existing).find()) {
                String nl = existing.contains("\r\n") ? "\r\n" : "\n";
                String prefix = existing.isEmpty() || existing.endsWith("\n") ? existing : existing + nl;
                f.text = prefix + "# Maven 4 consumer POM flattening (replaces flatten-maven-plugin)" + nl
                        + "maven.consumer.pom.flatten=true" + nl;
                c.report.change(".mvn/maven-user.properties", "flatten-plugin", "set maven.consumer.pom.flatten=true"
                        + " (the removed flatten-maven-plugin used flattenMode " + c.consumerFlattenMode + ")");
            }
        }
    }

    /** Returns a description of flatten-maven-plugin customisations Maven 4 does not replace, or null. */
    static String flattenCustomization(Element plugin) {
        for (Element child : plugin.elements()) {
            if (!FLATTEN_PLUGIN_CHILDREN.contains(child.name)) {
                return "<" + child.name + ">";
            }
        }
        for (Element conf : configurations(plugin)) {
            for (Element k : conf.elements()) {
                if (!FLATTEN_KEYS.contains(k.name)) {
                    return "configuration <" + k.name + ">";
                }
            }
        }
        Element execs = plugin.child("executions");
        if (execs != null) {
            for (Element ex : execs.children("execution")) {
                for (Element k : ex.elements()) {
                    if (!FLATTEN_EXECUTION_CHILDREN.contains(k.name)) {
                        return "execution <" + k.name + ">";
                    }
                }
                Element goals = ex.child("goals");
                if (goals != null) {
                    for (Element goal : goals.children("goal")) {
                        if (!goal.text().equals("flatten") && !goal.text().equals("clean")) {
                            return "goal " + goal.text();
                        }
                    }
                }
            }
        }
        return null;
    }

    /** Removes top-level property definitions that are no longer referenced anywhere in the project. */
    static void removeUnusedProperties(Ctx c, Set<String> names, String rule) {
        for (String name : names) {
            String ref = "${" + name + "}";
            boolean used = c.project.poms.stream().anyMatch(p -> p.text.contains(ref));
            if (used) {
                continue;
            }
            for (Pom pom : c.project.poms) {
                Element props = pom.root().child("properties");
                if (props == null || props.child(name) == null) {
                    continue;
                }
                Editor ed = new Editor(pom.doc);
                List<Element> defs = props.children(name);
                boolean emptyAfter = props.elements().size() == defs.size() && !props.hasComments();
                if (emptyAfter) {
                    ed.remove(props);
                } else {
                    defs.forEach(ed::remove);
                }
                c.report.change(pom.rel, rule, "removed unused property " + name);
                pom.update(ed.apply(), rule);
            }
        }
    }

    // ---------------------------------------------------------------- encoding-properties

    static final List<String> ENCODING_PROPS = List.of("project.build.sourceEncoding", "project.reporting.outputEncoding");

    static void ruleEncodingProperties(Ctx c) {
        Index idx = c.index();
        Map<Pom, List<Element>> removals = new LinkedHashMap<>();
        for (Pom pom : c.project.poms) {
            if (!idx.chainInside(pom)) {
                continue;
            }
            Element props = pom.root().child("properties");
            if (props == null) {
                continue;
            }
            for (String name : ENCODING_PROPS) {
                List<Element> defs = props.children(name);
                if (defs.isEmpty() || !defs.get(defs.size() - 1).text().equalsIgnoreCase("UTF-8")) {
                    continue;
                }
                boolean ancestorsUtf8 = true;
                for (PomInfo a = idx.get(pom).parent; a != null; a = a.parent) {
                    String v = a.props.get(name);
                    if (v != null && !v.equalsIgnoreCase("UTF-8")) {
                        ancestorsUtf8 = false;
                    }
                }
                if (ancestorsUtf8) {
                    removals.computeIfAbsent(pom, k -> new ArrayList<>()).addAll(defs);
                }
            }
        }
        for (Map.Entry<Pom, List<Element>> e : removals.entrySet()) {
            Pom pom = e.getKey();
            Element props = pom.root().child("properties");
            Editor ed = new Editor(pom.doc);
            if (props.elements().size() == e.getValue().size() && !props.hasComments()) {
                ed.remove(props);
            } else {
                e.getValue().forEach(ed::remove);
            }
            for (Element def : e.getValue()) {
                c.report.change(pom.rel, "encoding-properties", "removed " + def.name + "=" + def.text()
                        + " (UTF-8 is the Maven 4 default for model 4.1.0)");
            }
            pom.update(ed.apply(), "encoding-properties");
        }
    }

    // ---------------------------------------------------------------- bom-packaging

    static void ruleBomPackaging(Ctx c) {
        Index idx = c.index();
        Set<Pom> parents = new HashSet<>();
        Set<String> imported = new HashSet<>();
        for (Pom pom : c.project.poms) {
            PomInfo i = idx.get(pom);
            if (i.parent != null) {
                parents.add(i.parent.pom);
            }
            for (Element list : dependencyLists(pom.root())) {
                for (Element d : list.children("dependency")) {
                    if ("import".equals(d.childText("scope"))) {
                        imported.add(idx.resolve(pom, d.childText("groupId")) + ":"
                                + idx.resolve(pom, d.childText("artifactId")));
                    }
                }
            }
        }
        for (Pom pom : c.project.poms) {
            Element root = pom.root();
            Element packaging = root.child("packaging");
            if (packaging == null || !packaging.text().equals("pom") || parents.contains(pom)) {
                continue;
            }
            Element managed = root.path("dependencyManagement", "dependencies");
            boolean hasManaged = managed != null && !managed.children("dependency").isEmpty();
            Element deps = root.child("dependencies");
            boolean hasDeps = deps != null && !deps.children("dependency").isEmpty();
            if (!hasManaged || hasDeps || root.child("build") != null || root.child("profiles") != null
                    || root.child("modules") != null || root.child("subprojects") != null) {
                continue;
            }
            PomInfo i = idx.get(pom);
            boolean bomLike = i.artifactId != null && (i.artifactId.toLowerCase(Locale.ROOT).contains("bom")
                    || imported.contains(i.groupId + ":" + i.artifactId));
            if (!bomLike) {
                continue;
            }
            Editor ed = new Editor(pom.doc);
            ed.setTrimmedText(packaging, "bom");
            c.report.change(pom.rel, "bom-packaging", "packaging pom -> bom (" + i.artifactId
                    + " only manages dependencies)");
            pom.update(ed.apply(), "bom-packaging");
        }
    }

    // ---------------------------------------------------------------- repository-https

    // S11a: RepositoryHttpsUpgradeStrategy well-known mappings
    static final Map<String, String> HTTPS_URLS = Map.of(
            "http://repository.apache.org/snapshots", "https://repository.apache.org/snapshots",
            "http://repository.apache.org/releases", "https://repository.apache.org/releases",
            "http://repo1.maven.org/maven2", "https://repo.maven.apache.org/maven2",
            "http://repo.maven.apache.org/maven2", "https://repo.maven.apache.org/maven2",
            "http://central.maven.org/maven2", "https://repo.maven.apache.org/maven2");

    static void ruleRepositoryHttps(Ctx c) {
        for (Pom pom : c.project.poms) {
            Editor ed = new Editor(pom.doc);
            for (Element repo : repositories(pom.root())) {
                Element url = repo.child("url");
                if (url == null || !url.text().startsWith("http://")) {
                    continue;
                }
                String u = url.text();
                String key = u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
                String id = Objects.requireNonNullElse(repo.childText("id"), "(no id)");
                String neu = HTTPS_URLS.get(key);
                if (neu != null) {
                    ed.setTrimmedText(url, neu);
                    c.report.change(pom.rel, "repository-https", "repository " + id + ": " + u + " -> " + neu);
                } else {
                    c.report.warn(pom.rel, "repository-https", "repository " + id + " uses " + u
                            + "; HTTP repositories are blocked unless mirrored in settings.xml - switch to HTTPS if"
                            + " the server supports it");
                }
            }
            pom.update(ed.apply(), "repository-https");
        }
    }

    static List<Element> repositories(Element project) {
        List<Element> r = new ArrayList<>();
        for (Element base : bases(project)) {
            Element repos = base.child("repositories");
            if (repos != null) {
                r.addAll(repos.children("repository"));
            }
            Element prepos = base.child("pluginRepositories");
            if (prepos != null) {
                r.addAll(prepos.children("pluginRepository"));
            }
            Element dm = base.child("distributionManagement");
            if (dm != null) {
                addIfNotNull(r, dm.child("repository"));
                addIfNotNull(r, dm.child("snapshotRepository"));
            }
        }
        return r;
    }

    // ---------------------------------------------------------------- root-marker

    static void ruleRootMarker(Ctx c) {
        if (c.project.mvnDirExisted) {
            return;
        }
        Pom root = c.project.rootPom();
        if ("true".equals(root.root().attr("root"))) {
            return;
        }
        Editor ed = new Editor(root.doc);
        ed.setAttr(root.root(), "root", "true");
        c.report.change(root.rel, "root-marker", "added root=\"true\" to <project> (no .mvn directory marks the"
                + " project root)");
        root.update(ed.apply(), "root-marker");
    }

    // ---------------------------------------------------------------- maven-config

    static final Set<String> REMOVED_OPTIONS = Set.of("-cpu", "--check-plugin-updates", "-npu", "--no-plugin-updates",
            "-up", "--update-plugins", "-npr", "--no-plugin-registry", "-llr", "--legacy-local-repository");
    static final Map<String, String> RENAMED_OPTIONS = Map.of("-gs", "-is", "--global-settings", "--install-settings",
            "-gt", "-it", "--global-toolchains", "--install-toolchains");
    static final Set<String> ENCRYPT_OPTIONS = Set.of("-emp", "--encrypt-master-password", "-ep", "--encrypt-password");

    static void ruleMavenConfig(Ctx c) {
        ProjectFile f = c.project.file(".mvn/maven.config");
        if (f.text == null) {
            return;
        }
        String nl = f.text.contains("\r\n") ? "\r\n" : "\n";
        List<String> lines = new ArrayList<>(Arrays.asList(f.text.split("\\r?\\n", -1)));
        List<String> out = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            String t = line.trim();
            String opt = t.contains("=") ? t.substring(0, t.indexOf('=')) : t;
            if (REMOVED_OPTIONS.contains(t)) {
                c.report.change(".mvn/maven.config", "maven-config", "removed option " + t
                        + " (no longer exists in Maven 4)");
                continue;
            }
            if (ENCRYPT_OPTIONS.contains(opt)) {
                c.report.change(".mvn/maven.config", "maven-config", "removed option " + opt
                        + " (password encryption moved to the mvnenc tool)");
                c.report.warn(".mvn/maven.config", "maven-config", "encrypt passwords with `mvnenc` in Maven 4"
                        + " (see guide-encryption-4)");
                if (opt.equals(t) && i + 1 < lines.size()) {
                    i++;
                }
                continue;
            }
            if (RENAMED_OPTIONS.containsKey(opt)) {
                String neu = RENAMED_OPTIONS.get(opt);
                int at = line.indexOf(opt);
                out.add(line.substring(0, at) + neu + line.substring(at + opt.length()));
                c.report.change(".mvn/maven.config", "maven-config", "option " + opt + " -> " + neu
                        + " (deprecated for removal in Maven 4)");
                continue;
            }
            out.add(line);
        }
        f.text = String.join(nl, out);
    }

    // ---------------------------------------------------------------- maven-wrapper

    static final Pattern DISTRIBUTION_URL = Pattern.compile(
            "(apache-maven/)([^/\\s]+)(/apache-maven-)([^/\\s]+?)(-bin\\.(?:zip|tar\\.gz))");

    static void ruleMavenWrapper(Ctx c) {
        // root first, then every reactor subproject with its own wrapper (built on its own, e.g. per module in CI)
        Set<String> rels = new LinkedHashSet<>();
        rels.add(".mvn/wrapper/maven-wrapper.properties");
        for (Pom p : c.project.poms) {
            String dir = p.rel.contains("/") ? p.rel.substring(0, p.rel.lastIndexOf('/') + 1) : "";
            if (p.inReactor && !dir.startsWith("../")) {
                rels.add(dir + ".mvn/wrapper/maven-wrapper.properties");
            }
        }
        for (String rel : rels) {
            migrateWrapperProperties(c, rel);
        }
    }

    static void migrateWrapperProperties(Ctx c, String rel) {
        ProjectFile f = c.project.file(rel);
        if (f.text == null) {
            return;
        }
        String nl = f.text.contains("\r\n") ? "\r\n" : "\n";
        List<String> out = new ArrayList<>();
        boolean urlChanged = false;
        List<String> lines = Arrays.asList(f.text.split("\\r?\\n", -1));
        for (String line : lines) {
            if (line.trim().startsWith("distributionUrl")) {
                Matcher m = DISTRIBUTION_URL.matcher(line);
                if (m.find() && !m.group(2).equals(c.opts.mavenVersion)) {
                    String neu = m.replaceFirst("$1" + Matcher.quoteReplacement(c.opts.mavenVersion) + "$3"
                            + Matcher.quoteReplacement(c.opts.mavenVersion) + "$5");
                    out.add(neu);
                    urlChanged = true;
                    c.report.change(rel, "maven-wrapper", "distributionUrl Maven " + m.group(2) + " -> "
                            + c.opts.mavenVersion);
                    continue;
                }
            }
            out.add(line);
        }
        if (urlChanged) {
            List<String> filtered = new ArrayList<>();
            for (String line : out) {
                if (line.trim().startsWith("distributionSha256Sum")) {
                    c.report.change(rel, "maven-wrapper", "removed distributionSha256Sum (it belonged to the old"
                            + " distribution)");
                    c.report.warn(rel, "maven-wrapper", "add distributionSha256Sum for apache-maven-"
                            + c.opts.mavenVersion + "-bin.zip again if you verify wrapper downloads");
                    continue;
                }
                filtered.add(line);
            }
            out = filtered;
        }
        for (String line : lines) {
            String t = line.trim();
            if (t.startsWith("wrapperVersion=")) {
                String wv = t.substring("wrapperVersion=".length()).trim();
                if (Versions.compare(wv, "3.3.0") < 0) {
                    c.report.info(rel, "maven-wrapper", "wrapper scripts are version " + wv
                            + "; consider `mvn wrapper:wrapper` to update them");
                }
            }
        }
        f.text = String.join(nl, out);
    }

    // ---------------------------------------------------------------- nohttp-allowlist

    static final String NOHTTP_PATTERN = "^http://maven\\.apache\\.org/POM/4\\.1\\.0.*";
    static final Set<String> NOHTTP_CHECKS =
            Set.of("io.spring.nohttp.checkstyle.check.NoHttpCheck", "NoHttpCheck", "NoHttp");
    static final Set<String> NOHTTP_ALLOWLISTS =
            Set.of("allowlist", "allowlistFileName", "whitelist", "whitelistFileName");

    /** nohttp only allowlists the 4.0.0 POM namespace; add the 4.1.0 one to project nohttp configurations (S21). */
    static void ruleNoHttpAllowlist(Ctx c) {
        boolean any410 = false;
        for (Pom pom : c.project.poms) {
            String mv = pom.root().childText("modelVersion");
            any410 |= mv != null ? MODEL_VERSION.equals(mv) : NS_410.equals(pom.root().attr("xmlns"));
        }
        if (!any410) {
            return;
        }
        Index idx = c.index();
        Set<Path> done = new HashSet<>();
        for (Pom pom : c.project.poms) {
            for (Element plugin : plugins(pom.root(), false)) {
                if (!pluginKey(plugin).equals("org.apache.maven.plugins:maven-checkstyle-plugin")
                        || !usesNoHttp(plugin)) {
                    continue;
                }
                for (Element conf : configurations(plugin)) {
                    String location = conf.childText("configLocation");
                    if (location != null) {
                        allowNoHttp(c, pom, idx.resolve(pom, withoutBasedir(location.trim())), done);
                    }
                }
            }
        }
    }

    static boolean usesNoHttp(Element plugin) {
        Element deps = plugin.child("dependencies");
        if (deps != null) {
            for (Element d : deps.children("dependency")) {
                if ("io.spring.nohttp".equals(d.childText("groupId"))
                        && "nohttp-checkstyle".equals(d.childText("artifactId"))) {
                    return true;
                }
            }
        }
        return false;
    }

    static String withoutBasedir(String location) {
        for (String prefix : List.of("${project.basedir}/", "${basedir}/")) {
            if (location.startsWith(prefix)) {
                return location.substring(prefix.length());
            }
        }
        return location;
    }

    static String noHttpHint() {
        return "allow the 4.1.0 POM namespace with <property name=\"allowlist\" value=\"" + NOHTTP_PATTERN
                + "\"/> in NoHttpCheck, or the build fails on http://maven.apache.org/POM/4.1.0";
    }

    static void allowNoHttp(Ctx c, Pom pom, String location, Set<Path> done) {
        Path path = null;
        if (!location.isEmpty() && !location.contains("${") && !location.contains(":")) {
            try {
                Path p = pom.dir().resolve(location).normalize();
                path = !Path.of(location).isAbsolute() && p.startsWith(c.project.root) ? p : null;
            } catch (java.nio.file.InvalidPathException e) { // e.g. characters Windows does not allow
                path = null;
            }
        }
        if (path == null) {
            c.report.warn(pom.rel, "nohttp-allowlist", "nohttp configuration '" + location
                    + "' is not a file in the project; " + noHttpHint());
            return;
        }
        if (!done.add(path)) {
            return;
        }
        String rel = c.project.root.relativize(path).toString().replace('\\', '/');
        XmlDoc doc = null;
        if (Files.isRegularFile(path) && isUtf8File(path)) {
            try {
                doc = Xml.parse(c.project.file(rel).text);
            } catch (XmlException e) {
                doc = null;
            }
        }
        if (doc == null) {
            c.report.warn(pom.rel, "nohttp-allowlist", "cannot read nohttp configuration " + rel + "; "
                    + noHttpHint());
            return;
        }
        Editor ed = new Editor(doc);
        doc.root.walk(module -> {
            String check = Objects.requireNonNullElse(module.attr("name"), "");
            if (!module.name.equals("module") || !NOHTTP_CHECKS.contains(check)) {
                return;
            }
            for (Element p : module.children("property")) {
                String name = Objects.requireNonNullElse(p.attr("name"), "");
                if (NOHTTP_ALLOWLISTS.contains(name)) {
                    String value = Objects.requireNonNullElse(p.attr("value"), "");
                    if (!value.contains("POM/4\\.1\\.0") && !value.contains("POM/4.1.0")) {
                        c.report.warn(rel, "nohttp-allowlist", "NoHttpCheck already has an " + name + " property; "
                                + noHttpHint());
                    }
                    return;
                }
            }
            ed.append(module, "<property name=\"allowlist\" value=\"" + NOHTTP_PATTERN + "\"/>");
            c.report.change(rel, "nohttp-allowlist", "added allowlist " + NOHTTP_PATTERN
                    + " to NoHttpCheck (nohttp only allows the 4.0.0 POM namespace by default)");
        });
        String neu = ed.apply();
        if (!neu.equals(doc.text)) {
            c.project.file(rel).text = neu;
        }
    }

    static boolean isUtf8File(Path path) {
        try {
            StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(Files.readAllBytes(path)));
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    // ---------------------------------------------------------------- checks (report only)

    static void checkExtensions(Ctx c) {
        ProjectFile f = c.project.file(".mvn/extensions.xml");
        if (f.text != null) {
            try {
                XmlDoc d = Xml.parse(f.text);
                for (Element ext : d.root.children("extension")) {
                    c.report.info(".mvn/extensions.xml", "check-extensions", "core extension "
                            + ext.childText("groupId") + ":" + ext.childText("artifactId") + ":"
                            + ext.childText("version") + " - verify that this version supports Maven 4");
                }
            } catch (XmlException e) {
                c.report.warn(".mvn/extensions.xml", "check-extensions", "cannot parse: " + e.getMessage());
            }
        }
        for (Pom pom : c.project.poms) {
            Element exts = pom.root().path("build", "extensions");
            if (exts != null) {
                for (Element ext : exts.children("extension")) {
                    c.report.info(pom.rel, "check-extensions", "build extension " + ext.childText("groupId") + ":"
                            + ext.childText("artifactId") + " - verify that its version supports Maven 4");
                }
            }
        }
    }

    static final Pattern ENCRYPTED = Pattern.compile("<(password|passphrase)>\\s*\\{[A-Za-z0-9+/=]{8,}}\\s*</");
    static final Set<String> SKIP_DIRS = Set.of(".git", "target", "node_modules", ".idea", ".svn");

    static void checkEncryptedPasswords(Ctx c) {
        try (Stream<Path> files = Files.walk(c.project.root, 6)) {
            List<Path> candidates = files.filter(p -> {
                for (Path part : c.project.root.relativize(p)) {
                    if (SKIP_DIRS.contains(part.toString())) {
                        return false;
                    }
                }
                String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
                return n.endsWith(".xml") && n.contains("settings") && Files.isRegularFile(p);
            }).sorted().toList();
            for (Path p : candidates) {
                String text = Files.readString(p, StandardCharsets.UTF_8);
                if (ENCRYPTED.matcher(text).find()) {
                    c.report.warn(c.project.rel(p), "check-encrypted-passwords", "contains Maven 3 encrypted"
                            + " passwords; Maven 4 uses new encryption (settings-security4.xml) - re-encrypt them with"
                            + " `mvnenc`");
                }
            }
        } catch (IOException | RuntimeException e) {
            c.report.info(".", "check-encrypted-passwords", "could not scan for settings files: " + e.getMessage());
        }
    }

    static void checkReactorBomImports(Ctx c) {
        Index idx = c.index();
        for (Pom pom : c.project.poms) {
            for (Element list : dependencyLists(pom.root())) {
                if (!list.parent.name.equals("dependencyManagement")) {
                    continue;
                }
                for (Element d : list.children("dependency")) {
                    if (!"import".equals(d.childText("scope"))) {
                        continue;
                    }
                    String ga = idx.resolve(pom, d.childText("groupId")) + ":"
                            + idx.resolve(pom, d.childText("artifactId"));
                    if (idx.reactorByGa.containsKey(ga)) {
                        c.report.warn(pom.rel, "check-reactor-bom-import", "imports BOM " + ga + " from the same"
                                + " reactor; Maven 4 warns and later versions will fail - manage these dependencies in"
                                + " a parent instead");
                    }
                }
            }
        }
    }

    static void checkJdkProfiles(Ctx c) {
        for (Pom pom : c.project.poms) {
            Element profiles = pom.root().child("profiles");
            if (profiles != null) {
                checkJdkProfiles(c, pom, profiles);
            }
        }
    }

    static void checkJdkProfiles(Ctx c, Pom pom, Element profiles) {
        for (Element p : profiles.children("profile")) {
            String jdk = p.path("activation", "jdk") == null ? null : p.path("activation", "jdk").text();
            if (jdk == null || jdk.isEmpty() || jdk.startsWith("!")) {
                continue;
            }
            boolean canMatch = false;
            Range r = jdk.startsWith("[") || jdk.startsWith("(") ? Range.parse(jdk) : null;
            for (int v = 17; v <= 40 && !canMatch; v++) {
                canMatch = r != null ? r.contains(v + ".0.1") : (v + ".0.1").startsWith(jdk);
            }
            if (!canMatch && (r != null || !jdk.contains("$"))) {
                c.report.info(pom.rel, "check-jdk-profiles", "profile '" + p.childText("id") + "' (activation jdk "
                        + jdk + ") can never activate: Maven 4 runs on Java 17+");
            }
        }
    }

    static void checkLegacyLayouts(Ctx c) {
        for (Pom pom : c.project.poms) {
            for (Element repo : repositories(pom.root())) {
                if ("legacy".equals(repo.childText("layout"))) {
                    c.report.warn(pom.rel, "check-legacy-layout", "repository " + repo.childText("id")
                            + " uses the Maven 1 'legacy' layout, which is not supported");
                }
            }
        }
    }

    static final Set<String> DEFAULT_NON_FILTERED = Set.of("jpg", "jpeg", "gif", "bmp", "png");

    static void checkFilteredResources(Ctx c) {
        Index idx = c.index();
        for (Pom pom : c.project.poms) {
            checkFilteredResources(c, idx, pom);
        }
    }

    static void checkFilteredResources(Ctx c, Index idx, Pom pom) {
        String enc = idx.resolve(pom, idx.property(pom, "project.build.sourceEncoding"));
        if (enc != null && !enc.equalsIgnoreCase("UTF-8") && !enc.contains("${")) {
            return;
        }
        Set<String> nonFiltered = new HashSet<>(DEFAULT_NON_FILTERED);
        for (PomInfo i = idx.get(pom); i != null; i = i.parent) {
            for (Element plugin : plugins(i.pom.root(), false)) {
                plugin.walk(e -> {
                    if (e.name.equals("nonFilteredFileExtension")) {
                        nonFiltered.add(e.text().toLowerCase(Locale.ROOT));
                    }
                });
            }
        }
        for (Element base : bases(pom.root())) {
            Element build = base.child("build");
            if (build == null) {
                continue;
            }
            List<Element> resources = new ArrayList<>();
            for (String[] pair : new String[][] {{"resources", "resource"}, {"testResources", "testResource"}}) {
                Element list = build.child(pair[0]);
                if (list != null) {
                    resources.addAll(list.children(pair[1]));
                }
            }
            for (Element res : resources) {
                if (!"true".equals(res.childText("filtering")) || res.childText("directory") == null) {
                    continue;
                }
                String dirText = res.childText("directory").replace("${project.basedir}/", "").replace("${basedir}/", "");
                if (dirText.contains("${")) {
                    continue;
                }
                Path dir = pom.dir().resolve(dirText).normalize();
                List<String> bad = nonUtf8Files(dir, nonFiltered);
                if (!bad.isEmpty()) {
                    c.report.warn(pom.rel, "check-filtered-resources", "filtered resource directory " + dirText
                            + " contains files that"
                            + " are not valid UTF-8 (" + String.join(", ", bad) + "); Maven 4 filters as UTF-8 - exclude"
                            + " them from filtering or list their extensions in nonFilteredFileExtensions");
                }
            }
        }
    }

    static List<String> nonUtf8Files(Path dir, Set<String> nonFiltered) {
        List<String> bad = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return bad;
        }
        try (Stream<Path> files = Files.walk(dir, 20)) {
            for (Path p : files.filter(Files::isRegularFile).sorted().limit(5000).toList()) {
                String name = p.getFileName().toString();
                int dot = name.lastIndexOf('.');
                String ext = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
                if (nonFiltered.contains(ext)) {
                    continue;
                }
                byte[] bytes = Files.readAllBytes(p);
                try {
                    StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes));
                } catch (CharacterCodingException e) {
                    bad.add(dir.relativize(p).toString().replace('\\', '/'));
                    if (bad.size() >= 5) {
                        break;
                    }
                }
            }
        } catch (IOException e) {
            return bad;
        }
        return bad;
    }

    static void checkUnresolvedParent(Ctx c) {
        Index idx = c.index();
        for (Pom pom : c.project.poms) {
            Element parent = pom.root().child("parent");
            if (parent != null && parent.childText("artifactId") == null && idx.get(pom).parent == null) {
                c.report.warn(pom.rel, "check-unresolved-parent", "<parent> has no coordinates but its relativePath"
                        + " does not lead to a project POM; Maven cannot infer the parent");
            }
        }
    }
}
