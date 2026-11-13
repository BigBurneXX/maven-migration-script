# migrate.java: Maven 3 to Maven 4 project migration

`migrate.java` takes a project directory and migrates it from Maven 3 to **Apache Maven
4.0.0-rc-7**. It applies every change that Maven 4 requires, switches the project to the Maven 4
POM features that apply to it, removes what Maven 4 has made unnecessary, and reports everything
it could not fix on its own.

> **Target version: Apache Maven 4.0.0-rc-7 (released 2026-09-24).**
> The task asked for the latest *stable* Maven 4 release. On 2026-11-13 there is none: the download
> page, Maven Central and the GitHub releases all show 4.0.0-rc-7 as the newest Maven 4 release,
> and the download page labels it a preview that is "NOT safe for production use". The script
> targets exactly this release candidate. When 4.0.0 GA is published, the research has to be
> repeated and the script rebuilt (see "Target version" below).

## Quick start

```
java migrate.java --dry-run path/to/project     # show the planned changes as a unified diff
java migrate.java path/to/project               # migrate
java migrate.java path/to/project               # run again: reports 0 changes
```

## Prerequisites

| Needed | Why |
|---|---|
| A JDK 17 or newer on the `PATH` (`java`) | Runs the script with the single-file source launcher. Maven 4 needs the same JDK anyway. |
| Nothing else | No build tool, no library, no Python, no Maven. |

Optional:

- `git`, if the project is a Git working tree. The script uses it to refuse to run on uncommitted
  changes.
- Maven 3 and Maven 4, only for `--verify`.

## Usage

```
java migrate.java [options] <project-directory>

  --dry-run            Show a unified diff of every planned change, write nothing.
  --force              Run even if the Git working tree has uncommitted changes.
  --verify             Run Maven before and after the migration and compare the effective POMs.
  --mvn3 <command>     Maven 3 command for --verify (default: mvn, or the wrapper).
  --mvn4 <command>     Maven 4 command for --verify (default: the migrated wrapper, or mvn).
  --local-repo <dir>   Local repository to read parent POMs and plugins from
                       (default: ~/.m2/repository). It is never written to.
  --format text|json   Report format (default: text).
  --skip <rule-id>     Do not run this rule (repeatable).
  --enable <rule-id>   Run this opt-in rule (repeatable).
  --list-rules         Print all rules with their rationale and sources, then exit.
  --help               Print the usage, then exit.
```

Exit codes:

| Code | Meaning |
|---|---|
| 0 | Finished. Changes were written, or would be written (`--dry-run`), or there were none. |
| 1 | Aborted by an error (for example a POM that is not well-formed). No file was modified. |
| 2 | Invalid command line. |
| 3 | The Git working tree has uncommitted changes and `--force` was not given. No file was modified. |
| 4 | `--verify` found a Maven failure or an effective POM difference that no rule explains. The migration **was** written. |

### What a run prints

Every run prints the target Maven version, the mode, the change log (file, line, rule id, what
changed), a "Why" section with the purpose of every rule that appears, the manual follow-ups, the
minimum JDK needed to run the build with the reasons for it, and a summary line. With `--dry-run`
the unified diff of every file comes first.

### Scope

The script changes only these files inside the project directory:

- every `pom.xml` that belongs to the build,
- `.mvn/maven.config`, `.mvn/jvm.config`, `.mvn/extensions.xml` and
  `.mvn/wrapper/maven-wrapper.properties` (in every directory that has a `.mvn`).

`mvnw` and `mvnw.cmd` are in scope but are never changed, because experiments showed that every
wrapper generation starts Maven 4 once `distributionUrl` is updated (see REPORT.md).

It never changes anything else. It reads, but does not write:

- parent POMs outside the project directory (through `relativePath`),
- the local repository (parent POMs and plugin jars, to determine inherited plugin versions and
  Java requirements),
- CI workflows, Dockerfiles, `.sdkmanrc`, `.tool-versions`, `.java-version`, `Jenkinsfile`.

Anything in those files that needs a change is reported as a manual follow-up. The writer
additionally refuses any path that is not a `pom.xml` or below `.mvn/`.

A `pom.xml` below `src/` or `target/` that no build refers to (test fixture, archetype template,
build output) is not migrated and is listed in the follow-ups.

### Safety

- All changes are computed in memory first. Files are written at the very end: every new content
  goes to a temporary file next to its target, and only when all temporary files exist are they
  moved over the originals (atomic where the file system supports it).
- Everything outside the elements a rule changes stays byte-identical. Encoding, byte order mark,
  line endings and indentation style are kept per file.
- A file that cannot be decoded and re-encoded losslessly aborts the run before anything is
  written.
- Running the script twice gives the same result as running it once: the second run reports zero
  changes and leaves every file byte-identical.

### `--verify`

`--verify` runs `validate` and `help:effective-pom` with Maven 3 on the original project, writes
the migration, runs the same with Maven 4 on the migrated project, and compares dependencies
(versions, scopes), managed dependencies, plugins (versions, configuration, executions), managed
plugins, repositories and properties of every project in the reactor. Each difference is listed
either as expected, with the rule or Maven 4 change that explains it, or as a warning.

- Maven 3 is `--mvn3`, else `mvn` on the `PATH` if it is Maven 3, else the project's wrapper
  (before the migration it still points at Maven 3).
- Maven 4 is `--mvn4`, else the project's wrapper (after the migration it points at Maven 4), else
  `mvn` on the `PATH` if it is Maven 4.
- If one of them is missing or does not start, the check is skipped with a message that says what
  was tried. The migration is written either way.
- The effective POM is read from Maven's console output, so no file is created. `--verify` is the
  only mode that touches anything outside the project directory, and only through Maven's own use
  of `~/.m2`.
- `--verify` cannot be combined with `--dry-run`, because Maven 4 has to see the migrated files.

### JSON output

`--format json` prints one JSON document on standard output (progress messages of `--verify` go to
standard error). The structure is stable; fields are only added.

| Field | Content |
|---|---|
| `schemaVersion` | `1` |
| `targetMavenVersion` | `"4.0.0-rc-7"` |
| `projectDir`, `dryRun` | The run |
| `changedFiles` | Project relative paths |
| `changes[]` | `rule`, `kind` (`REQUIRED`, `MODERNIZATION`, `CLEANUP`), `file`, `line`, `message` |
| `followUps[]` | Same fields, `kind` may also be `ADVISORY` |
| `rules[]` | `id`, `kind`, `title`, `rationale`, `sources[]` for every rule that appears above |
| `java` | `minimumBuildJdk`, `contributions[]` (`java`, `subject`, `evidence`), `undetermined[]` |
| `diffs[]` | `file`, `unifiedDiff` (only with `--dry-run`) |
| `verification` | `skipped`, `failed`, `problems[]`, `expectedDifferences[]`, `unexpectedDifferences[]` (only with `--verify`) |

## Target version

The target is defined once, as the constant `TARGET_MAVEN_VERSION` at the top of `migrate.java`.
There is no `--maven-version` option. Every rule was researched and tested against exactly this
release, including facts that are specific to it: the default plugin versions it binds, the
checksums of its distribution, the rules of its bundled upgrade tool, and the behaviour of its
model builder. Supporting a newer release means repeating that research and rebuilding the script.

## Java version

There is no fixed target Java version; the script determines it per project.

- **Minimum JDK to run the build** is the highest of: Java 17 (required by Maven 4.0.0-rc-7; its
  release notes name no further requirement), and the Java version of every plugin and extension
  version the project uses after the migration. A plugin's requirement is taken from the plugin
  versions the script itself selects (read from their descriptors on Maven Central), otherwise
  from the plugin's jar in the local repository (`requiredJavaVersion` in its descriptor, and the
  class file version). Plugins whose jar is not in the local repository are listed as
  "not determined".
- **The compilation target** (`maven.compiler.release` / `source` / `target`, and the same settings
  in the compiler plugin) stays as it is. It is raised only if the minimum build JDK can no longer
  compile for it, and then to the lowest level that JDK supports. For JDK 17 that is level 7:
  level 6 and below become 7, level 7 is kept. Because JDK 20 and newer need level 8, a kept or
  newly written level 7 is also reported as a follow-up.
- **Where the minimum is written:** into an existing Maven Enforcer `requireJavaVersion` rule
  (the lower bound is raised, the style of the range is kept). If the project has no such rule,
  the minimum is reported in the summary only.

## Language decision

The script is one Java source file, run with the JDK 17 single-file source launcher
(`java migrate.java`).

### What is given

Only a standard operating system and a JDK 17 are known to be installed. Everything else would be
an extra installation that has to be worth it.

### Candidates

| Candidate | Verdict | Reason |
|---|---|---|
| **Java, one source file, JDK 17 source launcher** | **Chosen** | The only candidate that needs nothing beyond what is given. |
| Java, several source files, JDK 22+ (JEP 458) | Rejected | Needs a newer JDK than the one that is given, for a benefit (several files) that only helps the author. |
| Java, compiled to a jar | Rejected | Needs a build step or a shipped binary. A binary is not "one script" and cannot be reviewed or changed in place. |
| Shell (`sh`/`bash`) | Rejected | Not available on a standard Windows. No XML handling beyond `sed`, which cannot edit XML safely. |
| PowerShell | Rejected | Not available on a standard Linux or macOS. |
| Windows batch | Rejected | Windows only, and unsuitable for text processing of this size. |
| Python 3 | Rejected | Not part of a standard Windows; on macOS only after installing developer tools; version differences on older Linux images. Its standard XML library drops comments (verified, see below). |
| Node.js, Perl, Ruby, Go, Rust | Rejected | Each is an extra runtime or toolchain. None brings a format preserving XML library in its standard library. |
| Groovy / Kotlin script | Rejected | Extra runtime on top of the JDK. |
| JShell script | Rejected | Ships with the JDK, but has no proper argument handling or exit codes, and tooling (linter, formatter, tests) does not apply to it. |
| Delegating to `mvnup` | Rejected | Needs Maven 4 installed, and its results are not safe for every project (see REPORT.md). |

### Comparison against the criteria

| Criterion | Java single file (JDK 17) | Shell | Python 3 |
|---|---|---|---|
| Available on dev machines and CI (Linux, macOS, Windows) | Yes, by the task's own premise: Maven 4 cannot run without JDK 17 | Linux and macOS only | Usually on Linux, not on standard Windows |
| XML handling that keeps comments and formatting | Not in the standard library (verified); solved with a small lossless syntax tree in the script | None | Not in the standard library (verified) |
| Robustness and error handling | Static types, exceptions, strict charset decoding, atomic file moves in the standard library | Weak; errors pass silently by default | Good |
| Testability | Pure functions on immutable values; rules run on an in-memory project | Poor | Good |
| Maintainability for humans and AI agents | Explicit types and records document the data; compiler, linter and formatter enforce consistency | Poor at this size | Good, weaker without type checking |
| Portability | Identical on all three systems | No | Good where installed |

### The XML question, verified

A format preserving migration cannot use an ordinary XML library, because they do not write a
document back the way they read it. I checked this instead of assuming it, with a POM that uses
ISO-8859-1, CRLF line endings, tabs, single-quoted attributes, a DOCTYPE, comments and CDATA:

- **JDK 17 DOM parse plus identity transform** (`javax.xml`): not identical. The DOCTYPE and the
  line breaks of the prolog were lost, `standalone="no"` was added, single quotes became double
  quotes, and the spacing inside the start tag was normalised.
- **Python 3.14 `xml.etree.ElementTree`**: not identical. Comments and the DOCTYPE were dropped,
  and every element was rewritten with an `ns0:` prefix.

The script therefore contains its own small XML syntax tree that records the exact source position
of every node and is never serialised. Rules produce text edits ("replace characters 120 to 131"),
so everything outside an edit is untouched by construction. This is about 600 lines and has no
dependency. The same approach would have been necessary in any other language without a
third-party library, so it does not weigh against Java.

### Runtime assumed to be present

A JDK 17 or newer, with `java` on the `PATH`. Nothing else. The script was run and tested with
Temurin 17.0.21; it also runs unchanged on JDK 25.

### Trade-offs, and what would change the decision

- **One file of about 8,700 lines.** That is the price of the JDK 17 source launcher. It is kept
  manageable by numbered sections, a top-of-file overview, and one self-contained class per rule.
  If JDK 22 or newer could be assumed, the same code would be split into several files (JEP 458)
  without any other change.
- **Start-up compiles the file each time** (about one second). Irrelevant for a migration tool.
  A 300-module project is migrated in 1.3 seconds in total.
- **A hand-written XML parser.** It supports what POMs use (elements, attributes, text, CDATA,
  comments, processing instructions, DOCTYPE, the predefined and numeric entities). It does not
  resolve custom entities; a POM that relies on them is still edited correctly, because the tree
  is positional, but their replacement text is not interpreted.
- If a third-party library were allowed, a format preserving XML library would replace the parser
  (Maven's own upgrade tool uses one, DomTrip). If Python were guaranteed everywhere, it would be
  a reasonable alternative, with the same need for a custom XML layer.

## Known limitations

- **The target is a release candidate.** Maven 4.0.0 GA may differ. The Maven project itself does
  not recommend rc-7 for production.
- **Offline analysis.** The script does not run Maven and does not download anything. A parent POM
  that is neither in the project nor in the local repository cannot be read; plugin versions
  inherited from it are then not checked, and conversions that depend on inherited settings are
  skipped. Each case is reported. Building the project once (which fills the local repository) and
  running the script again resolves it.
- **Profiles.** Properties that a profile sets are treated as unknown, because their value depends
  on the active profiles. Rules that need such a value report instead of changing.
- **Property interpolation** covers POM properties, `-D` entries in `.mvn/maven.config` and the
  basic `project.*` expressions. Values from `settings.xml`, the environment or the command line
  are unknown to the script.
- **Plugin compatibility** is a table of known cases (see REPORT.md). A plugin outside the table
  that fails with Maven 4 is not detected. `--verify` only runs `validate` and
  `help:effective-pom`, not the full build, so it does not find such a plugin either. Run the
  project's normal build after the migration.
- **Java requirement of plugins** is known only for plugin versions the script selects and for
  plugins whose jar is in the local repository.
- **Duplicate plugin declarations with overlapping content**, duplicate profile ids, duplicate
  repository ids and plugin versions `LATEST`/`RELEASE` are reported, not fixed.
- **`<sources>` conversion** is skipped when a parent or child POM also configures source or
  resource directories, because `<sources>` merge across POMs where the old elements replaced each
  other.
- **XML with a namespace prefix on POM elements** (`<m:project>`) is not supported; such a POM
  aborts the run with a clear message.
- **A DOCTYPE in the root POM** stops Maven 4 from seeing `root="true"` (its root detector does
  not skip DOCTYPE declarations). This is rare and not changed by the script.
- **Builds that span sibling directories** (aggregator next to its modules) cannot be marked with
  `root="true"`; the script reports that a `.mvn` directory is needed in the common parent.

## Documentation

- `REPORT.md`: what the script does and why, the `mvnup` comparison, the coverage matrix of Maven 4
  changes, plugin version choices, features deliberately not used, quality tooling, assumptions.
- `SOURCES.md`: every source used, with access date and what it informed.
- `docs/ARCHITECTURE.md`: design, data flow, and how to add, change or remove a rule.
- `AGENTS.md`: instructions for AI coding agents and other maintainers.
