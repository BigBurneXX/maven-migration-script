# Architecture (Phase 2, `v2/`)

The tool is a small, generic engine plus one self-contained class per migration rule. The engine never knows what a
rule does; a rule never touches the disk. This document explains the design, the data flow and how to add, change
or remove a rule.

## Design goals and how they are met

| Goal | Mechanism |
|------|-----------|
| Change a rule by reading one file and editing one place | Each rule is one class in `maven4migrate.rules` containing its metadata, its data tables and its logic. The only other place that mentions a rule is the list in `engine/RuleRegistry.java`. |
| Formatting and comments of POMs survive | `xml.XmlParser` records the exact character offsets of every node; `xml.XmlEditor` expresses all changes as text splices on the original text. Nothing is ever re-serialised. |
| Rules are testable without a file system | Rules receive an immutable `project.ProjectSnapshot`; other files are read through the `project.FileSystemView` interface (in tests: `testing.InMemoryFiles`). |
| I/O at the edges | Only `io.DiskFileSystem` (read) and `io.ProjectWriter` (verify + write) touch the disk; `Main` wires them. |
| Safe | Everything is computed first, verified (own parser + JDK SAX + charset check), and only then written; files are written atomically and never outside the project directory; any problem aborts before the first write. |
| Idempotent | Every rule checks the current state ("already 4.1.0", "already locked", ...). The fixture tests run every migration twice and require the second run to change nothing. |
| Machine-readable output | `output.JsonReport` with a fixed schema (below). |

## Packages

```
maven4migrate
  Main                 entry point; the overview comment at the top of Main.java summarises this document
  cli/                 CommandLine (parsing, usage text built from rule metadata), Command, UsageException
  settings/            Settings (immutable user choices), OutputFormat
  xml/                 XmlParser, XmlDocument, XmlElement/XmlText/XmlComment/XmlOther, XmlEditor, XmlEscaping,
                       WellFormedness (JDK SAX double check)
  project/             ProjectSnapshot, PomFile, TextEncoding, FileSystemView, ProjectReader (discovery),
                       PomIndex + PomInfo (coordinates, inheritance, property resolution), Poms (navigation),
                       ProjectPaths
  engine/              Rule, RuleStep, RuleInfo, RuleKind, RulePlan, Engine, RuleRegistry
  rules/               one class per rule (…Rule) or report-only check (…Check)
  rules/support/       helpers shared by several rules: PomEditors, PomEdits, Maven4Defaults, Expressions
  report/              Change, Finding, Severity, Report (pure data)
  output/              TextReport, JsonReport, Json, RunContext
  io/                  DiskFileSystem, ProjectWriter
  util/                Nullable (for NullAway), MigrationException
```

Package dependencies point one way: `xml`, `version`, `report`, `settings` are leaves; `project` uses `xml` and
`report`; `engine` uses `project`, `report`, `settings`; `rules` use `engine`, `project`, `xml`, `version`;
`output` and `io` use the rest; only `Main` sees everything.

## Data flow

```
args ──CommandLine──> Settings
                         │
disk ──DiskFileSystem──> ProjectReader ──> ProjectSnapshot S0 (+ discovery findings)
                                                │
             for rule in RuleRegistry.RULES (if enabled):
                 plan = rule.detect(S, settings)          pure: returns new texts + log entries
                 S    = Engine.apply(S, plan)              re-parses changed POMs
                 report += plan.changes / plan.findings
                 while plan.next != null: plan = plan.next.detect(S, settings) ...
                                                │
                                         ProjectSnapshot Sn, Report
                                                │
                    ProjectWriter.verify(S0, Sn) ── fails? → exit 2, nothing written
                    ProjectWriter.write(S0, Sn)     (skipped with --dry-run)
                    TextReport / JsonReport → stdout
```

Key types:

* **`ProjectSnapshot`** - all POMs (parsed `PomFile`s, root first, in discovery order), the content of non-POM text
  files that rules read or changed (`.mvn/maven.config`, wrapper properties, ...), a read-only `FileSystemView`,
  and whether `.mvn/` existed. Immutable; `withPomText`/`withTextFile` return a new snapshot. `index()` gives the
  `PomIndex` for that snapshot.
* **`PomIndex` / `PomInfo`** - coordinates with inheritance, the in-project parent (found via `relativePath` like
  Maven does), reactor lookup by `groupId:artifactId`, and `resolve(pom, "${...}")` with Maven's precedence (user
  properties from `.mvn/` first, then the POM and its in-project ancestors).
* **`Rule`** - `RuleInfo info()` plus `RulePlan detect(ProjectSnapshot, Settings)` (inherited from `RuleStep`).
  *detect* is pure: it inspects the snapshot and returns a plan. *apply* is generic and done by `Engine.apply`.
* **`RuleInfo`** - id, kind (`REQUIRED` cannot be disabled; `OPTIONAL` can), one-line description, rationale,
  source references (S-numbers from SOURCES.md), an optional opt-out flag and optional rule dependencies. This is
  what `--list-rules`, the usage text and the JSON `rules` array show.
* **`RulePlan`** - new POM texts, new text file contents (empty = delete), changes, findings and an optional
  follow-up `RuleStep`. A rule that needs to see the result of its own first pass (e.g. `JavaReleaseRule`:
  raise → convert → re-point references → add missing) returns `plan.then(nextStep)`.
* **`XmlEditor`** - the only way to change text: `setTrimmedText`, `rename`, `remove` (whole lines, no double blank
  lines left), `append`/`insertBefore` (fragments with `\n` and one `\t` per level, rendered in the document's own
  indentation and line separator), `setAttribute`, `removeAttribute`, `replace`. Overlapping edits throw.

## How to add a rule (worked example)

Example: Maven only uses `<prerequisites>` for `maven-plugin` projects and recommends the enforcer plugin for
everything else. We add an optional rule that removes `<prerequisites>` from other projects.

**1. Create `v2/src/main/java/maven4migrate/rules/PrerequisitesRule.java`:**

```java
package maven4migrate.rules;

import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.PomFile;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;
import maven4migrate.xml.XmlEditor;

/**
 * Removes {@code <prerequisites>} from POMs that are not Maven plugins.
 *
 * <p>Why: prerequisites are only meaningful for maven-plugin projects; Maven 3 warned about other uses (Sxx).
 * Edge cases: plugin projects keep them; nothing else is touched.
 */
public final class PrerequisitesRule implements Rule {

    private static final RuleInfo INFO = RuleInfo.optional(
                    "prerequisites",
                    "Remove <prerequisites> from projects that are not Maven plugins",
                    "Only maven-plugin projects use prerequisites; use the enforcer plugin instead",
                    "Sxx")
            .withOptOutFlag("--keep-prerequisites");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        for (PomFile pom : project.poms()) {
            String packaging = project.index().info(pom).packaging();
            pom.root().child("prerequisites").filter(p -> !packaging.equals("maven-plugin")).ifPresent(p -> {
                XmlEditor editor = new XmlEditor(pom.document());
                editor.remove(p);
                plan.pomText(pom, editor.apply());
                plan.change(pom.display(), "removed <prerequisites> (only used by maven-plugin projects)");
            });
        }
        return plan.build();
    }
}
```

**2. Register it** in `engine/RuleRegistry.java`: add `new PrerequisitesRule(),` to `RULES` at a sensible
position (here: after `DeprecatedElementsRule`, see the ordering constraints in the class comment).

**3. Add a source** to SOURCES.md (replace `Sxx`). `RuleRegistryTest` fails if the source field does not contain an
S-number.

**4. Write the unit test** `v2/src/test/java/maven4migrate/rules/PrerequisitesRuleTest.java`:

```java
class PrerequisitesRuleTest {
    @Test
    void removesPrerequisitesFromJarProjects() {
        Outcome result = TestProject.create()
                .file("pom.xml", "<project>\n  <prerequisites><maven>3.0</maven></prerequisites>\n</project>\n")
                .run(new PrerequisitesRule());
        assertEquals("<project>\n</project>\n", result.text("pom.xml"));
    }
}
```

**5. Update the fixtures** if the rule changes them: `java tests/RunFixtures.java --script migrate_v2.java --update`,
then review `git diff tests/fixtures` (the golden files are the specification), then run `mvn -f v2 verify`.

Nothing else changes: the CLI flag, `--list-rules`, `--disable prerequisites` and the JSON `rules` entry come from
`RuleInfo`.

## How to change a rule

1. Open the rule's class (its id maps to the class name: `parent-inference` → `ParentInferenceRule`). Data tables
   such as plugin minimum versions live in the same file (`PluginUpgradesRule.MINIMUM_VERSIONS`); facts used by
   several rules live in `rules/support/Maven4Defaults.java`.
2. Change it; keep `RuleInfo` (rationale, source) truthful.
3. Adjust its unit test, run `mvn -f v2 verify`, regenerate and review the fixture goldens as above.

## How to remove a rule

Delete the class and its test, remove the line from `RuleRegistry.RULES`, regenerate and review the goldens. If
other rules declare `requiring("<id>")`, `RuleRegistryTest` tells you.

## Phase 1 and Phase 2

`migrate_v1.java` is the Phase 1 implementation in one file. It was kept as delivered and has the same behaviour,
proven by `java tests/RunFixtures.java --script migrate_v1.java --compare-with migrate_v2.java` (identical trees
and logs on all fixtures, on JDK 17 and 25). **New work goes into v2**; if v1 is not changed accordingly, the
compare run will show the difference.

## JSON output (`--format json`)

Stable schema (field order fixed; new fields would only be appended; `"changes"`/`"findings"` keep execution
order):

```json
{
  "tool": "maven4-migrate",
  "toolVersion": "2.0.0",
  "projectDir": "C:\\path\\to\\project",
  "dryRun": false,
  "mavenVersion": "4.0.0-rc-7",
  "modelVersion": "4.1.0",
  "javaVersion": 21,
  "rules": [
    {"id": "model-version", "required": true, "enabled": true, "description": "...", "rationale": "...",
     "source": "S4, S5, S6, S11a (ModelUpgradeStrategy)"}
  ],
  "changes": [
    {"file": "core/pom.xml", "rule": "parent-inference", "message": "reduced <parent> g:p to <parent/> (...)"}
  ],
  "findings": [
    {"file": "pom.xml", "rule": "check-jdk-profiles", "severity": "info", "message": "..."}
  ],
  "summary": {"filesChanged": 4, "changes": 32, "warnings": 0, "infos": 1}
}
```

* `file` is relative to the project directory with `/` separators (`.` = the project as a whole).
* `rule` is a rule id from `rules`, or `discovery` for problems found while reading the project.
* `severity` is `warning` (needs manual work) or `info` (behaviour change or something to check).
* JSON is always UTF-8; the text format uses the platform charset.
