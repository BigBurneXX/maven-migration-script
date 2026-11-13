# Architecture of migrate.java

`migrate.java` is one Java source file run with the JDK source launcher. Inside it is a small, generic **engine** plus about forty self-contained **rules**. The engine knows nothing about Maven; rules know nothing about files on disk.

```
            ┌──────────────── I/O edge (section 9) ────────────────┐
 project ──►│ ProjectLoader: list files, decode text (BOM/encoding)│
 directory  │ LocalRepositoryPoms: read external parents (r/o)     │
            └──────────────┬───────────────────────────────────────┘
                           ▼
                 ProjectState (immutable snapshot, section 6)
                 ├─ files: path → FileContent(text, charset, BOM, executable)
                 ├─ paths: every file in the project
                 ├─ poms()  → PomIndex (reactor discovery, parents, properties)
                 └─ java()  → JavaRequirement (minimum build JDK)
                           │
                           ▼
        Engine.run(state, Registry.RULES)   (section 5)
        repeat until a full pass changes nothing (max 10 passes):
            for rule in RULES:
                changes = rule.apply(state)          ◄── pure function
                WriteScope.check(rule, change)       ◄── scope enforcement
                state = state.with(change); log it
        findings = every rule.detect(finalState)
                           │
                           ▼
                 MigrationResult(initial, final, log, findings)
                           │
         ┌─────────────────┼────────────────────┐
         ▼                 ▼                    ▼
   --dry-run:        ProjectWriter.write   Report → Console
   UnifiedDiff       (temp files, atomic   (text or JSON)
                     renames, rollback)    + optional Verifier
                                             (--verify, section 9/10)
```

## Sections of the file

| § | Section | Contents |
|---|---|---|
| 1 | Target | `Target.MAVEN_VERSION` and the other facts about the target release: the only place to change for another Maven version |
| 2 | Entry point | `main`, `Cli` (argument parsing), `Application` (overall flow), exit codes |
| 3 | Rule registry | `Registry.RULES`: the ordered list of all rules. **Adding a rule = one line here.** |
| 4a | Rule helpers | `PomEditor`, `EditSet`, `PerPomRule`, `ValueSite`, `PomSections`, `PluginPins`, `ExpressionRewriter` |
| 4b–4e | Rules | one class per rule, grouped: POM model, plugins/Java, `.mvn`/wrapper/CI, super-POM consequences |
| 4f | Rule data | `PluginCatalog`: minimum plugin versions, plugin Java requirements, lifecycle bindings, Maven 4 default versions |
| 5 | Engine | `Engine`, `WriteScope`, `MigrationResult`, `LoggedChange` |
| 6 | Domain | `Rule` contract, `RuleInfo`, `Category`, `Change`, `Finding`, `ProjectState`, `Pom`, `PomIndex`, `PropertyResolver`, `MavenConfig`, `JavaRequirement` |
| 7 | XML | `XmlDocument`/`XmlElement` (lossless reader with offsets), `TextEdits`, `XmlEdit`, `XmlSnippet`, `Position` |
| 8 | Support | line endings, `TextCodec`, `MavenVersion`, `VersionRange`, `JavaVersions`, `UnifiedDiff`, `Json` |
| 9 | I/O edge | `ProjectLoader`, `LocalRepositoryPoms`, `ProjectWriter`, `Processes`, `GitCheck`, `Verifier`, `EffectivePom` |
| 10 | Reporting | `Report`, `Console`, `TextReport` |
| 11 | Embedded | `WrapperScripts`: Maven Wrapper 3.3.4 `mvnw`/`mvnw.cmd`, verified by SHA-256 before use |

## Key design decisions

**Pure rules, I/O at the edges.** A rule receives an immutable `ProjectState` and returns `List<Change>` (planned new file contents) and `List<Finding>` (things it cannot fix). It never reads or writes the file system. Loading (section 9) builds the state; writing happens once at the end. Rules can therefore be tested with an in-memory `ProjectState` (see the constructor; `ExternalPoms.none()` and a lambda `FileReader` are enough).

**Fixpoint instead of ordering.** The engine applies the rules repeatedly until a pass changes nothing. A rule only has to handle the state it sees. For example, `parent-inference` only acts on model 4.1.0 POMs; it simply does nothing in the pass before `model-version-4.1.0` has run. Idempotence follows automatically: running the script on its own output is a pass without changes. A rule that keeps changing the same thing would never converge; the engine stops after 10 passes with an error naming the last changes.

**Edits, not serialization.** POMs are never parsed into a DOM and written back. `XmlDocument.parse` records the character offsets of every element and attribute in the original string; `XmlEdit` turns an operation (remove, set text, rename, set attribute, insert child) into `TextEdits` on that string. Everything outside the edited spans stays byte-identical. New elements reuse the indentation of their siblings, the document's indentation unit and line ending. The original charset and byte-order mark are restored when writing (`FileContent.encode`).

**One change per file per rule step.** A rule that edits several places in one POM collects them in a `PomEditor` (via `EditSet`), which turns them into a single `Change`. `PomEditor.claim` prevents two decisions from editing the same element. The engine rejects a rule that returns two changes for the same path in one step.

**Scope is enforced, not trusted.** `WriteScope.check` runs on every change: project POMs, `.mvn/**`, `mvnw`, `mvnw.cmd` are always allowed. Any other file requires category `ERROR_FIX` and a `preventedError`. Paths must be normalised project-relative paths, so nothing outside the project can be addressed. Detection rules can never change anything.

**Values are changed where they are defined.** `ValueSite.of` follows `${property}` to the POM (the POM itself or a local ancestor) that defines it, so a plugin version kept in a parent's `<properties>` is updated there, once.

**External parents are read, never written.** `PomIndex.externalChain` reads parent POMs that live outside the project from the local repository (read only). Plugin versions inherited from them are overridden in the project's topmost POM.

## Rule contract

```java
interface Rule {
    RuleInfo info();                                   // id, title, category, rationale, sources
    default List<Finding> detect(ProjectState state)   // manual follow-ups (on the final state)
    default List<Change>  apply(ProjectState state)    // automatic changes; [] when nothing to do
}
record RuleInfo(String id, String title, Category category, String rationale, List<String> sources)
```

- `id`: stable kebab-case identifier (used in logs, JSON, REPORT.md). Never reuse an id for a different rule.
- `category`: `REQUIRED` (Maven 4 fails or warns without it), `MODERNIZATION`, `CLEANUP`, `ERROR_FIX` (files outside POM/.mvn; must set `Change.preventing(...)`), `DETECTION` (no changes allowed).
- `rationale`: what it does and **why it is safe**.
- `sources`: URLs or source-file references (also listed in SOURCES.md).
- `apply` must return no changes when run on its own output (idempotence).
- `Change.withVerifyKeys(...)` / `PomEditor.key(...)` declare which effective-POM entries the change is expected to alter (`plugin:g:a`, `pluginManagement:g:a`, `property:name`, `managed:g:a`, `dependency:g:a:type:classifier`, `repository:id`). `--verify` uses them to classify differences as expected.

Most rules that look at one POM at a time extend `PerPomRule` and implement only `edit(state, pom, editor)`.

## How to add a rule (worked example)

Suppose a future Maven 4 release deprecates `<ciManagement><system>` and warns about it, and the fix is to remove the element. (This is invented for the example.)

**1. Write the rule class** in the matching rules section (here 4b, POM model):

```java
/** Removes the deprecated ciManagement/system element (example). */
static final class CiSystemRule extends PerPomRule {
    @Override
    public RuleInfo info() {
        return new RuleInfo(
                "ci-system",                                   // stable id
                "Remove deprecated <ciManagement><system>",   // title (shown in the log)
                Category.REQUIRED,                             // Maven 4 warns otherwise
                "Maven 4.x warns '...'; the element has had no effect since ...; removing it "
                        + "changes nothing at build time.",    // what + why safe
                List.of("https://maven.apache.org/..."));      // sources
    }

    @Override
    void edit(ProjectState state, Pom pom, PomEditor editor) {
        pom.project().child("ciManagement", "system")
                .ifPresent(e -> editor.remove(e, "removed <ciManagement><system>"));
    }
}
```

Building blocks you will typically need:
- navigation: `pom.project().child("build", "plugins")`, `pom.plugins()` (all plugin declarations incl. profiles and pluginManagement as `PluginRef`), `pom.dependencyContainers()`, `pom.modelBases()` (project + profiles);
- reactor: `state.poms()` (`all()`, `localParent`, `localAncestors`, `localTop`, `version(pom)`, `properties(pom)`, `externalChain(pom)`);
- edits: `editor.setText(element, value, detail)`, `editor.remove(element, detail)`, `XmlEdit.insertChild(editor.edits(), parent, XmlSnippet..., Position.last())`, `XmlEdit.setAttribute(...)`, `PomSections.addChildren(...)` (creates missing containers), `PomSections.removeWithEmptyContainers(...)`;
- findings: `warning(path, message)` / `note(path, message)` inside a rule;
- values defined via properties: `ValueSite.of(index, pom, element)`.

**2. Register it**: add one line to `Registry.RULES` (section 3) at the place where it reads best in the log (here in the "Maven 4 rejects or warns" group):

```java
new CiSystemRule(),
```

**3. Document it**: add a row to the coverage matrix and the change list in REPORT.md, and the source to SOURCES.md.

**4. Check it**: run the quality gates and a dry run on a project that has the element; run the script twice and confirm the second run reports `Changes (0 in 0 files)`.

The engine, the CLI, the reporting and the JSON output need no change: the rule's id, category, rationale and sources appear automatically.

## How to change a rule

Find the class by its id (search for `"ci-system"`). Change `edit`/`apply` (behaviour) or `info()` (text shown to users). Keep the id stable. If the rule's data lives in `PluginCatalog` (plugin minimum versions, Java requirements), change only the data. Update REPORT.md if the behaviour visible to users changes.

## How to remove a rule

Delete its line from `Registry.RULES` and its class. Search for its class name to make sure no other rule uses its static helpers (e.g. `ManagedReactorDependenciesRule.isBomLike` is used by `PomReviewRule`). Remove it from REPORT.md (or mark the coverage-matrix entry as "not handled").

## Supporting a new Maven release

Change `Target` (version, distribution SHA-256, required Java, wrapper version). Then re-check against the new release notes: `PluginCatalog.UPGRADES` (mvnup's list for that tag), `PluginCatalog.MAVEN4_DEFAULT_VERSIONS` and `lifecyclePlugins` (from `impl/maven-core`), `SuperPom` (super POM contents), and the Maven-4-specific findings in REPORT.md.
