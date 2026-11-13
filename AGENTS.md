# Instructions for AI coding agents (and human maintainers)

This repository contains one program: `migrate.java`, a script that migrates Maven 3 projects to
Apache Maven 4.0.0-rc-7. Read this file before changing anything.

## Repository layout

| Path | What it is |
|---|---|
| `migrate.java` | The script. One Java source file, run with `java migrate.java`. The only code deliverable. |
| `README.md` | Usage, prerequisites, language decision, known limitations. |
| `REPORT.md` | What the script does and why: rule list, `mvnup` comparison, coverage matrix, plugin versions, assumptions. |
| `SOURCES.md` | Every source used, with access date and what it informed. |
| `docs/ARCHITECTURE.md` | Design, data flow, how to add, change or remove a rule (with a worked example). |
| `AGENTS.md` | This file. |

Tests, fixture projects and tool configuration are deliberately **not** in the repository; they
are working material. The section "Tests" below says how to recreate them.

## Hard constraints: do not break these

1. **`migrate.java` must run with nothing but JDK 17**: `java migrate.java <dir>`. That means one
   source file, no package declaration, no third-party library, no preview feature, and no API or
   language feature newer than Java 17 (no record patterns, no pattern matching in `switch`, no
   `SequencedCollection`, no string templates). Always compile with a real JDK 17 or with
   `--release 17`.
2. **Only `pom.xml` files and files below `.mvn/` may be written.** `DiskWriter.target` enforces
   this; do not weaken it.
3. **Rules are pure.** A rule must not read or write files, start processes, read the clock, or
   keep state between calls. Facts from outside come through the `Surroundings` interface.
4. **Never serialise XML.** Produce `Edit`s through the `XmlFile` methods. Do not build a POM text
   from the tree, and do not add an XML library.
5. **Idempotency.** After a rule's fix is applied, its `detect` must not report that occurrence as
   fixable again. A second run of the script must report zero changes.
6. **One target version.** `TARGET_MAVEN_VERSION` is the only definition. Do not add an option for
   it. Constants that depend on it (default plugin versions, checksums, `PluginFixes`) must be
   updated together.
7. **Every rule names its sources** in `RuleInfo`, and every source is listed in `SOURCES.md`.
   Do not add a rule from memory: verify it against official documentation, the Maven source at
   the target tag, or an experiment with the target Maven version, and say which.
8. **When in doubt, report instead of change.** A rule that is not certain a change keeps the
   build's behaviour returns `Finding.note(...)` (a manual follow-up), not `Finding.fix(...)`.

## Where things are

`migrate.java` is organised in numbered sections (search for `// Section`):

1. Target constants
2. Entry point and command line
3. Text files, edits, lossless XML syntax tree
4. Project model
5. Rule API and engine
6. Shared Maven knowledge (versions, plugin table, Java requirement)
7. Rules (one class each)
8. Rule registry
9. Verification (`--verify`)
10. Reporting
11. Disk and process I/O

To find a rule, search for its id in quotes, for example `"parent-inference"`.

## Common tasks

| Task | Do this |
|---|---|
| Add a rule | Write a class in section 7, add one line to `RuleRegistry.all()`. Follow the worked example in `docs/ARCHITECTURE.md`. |
| Change what a rule does | Edit its class only. Update its `RuleInfo` rationale and sources, `REPORT.md`, and `SOURCES.md`. |
| Change a required plugin version | Edit the entry in `PluginFixes` (section 6), including the Java column, and the table in `REPORT.md`. Verify the Java requirement from the plugin's descriptor (`META-INF/maven/plugin.xml`, `requiredJavaVersion`). |
| Move to a newer Maven release | See "How to move to a newer Maven release" in `docs/ARCHITECTURE.md`. |
| Add a command line option | `Cli.parse`, `Options`, `Cli.USAGE`, and the usage section of `README.md`. |
| Add a field to the JSON report | `Reports.json`. Only add fields; never rename or remove one. Update the table in `README.md`. |

## Conventions

- Java 17, formatted with google-java-format (2-space indentation, 100 columns).
- Small single-purpose methods. No global mutable state; the only memoisation is
  `Project.derive`, which is safe because a `Project` is immutable.
- Every type and every non-private member has a documentation comment that says what it does and,
  where it is not obvious, why and what the edge cases are.
- `Optional` instead of `null` for "may be absent". Records for plain data.
- Names say what a thing is: `ParentInferenceRule`, `removeWithEmptyContainers`, `valueSite`.
- Messages in findings are complete sentences a user can act on. A fix message says what was done
  ("Changed X from A to B: reason"); a follow-up says what is wrong and what to do.
- Sections of the file are introduced by a plain `// Section N: Title` comment.

## Quality gate

The script must be clean under all three tools. They are development tools; the script itself
needs none of them.

| Tool | Version used | Purpose |
|---|---|---|
| `javac` of JDK 17 with `-Xlint:all -Xdoclint:all/package -Werror` | Temurin 17.0.21 | Strict static typing, all compiler lints, documentation comments on every non-private member, warnings are errors |
| google-java-format | 2.0.0 | Formatter (needs JDK 21+ to run) |
| Checkstyle with `google_checks.xml` | 14.4.0 | Linter (needs JDK 21+ to run) |

Set-up (downloads only, nothing is installed system-wide):

```
curl -LO https://github.com/google/google-java-format/releases/download/v2.0.0/google-java-format-2.0.0-all-deps.jar
curl -LO https://github.com/checkstyle/checkstyle/releases/download/checkstyle-14.4.0/checkstyle-14.4.0-all.jar
curl -LO https://raw.githubusercontent.com/checkstyle/checkstyle/checkstyle-14.4.0/src/main/resources/google_checks.xml
```

Checkstyle needs two suppressions, both forced by the single-file constraint. Save them as
`checkstyle-suppressions.xml`:

```xml
<?xml version="1.0"?>
<!DOCTYPE suppressions PUBLIC "-//Checkstyle//DTD SuppressionFilter Configuration 1.2//EN"
    "https://checkstyle.org/dtds/suppressions_1_2.dtd">
<suppressions>
  <!-- The script must be runnable as "java migrate.java" on JDK 17: one file, no package. -->
  <suppress checks="PackageDeclaration" files="migrate\.java"/>
  <!-- The deliverable is named migrate.java; the class keeps the Java naming convention. -->
  <suppress checks="OuterTypeFilename" files="migrate\.java"/>
</suppressions>
```

Run the gate:

```
# 1. format (rewrites the file)
java -jar google-java-format-2.0.0-all-deps.jar --replace migrate.java
# 2. compile strictly, with a JDK 17
javac -Xlint:all -Xdoclint:all/package -Werror -d out migrate.java
# 3. lint; must print no WARN line
java -Dorg.checkstyle.google.suppressionfilter.config=checkstyle-suppressions.xml \
     -jar checkstyle-14.4.0-all.jar -c google_checks.xml migrate.java
```

## Tests

The tests are not shipped. Recreate at least these before you change behaviour:

1. **Unit tests of the pure parts.** Compile `migrate.java` to a directory and write a small
   `main` class against the nested types (`Migrate.Versions`, `Migrate.VersionRequirement`,
   `Migrate.XmlDocument`, `Migrate.XmlFile`, `Migrate.Engine`). A project can be built in memory:

   ```java
   Migrate.Project project = Migrate.Project.of(
       List.of(new Migrate.TextFile("pom.xml", pomText, StandardCharsets.UTF_8, Migrate.Bom.NONE)),
       new Migrate.NoSurroundings());
   Migrate.MigrationResult result =
       Migrate.Engine.run(project, Migrate.RuleRegistry.active(Set.of(), Set.of()));
   ```

2. **Fixture projects**, each run through: dry run (nothing written), apply, second run (zero
   changes, all files byte-identical), and `mvn validate` with Maven 4.0.0-rc-7. Useful fixtures:
   - a multi-module project with parent/child, a BOM module, custom source and resource
     directories, and inter-module dependencies;
   - a "kitchen sink" with one occurrence of everything the required rules fix, plus `.mvn`
     files, a wrapper configuration, a CI workflow and a Dockerfile;
   - a formatting torture POM: ISO-8859-1, CRLF, tabs, single-quoted attributes, DOCTYPE, CDATA,
     comments containing `${pom.version}`; and a POM with a UTF-8 byte order mark and no namespace;
   - a project whose parent lies in a fake local repository (`--local-repo`), to exercise
     inherited plugin versions and the "kept because inherited" paths;
   - a generated project with a few hundred modules, to watch the run time.
3. **Golden results.** Store the migrated files and the change log of each fixture and compare on
   every run. Review the diff before accepting a new golden result.
4. **Behaviour checks:** dirty Git working tree gives exit code 3 and writes nothing; `--force` and
   `--dry-run` are accepted; a POM that is not well-formed gives exit code 1, names the file, and
   leaves all other files untouched; JSON output parses.
5. **`--verify`** on at least one fixture with real Maven 3 and Maven 4 installations. Unexplained
   differences are a finding to investigate, not to suppress.

## Pitfalls

- **Offsets belong to one snapshot.** An `Element` is only valid for the `Project` it came from.
  Never keep elements across `project.with(...)`; let the engine call `detect` again.
- **Edits of one finding must not overlap.** Removing an element and inserting at its start is an
  overlap; replace the element instead (see `SourceRootsRule.fix`).
- **Two insertions at the same offset conflict.** Combine them into one edit
  (`appendChildren`, `appendSources`).
- **`remove` takes whole lines** when the element is alone on its lines, and may take a following
  blank line. Do not combine it with another edit on the neighbouring line in the same finding.
- **Interpolation can fail.** `project.interpolate` returns empty when a property is unknown or is
  set by a profile. Treat empty as "do not change", not as "empty string".
- **A property may be shared.** Before changing a property value, check who else uses it (see
  `PluginUpgradeRule.usedOutsidePlugins`).
- **Maven 4 inference uses raw values.** Dependency version inference looks up the raw `groupId`
  and `artifactId`; `${project.groupId}` does not match. See `DependencyVersionInferenceRule`.
- **`<sources>` merge across parent and child**, and any resource in `<sources>` disables the
  default resource directory of that scope. See `SourceRootsRule` before touching it.
- **Regular expressions on POM text** must only run inside `Text` nodes or attribute values, never
  over the whole file, or they will change comments.
- **`explains` must be narrow.** A broad `explains` makes `--verify` report real regressions as
  expected.
- **Windows.** External commands are started through `cmd.exe /c` so that `mvn.cmd` works; paths
  inside the project always use `/`.
- **The target is a release candidate.** Anything stated about Maven 4 behaviour was observed with
  4.0.0-rc-7 and may change in 4.0.0 GA. Re-run the experiments before trusting it for a newer
  release.
