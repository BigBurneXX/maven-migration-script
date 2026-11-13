# Architecture of migrate.java

This document explains how the script is built and how to add, change or remove a migration rule.
Read the overview comment at the top of `migrate.java` first; it has the same map in short form.

## Design in one paragraph

The script is a small generic **engine** plus one self-contained **rule** per migration step.
The engine knows nothing about Maven. A rule is a class with an id, a description, a rationale,
source references, a `detect` method and an `apply` method; it is pure and never touches the file
system. All rules are listed in one **registry**. Rules do not rewrite XML: they return **text
edits** against a lossless syntax tree, so everything outside an edit stays byte-identical.

## Sections of the file

`migrate.java` has one top-level class, `Migrate`, that only serves as a namespace. The nested
types are grouped in numbered sections, in this order:

| # | Section | Main types | Pure? |
|---|---|---|---|
| 1 | Target constants | `TARGET_MAVEN_VERSION`, default plugin versions, checksums | yes |
| 2 | Entry point and command line | `main`, `Cli`, `Options`, `Application`, `ExitCode` | `Application` orchestrates I/O |
| 3 | Text and XML | `TextFile`, `Edit`, `NewFile`, `XmlDocument`, `Element`, `XmlFile`, `Snippet` | yes |
| 4 | Project model | `Pom`, `Project`, `ParentLink`, `Surroundings`, `ProjectPaths` | yes |
| 5 | Rule API and engine | `Rule`, `PomRule`, `RuleInfo`, `Finding`, `Engine`, `MigrationResult` | yes |
| 6 | Shared Maven knowledge | `Versions`, `VersionRequirement`, `PluginFixes`, `Plugins`, `JavaRequirement` | yes |
| 7 | Rules | one class per rule, plus the helper class `Poms` | yes |
| 8 | Rule registry | `RuleRegistry` | yes |
| 9 | Verification | `Verifier`, `EffectivePoms`, `Difference`, `VerifyResult` | `Verifier` runs Maven |
| 10 | Reporting | `Report`, `Reports`, `UnifiedDiff`, `Json` | yes |
| 11 | Disk and process I/O | `DiskProjectLoader`, `DiskSurroundings`, `DiskWriter`, `GitGuard`, `DiskProcessRunner` | no, by design |

Only section 11 (and the orchestration in `Application` and `Verifier`) reads or writes files or
starts processes.

## Data flow

```
          DiskProjectLoader                Engine + RuleRegistry              Reports
 disk  ───────────────────►  Project  ───────────────────────────►  MigrationResult  ───────►  text / JSON
                            (immutable)        (pure)                 before, after,
                                                                      changes, followUps,
                                                                      java requirement
                                                                            │
                                                                            ▼  DiskWriter (skipped for --dry-run)
                                                                          disk
```

1. **Load.** `DiskProjectLoader` walks the project directory once. It collects every `pom.xml`,
   the known files below `.mvn/`, and the read-only context files (CI workflows, Dockerfiles).
   It decides which POMs belong to the build, decodes the editable files into `TextFile`s (strict,
   lossless), and creates the `Project`.
2. **Migrate.** `Engine.run(project, rules)` returns a `MigrationResult`. No I/O happens here.
3. **Verify (optional).** `Verifier` runs Maven 3, lets the application write, runs Maven 4, and
   classifies the differences.
4. **Write.** `DiskWriter` writes every file whose text changed, through temporary files.
5. **Report.** `Reports.text` or `Reports.json` render the result.

## The building blocks

### Text edits instead of XML serialisation

`XmlDocument.parse` builds a tree of `Element`, `Text`, `Comment` and `Markup` nodes. Every node
knows the offsets `[start, end)` it covers in the source text; an `Element` also knows where its
start tag ends and its end tag begins, and each `Attribute` knows where its value sits. The tree is
never written back. Instead, `XmlFile` offers factory methods that return `Edit`s:

| Method | Edit it produces |
|---|---|
| `setText(element, value)` | replaces the element content |
| `rename(element, name)` | replaces the name in the start and end tag |
| `remove(element)` | removes the element; whole lines if it is alone on them |
| `setAttribute` / `removeAttribute` | changes one attribute |
| `appendChild`, `appendChildren`, `insertAfter`, `insertBefore`, `insertChildAfter` | inserts a `Snippet`, indented like its surroundings |
| `appendSources(parent, nodes)` | copies existing nodes verbatim |
| `replace(element, snippet)` | replaces an element |

A `Snippet` is a tiny description of new XML (`Snippet.node("plugin", Snippet.leaf("artifactId",
"x"))`). It is rendered with the indentation unit and line separator of the document it goes into.

An `Edit` is `(file, start, end, replacement)`. `Edits.apply` applies a set of non-overlapping
edits and throws if two overlap, so a bug cannot silently corrupt a file.

### The immutable project

`Project` is a snapshot: the editable files, the parsed POMs, and a `Surroundings` object for
everything else. `project.with(changes)` returns a new snapshot. POMs whose text did not change
are reused, the others are parsed again, so node offsets are always valid for the snapshot they
came from.

`Project` answers the questions rules ask about relations between POMs:

- `parentOf(pom)` resolves the parent the way Maven 4 does (file at `relativePath`, then a project
  POM with the declared coordinates, then the local repository) and says how it was found.
- `ancestors`, `childrenOf`, `descendantsOf`, `modulesOf`, `reactorRoot`.
- `groupId`, `version`, `property`, `interpolate`, `propertyOwner`.
- `derive(key, computation)` memoises a project-wide fact for one snapshot.

`Surroundings` is the read-only view of the world outside the editable files: files outside the
project, the local repository, file extensions in a directory, context files. Rules only see this
interface. `DiskSurroundings` implements it for real runs; `NoSurroundings` is the base for tests.

### Rule, Finding, Change

```java
interface Rule {
  RuleInfo info();                                   // id, kind, title, rationale, sources
  List<Finding> detect(Project project);             // what is there
  List<Change> apply(Project project, Finding f);    // edits that fix one finding
  default boolean explains(Difference d) { ... }     // for --verify
}
```

- A `Finding` is one occurrence: file, line, message, whether it is fixable, the elements it is
  about, and string values the fix needs (`finding.with("version", "3.5.0")`).
- A finding that is **not** fixable is a manual follow-up. The same rule can return both kinds.
- `PomRule` is a convenience base class for rules that look at one POM at a time. It turns
  `detect(Project)` into `detect(project, pom, findings)` and `apply` into `fix(project, pom,
  finding)`.
- `Poms.textFinding` / `Poms.textEdit` are the shortcut for "replace this range of characters",
  used for non-XML files and for matches inside text.

### The engine

```
repeat (at most 8 passes) until a pass changes nothing:
    for each rule, in registry order:
        repeat:
            fixable = rule.detect(project) filtered to fixable findings
            if none: next rule
            for each finding: changes = rule.apply(project, finding)
                accept the changes unless they conflict with changes already accepted this round
            project = project.with(accepted)        // new snapshot, offsets are fresh
            log one entry per accepted finding
follow-ups = non-fixable findings of every rule on the final project
```

Consequences worth knowing:

- A rule never has to worry about offsets shifting: it only produces edits for the snapshot it was
  given, and findings whose edits collide with another finding are simply detected again in the
  next round.
- The result is a fixed point of the whole rule list. That is what makes a second run of the
  script report zero changes.
- A rule that keeps reporting the same fixable finding after its fix was applied violates the
  contract; the engine stops with an `IllegalStateException` that names the rule.

### Rule order

`RuleRegistry.all()` is the execution order. Three constraints matter:

1. Rules that keep a Maven 3 POM valid run before the model version is upgraded.
2. `model-version` runs before the rules that need model 4.1.0 (they check
   `pom.modelVersion()`).
3. `redundant-child-coordinates` and `dependency-version-inference` read parent coordinates, so
   they run before `parent-inference` removes them.

Because the engine repeats the list until nothing changes, a wrong order usually costs an extra
pass rather than a wrong result, but keep the constraints anyway.

## How to add a rule

One file, one place: write a class in section 7 and add one line to `RuleRegistry.all()`.

### Worked example: remove `<prerequisites>` from non-plugin projects

Suppose Maven 4 documentation said that `<prerequisites>` is ignored for everything except
`maven-plugin` projects and should be removed. (This is an example for the mechanics, not a rule
the script has.)

**Step 1. Write the class** in section 7, next to the other rules:

```java
/** Removes {@code <prerequisites>} from projects that are not Maven plugins. */
static final class PrerequisitesRule extends PomRule {
  @Override
  public RuleInfo info() {
    return RuleInfo.of(
        "prerequisites",                       // stable id: used in logs, --skip and REPORT.md
        RuleKind.CLEANUP,                      // REQUIRED, MODERNIZATION, CLEANUP or ADVISORY
        "Remove <prerequisites> from projects that are not Maven plugins",
        "Maven only evaluates <prerequisites> for maven-plugin projects; elsewhere it has no effect.",
        "https://maven.apache.org/pom.html#Prerequisites");   // every rule names its sources
  }

  @Override
  void detect(Project project, Pom pom, List<Finding> findings) {
    Optional<Element> prerequisites = pom.root().child("prerequisites");
    if (prerequisites.isPresent() && !pom.packaging().equals("maven-plugin")) {
      findings.add(Finding.fix(pom, prerequisites.get(), "Removed <prerequisites> (no effect here)"));
    }
  }

  @Override
  List<Change> fix(Project project, Pom pom, Finding finding) {
    return List.of(pom.remove(finding.element()));
  }
}
```

**Step 2. Register it** in `RuleRegistry.all()`, at the position where it should run:

```java
new FlattenPluginRule(),
new PrerequisitesRule(),      // <- the new line
```

**Step 3. Check the contract.**

- `detect` must not report the finding again after `fix` was applied. Here the element is gone,
  so it cannot.
- `fix` must return at least one change for a fixable finding, and the changes of one finding must
  not overlap each other.
- If something cannot be fixed safely, return `Finding.note(...)` instead of `Finding.fix(...)`;
  it becomes a manual follow-up.

**Step 4. Document it.** Add the rule to the tables in `REPORT.md` (performed changes and coverage
matrix) and its source to `SOURCES.md`.

**Step 5. Verify.** Run the quality gate and the tests described in `AGENTS.md`. `--list-rules`
shows the new rule automatically; the unit tests check that every rule has a unique id, a
rationale and at least one source.

Nothing else changes: not the engine, not the CLI, not the reports.

### Variations

| You need to... | Use |
|---|---|
| look at several POMs at once | implement `Rule` directly instead of extending `PomRule` (see `FlattenPluginRule`) |
| edit a file that is not XML | `project.file(path)`, `Poms.textFinding`, `Poms.textEdit` (see `MavenConfigRule`) |
| create a file | return a `NewFile` change (see `CoreExtensionsRule`) |
| pass data from `detect` to `fix` | `finding.with("key", "value")` and `finding.value("key")` |
| pass a second element | build the `Finding` with a list of elements (see `DuplicatePluginsRule`) |
| follow `${property}` to its definition | `Poms.valueSite` (see `CompilerLevelRule`) |
| read a fact outside the editable files | add a method to `Surroundings`, implement it in `DiskSurroundings` and `NoSurroundings` |
| make the rule opt-in | end `info()` with `.optIn()` (see `SubprojectsDiscoveryRule`) |
| have `--verify` accept the rule's effect | override `explains(Difference)`; be specific, see below |
| only report, never fix | return only `Finding.note(...)`; `apply` returns an empty list (see `StricterValidationRule`) |

### `explains` and `--verify`

`--verify` compares the effective POMs before and after. A difference is "expected" if Maven 4
itself explains it (`EffectivePoms.explainedByMaven`), if it is a property whose definition the
migration edited, or if a rule that actually applied returns `true` from `explains`. Keep
`explains` narrow: check the category and the key, and ideally a marker in the new value. A broad
`explains` hides real regressions.

## How to change a rule

Find the rule class by its id (the id is the first argument of `RuleInfo.of`). Everything about
the rule is in that class: the description, the rationale, the sources, detection and fix. Shared
tables live in section 6: `PluginFixes` (plugin versions) and the constants of section 1 (target
version, default plugin versions, distribution checksums). After a change, update the rationale
and sources in the class, the entry in `REPORT.md`, and re-bless the golden test results if the
output changed on purpose.

## How to remove a rule

Delete its line in `RuleRegistry.all()` and delete the class. Remove its entries from `REPORT.md`.
If other code referenced the class, the compiler tells you.

## How to move to a newer Maven release

1. Change `TARGET_MAVEN_VERSION`, `MAVEN_DEFAULT_PLUGIN_VERSIONS` (from
   `plugin-versions.properties` in the new `maven-core` jar) and `TARGET_DISTRIBUTION_SHA256`.
2. Diff the `mvnup` sources and the model validator between the two tags, and re-read the release
   notes; adjust `PluginFixes` and the rules.
3. Re-run the experiments listed in `REPORT.md` and `SOURCES.md` with the new release.
4. Update `README.md`, `REPORT.md` and `SOURCES.md`.

## Design decisions and their reasons

| Decision | Reason |
|---|---|
| Edits against source positions, no XML writer | The only way to guarantee that unchanged regions stay byte-identical. |
| Immutable `Project`, new snapshot per round | Rules cannot observe half-applied changes; the original stays available for the diff. |
| Engine runs to a fixed point | Idempotency becomes a property of the engine rather than of each rule. |
| `Surroundings` interface | Rules stay testable without a file system, and all reads outside the editable files are in one place. |
| Sources and rationale inside each rule | The knowledge travels with the code; `--list-rules` and the JSON report expose it. |
| Writer re-checks the scope | Even a faulty rule cannot write outside `pom.xml` and `.mvn/`. |
| One file | Requirement of the JDK 17 source launcher; see the language decision in `README.md`. |
