# Architecture of migrate.java

`migrate.java` is one Java 17 source file (package `migrate`), started with `java migrate.java`. It consists of a
small engine plus self-contained rules held in one central registry. This document explains the design and data flow,
and how to add, change or remove a rule. Conventions for maintainers are in [../AGENTS.md](../AGENTS.md).

## 1. Design principles

1. **Everything is planned in memory, and the project is written once.** The project is loaded into an immutable
   `ProjectState`. Rules and fixes produce new states and never touch the disk. Only at the end does
   `FileWriterAtomic` write each changed file, through a temporary file plus a rename. `--dry-run` therefore shows
   exactly what would be written.
2. **Lossless text.** Files are decoded with their exact charset, BOM and line endings (`TextFiles`, `DecodedText`).
   XML is parsed by an offset-preserving parser (`XmlParser` → `XmlDocument`). It is edited by splicing text ranges
   (`XmlEditor` → `TextEdit`), so everything that is not edited stays byte-identical. New elements copy the
   indentation and line separator of their neighbours (`XmlFormatting`).
3. **Rules are pure.** A rule's `detect(state, ctx)` depends only on its arguments. `RuleContext` is read-only. The
   facts it provides, such as the effective model, available versions and the minimum build JDK, are collected before
   the rules run. This makes rules testable without Maven, and the engine idempotent.
4. **Each rule is self-contained.** A rule is one class with a `RuleInfo` (id, title, rationale, source, kind) plus
   detect and apply. The registry is the only list of rules. Rule-specific knowledge, such as version tables, lives in
   the rule or in the `Knowledge` section.
5. **Version-specific facts live in one place.** `Target` (the Maven version and everything derived from it) and
   `Knowledge` (plugin minimums, lifecycle defaults, Nisse/Nashorn versions) are the sections to edit when
   retargeting.

## 2. File layout

Search for `// SECTION:` to jump between the parts:

| Section | Contents |
|---------|----------|
| header + `Migrate`, `Options`, `OptionsParser` | entry point, command line |
| Target and knowledge tables | `Target`, `Sources`, `Knowledge`, `KnownPluginMinimum` |
| Files | `TextFiles`, `DecodedText`, `ProjectFile`, `FileScope`, `ProjectState`, `ProjectLoader`, `FileWriterAtomic` |
| Lossless XML | `XmlParser`, `XmlDocument`, `XmlElement`, `XmlAttribute`, `XmlEditor`, `TextEdit`, `XmlSnippet`, `XmlFormatting` |
| POM model helpers | `Gav`, `Pom`, `Reactor`, `Expressions`, `MavenVersion` (Maven's version ordering) |
| Rule API | `RuleInfo`, `RuleKind`, `Finding`, `FileChange`, `MigrationRule`, `FixRule`, `FixCandidate`, `Problem`, `MigrationEngine` |
| Rule helpers | `PomRules.eachPom`, `PomEditStep`, `VersionLocation`, `PluginEdits`, `MultiPomEdit` |
| RULES – … (four sections) | one class per rule |
| Rule registry | `RuleRegistry.migrationRules()`, `RuleRegistry.fixRules()` |
| Effective model | `EffectiveModel`, `EffectiveProject` (parsed from `help:effective-pom`) |
| Environment | `JdkFinder`, `MavenSettings` (read only), `RepositoryClient` (`maven-metadata.xml`), `GitStatus` |
| Trial builds | `BuildRunner` (scratch copies, processes, timeout, cache), `LogParser`/`LogScan`, `Bytecode` |
| Rule context and fix loop | `DefaultRuleContext`, `FixLoop`, `FixTarget`, `FixJudge`, `FixDecisions`, `Baselines`, `Causes` |
| `--verify` | `EffectivePomComparison`, `PomDifference` |
| Report | `Summary`, `TextReport`, `JsonReport`, `UnifiedDiff` |
| Orchestration | `Migration` (one run), `BaselineBuilder`, `SummaryAssembler`, `Verification` |

## 3. Data flow of one run

```
Options ──► Migration.run
             │
             ├─ ProjectLoader ──► ProjectState (immutable: path → ProjectFile with text/bytes/charset/BOM/scope)
             ├─ GitStatus (refuse dirty tree unless --force)
             ├─ BaselineBuilder: Maven 3 build of a scratch copy ──► Baseline (problems, bytecode levels)
             │
             ├─ MigrationEngine.run(state, ctx)         ◄── RuleRegistry.migrationRules()
             │     repeat: for each rule: findings = rule.detect(state, ctx); state = rule.apply(state, findings)
             │     until a pass changes nothing (fixpoint)  ──► MigrationResult (state, ChangeRecords, notes)
             │
             ├─ FixLoop.run                              ◄── RuleRegistry.fixRules()
             │     build state with ./mvnw (Maven 4) in a scratch copy ──► BuildResult ──► LogParser ──► Problems
             │     Baselines/Causes: drop pre-existing problems, attribute the rest to changes
             │     FixDecisions: per scope (e.g. one plugin) a FixTarget walks its candidates
             │       (lowest first → highest → bisection, ≤ 5 attempts), independent targets share a build
             │     StateComposer: state = migrated state + accepted candidates; failed attempts are reverted
             │     ──► FixLoopResult (final state, attempts, unresolved issues)
             │
             ├─ FileWriterAtomic (skipped with --dry-run: UnifiedDiff instead)
             ├─ Verification (--verify): effective POM Maven 3 vs Maven 4 ──► PomDifferences
             └─ SummaryAssembler ──► Summary ──► TextReport | JsonReport, exit code
```

Important details:

- **Scratch copies and caching.** Every trial build runs in a fresh copy under the system temp directory. Results
  are cached by the hash of the state plus the build settings, so a state that was already built is never built
  again. After the first build that resolved everything, builds run offline (`-o`). Any candidate with
  `needsNetwork` switches the next build back online.
- **Effective model.** The first Maven 4 trial build runs `help:effective-pom`. Its model is frozen for all later
  rule passes, which prevents oscillation (rules undoing each other's changes as the model shifts).
- **Attribution.** A problem counts as caused by the migration only if it is absent from the baseline, compared by
  key, or by message similarity of at least 0.6 for warnings and failures. A problem in an execution that the
  baseline never reached counts as *unmasked*, not caused. A fix is judged *inconclusive* if the build stopped before
  reaching the target's executions.
- **Global and plugin scopes.** Candidates for a `plugin:` scope are independent of each other and are tried in
  parallel in one build. Global targets, such as resources or manifests, are tried alone.

## 4. The rule API

```java
interface MigrationRule {
    RuleInfo info();                                          // id, title, rationale, source, kind
    List<Finding> detect(ProjectState state, RuleContext ctx); // pure
    default ApplyResult apply(ProjectState state, List<Finding> findings) { ... } // rarely overridden
}

interface FixRule {
    RuleInfo info();
    List<FixCandidate> candidates(Problem problem, ProjectState state, RuleContext ctx); // empty = not mine
}

record FixCandidate(String description, String scopeKey, boolean needsNetwork,
                    Function<ProjectState, List<Finding>> plan) {}
```

A `Finding` is one of:
- a **change**: a path, a message and a `FileChange`, which is either a set of XML text edits or a new file text;
- an **issue**: something the rule cannot fix, reported as unresolved;
- a **suggestion**: reported only.

Helpers:
- `PomRules.eachPom(state, ctx, (pom, editor, reactor) -> messages)` runs an edit step on every reactor POM and turns
  the edits into findings. It is how most POM rules are written.
- `VersionLocation` finds where a plugin version is really written: the element itself, or the property it
  references, possibly in a parent POM.
- `PluginEdits` sets or manages plugin versions in a consistent way.

**Rule kinds** (`RuleKind`) determine how a change is reported:

| Kind | Meaning |
|------|---------|
| `REQUIRED` | Maven 4 fails or warns without it |
| `MODERNIZATION` | a Maven 4 feature |
| `REMOVAL` | something Maven 4 makes unnecessary |
| `PLUGIN_UPGRADE` | a version change |
| `SCOPED_FIX` | a file outside the always-in-scope set |
| `ADVICE` | suggestions only |

Every file in the state carries a `FileScope`:
- `ALWAYS`: POMs, `.mvn/**` and the wrapper scripts, which `ProjectLoader` loads.
- `FIX_ONLY`: any other file, which a rule must load explicitly through `ctx.view()`.

By convention, only `SCOPED_FIX` rules (currently `ci-build-environment` and `nohttp-model-namespace`) load `FIX_ONLY`
files. The engine does not
enforce this, so reviewers check it. This is listed under pitfalls in AGENTS.md.

## 5. How to add, change or remove a rule

**Add:**
1. Write one `final class` that implements `MigrationRule` (it changes content) or `FixRule` (it reacts to a trial
   build problem). Put it in the matching RULES section.
2. Give it a `static final RuleInfo INFO` with a unique kebab-case id, a one-line title, a rationale that says why the
   change is needed or safe, a source URL (an authoritative one, or `REPORT.md#verified-by-experiment`), and a kind.
3. Add it to `RuleRegistry`. The order only affects the readability of the change log, because the engine iterates to
   a fixpoint.
4. Add a unit test that runs the rule on a small in-memory reactor and checks the edited text exactly, including
   formatting. Also add a test that a second run finds nothing (idempotency).
5. Document the rule in REPORT.md (sections 3, 4 and 5 as applicable) and its sources in SOURCES.md.

**Change:** change only the rule class and its test. If its facts are version-specific, put them in `Knowledge` and
update the source in SOURCES.md.

**Remove:** delete the class and its registry entry, its tests, and its rows in REPORT.md. Nothing else refers to a
rule.

### Worked example: `http-repositories`

Task: rc-7's mvnup rewrites `http://` repository URLs to `https://`. Maven has blocked external HTTP repositories since 3.8.1,
so this is not a Maven 4 change, and a rewritten URL may point to a different server. The script should therefore
only report it.

1. **Class** (in the section "RULES – POM model, continued"):

```java
/** Suggests HTTPS for plain-HTTP repository URLs (report only). */
final class HttpRepositoryRule implements MigrationRule {
    static final RuleInfo INFO =
            new RuleInfo(
                    "http-repositories",
                    "Suggest HTTPS for repositories declared with http:// URLs",
                    "rc-7's mvnup rewrites http:// repository URLs to https://. Maven blocks"
                            + " external HTTP repositories by default since 3.8.1, so this is not caused by Maven 4,"
                            + " and the HTTPS server may differ; the script therefore only reports it.",
                    Sources.MVNUP_SRC + "RepositoryHttpsUpgradeStrategy.java; "
                            + "https://maven.apache.org/docs/3.8.1/release-notes.html",
                    RuleKind.ADVICE);

    private static final Set<String> REPOSITORY_ELEMENTS =
            Set.of("repository", "pluginRepository", "snapshotRepository");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public List<Finding> detect(ProjectState state, RuleContext ctx) {
        List<Finding> findings = new ArrayList<>();
        for (Pom pom : ctx.reactor(state).poms().values()) {
            for (XmlElement e : pom.root().descendants()) {
                String url = Objects.equals(e.localName(), "url") ? pom.doc().textOf(e) : null;
                if (url != null && url.startsWith("http://") && e.parent() != null
                        && REPOSITORY_ELEMENTS.contains(e.parent().localName())) {
                    findings.add(Finding.suggestion(pom.path(), "repository URL " + url + " uses http://; ..."));
                }
            }
        }
        return findings;
    }
}
```

   A rule that *changes* something would use `PomRules.eachPom` and the `XmlEditor` instead, for example
   `ed.setText(urlElement, "https://...")`, and return `Finding.edit(...)` findings. The default `apply` handles those.

2. **Registry:** add `new HttpRepositoryRule()` to `RuleRegistry.migrationRules()`, here under the comment
   "reported only, never applied".
3. **Test** (in `UnitTests`): build a state with a POM that contains
   `<repository><url>http://repo.example</url></repository>`. Run `new HttpRepositoryRule().detect(...)` and check
   that there is one finding of type `SUGGESTION` and that the file is unchanged.
4. **Documentation:** a row in REPORT.md section 3 (mvnup table), section 4.1, and the coverage matrix.

## 6. Retargeting

To move to another Maven 4 version, for example the GA release:

1. `Target`: `MAVEN_VERSION`, `DISTRIBUTION_SHA256` (verify the SHA-512 first), the model version if a newer model
   exists, and `WRAPPER_VERSION`.
2. `Knowledge`: `LIFECYCLE_DEFAULTS` (from `maven-core`'s `plugin-versions.properties` / `pom.xml`), `PLUGIN_MINIMUMS`
   and `PLUGIN_DEPENDENCY_MINIMUMS` (from mvnup's `PluginUpgradeStrategy`), `COMPILER_FOR_SOURCES`, and the
   Nisse/Nashorn versions.
3. `Sources`: the tag in the source URLs.
4. Check every rule whose rationale cites an experiment in REPORT.md#verified-by-experiment, and rerun the harness.
