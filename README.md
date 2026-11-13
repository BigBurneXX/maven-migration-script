# migrate.java — Maven 3 → Maven 4 migration

One self-contained script that migrates any Maven 3 project to Maven 4. It applies every required migration, uses the Maven 4 features that make a POM simpler, removes what Maven 4 makes unnecessary, and lists everything it could not fix automatically.

| | |
|---|---|
| **Target Maven version** | **4.0.0-rc-7** (constant `Target.MAVEN_VERSION` in `migrate.java`) |
| Runtime needed | a JDK ≥ 17. That is all: no build step, no libraries, no network (except `--verify`) |
| Script | `migrate.java` (one Java source file, run with the JDK source launcher) |
| Other documents | [REPORT.md](REPORT.md) (what is migrated and why), [SOURCES.md](SOURCES.md), [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md), [AGENTS.md](AGENTS.md) |

> **About the target version.** The task asked for "the latest stable Maven 4 release". On 2026-11-13 **there is no stable (GA) Maven 4 release**. The official release history says "Maven 4.0+ (not yet GA)", and the newest Maven 4 release is **4.0.0-rc-7** (2026-09-24, requires Java 17). Its release notes call it "expected to be the last [release candidate] before the Maven 4.0.0 GA release". The script therefore targets 4.0.0-rc-7. Each run prints this version. To target 4.0.0 GA once it exists, update the constants in section 1 (`Target`) and re-check the rules against the GA release notes. See [REPORT.md § Target version](REPORT.md#1-target-maven-version).

## Usage

```
java migrate.java [options] <project-dir>
```

| Option | Meaning |
|---|---|
| `--dry-run` | Print the change log and a unified diff of every planned change; write nothing. |
| `--force` | Run even if the project is in a Git working tree with uncommitted changes (otherwise the script refuses, exit code 3). |
| `--format text\|json` | Output format. `json` writes one machine-readable document (schema version 1) to stdout; progress notes go to stderr. |
| `--verify` | Run Maven 3 on the original project and Maven 4 on the migrated one (`validate` and `help:effective-pom`), then compare the effective POMs semantically. See below. Cannot be combined with `--dry-run`. |
| `--maven3-cmd <cmd>` | Maven 3 command for `--verify` (default: `mvn` on the PATH). May contain arguments, e.g. `"mvn -s my-settings.xml"`. |
| `--maven4-cmd <cmd>` | Maven 4 command for `--verify` (default: the migrated project's `mvnw` / `mvnw.cmd`). |
| `--no-wrapper` | Do not add a Maven Wrapper to projects that have none (the root POM then gets `root="true"` instead). |
| `--local-repo <dir>` | Local Maven repository, **read only**, used to look up parent POMs that live outside the project (default `~/.m2/repository`, or `-Dmaven.repo.local` from `.mvn/maven.config`; `none` disables the lookup). |
| `-h`, `--help` | Usage. |

Typical workflow:

```
git status                                   # clean tree (or use --force)
java migrate.java --dry-run path/to/project  # review the diff
java migrate.java path/to/project            # apply
java migrate.java path/to/project            # second run: "Changes (0 in 0 files)", nothing written
./mvnw verify                                # build with Maven 4 (the wrapper points at 4.0.0-rc-7)
```

Exit codes: `0` success (also when manual follow-ups were reported), `1` error (nothing or everything written, see below), `2` usage error, `3` refused (uncommitted Git changes).

### What the output contains

1. The target Maven version (always first).
2. Every change: rule id, file, summary, one line per edited element, the category (required migration / Maven 4 modernization / removal of unnecessary content / fix for a Maven 4 error outside the POM scope) and, for out-of-scope files, the Maven 4 error it prevents.
3. The **minimum JDK to run the migrated build** and why (see below).
4. **Detected problems that need manual action** (WARNING) and suggestions (INFO).
5. The `--verify` result, if requested.

With `--format json` the same data is a JSON document: `targetMavenVersion`, `mode`, `passes`, `changedFiles`, `changes[]` (rule, category, file, action, summary, details, preventsError, rationale, sources), `java`, `findings[]`, `verify`, and `diff` (for dry runs).

## What it changes

The full list with rationale and sources is in [REPORT.md](REPORT.md). In short:

- **Required for Maven 4**: duplicate elements and declarations, invalid `combine.*` attributes, `${pom.*}`/unprefixed expressions, removed directory properties, wrong parent `relativePath`, `pre-*`/`post-*` phases, `<prerequisites>`, plugin versions that fail with Maven 4 (raised to the lowest working version, also when inherited from an external parent), plugin versions the Maven 3 super POM used to provide, unlocked default lifecycle plugins (new Maven 4 warning), Nashorn for Ant JavaScript, invalid `Automatic-Module-Name`, binary files in filtered resources, compile levels the new JDK rejects, Enforcer version ranges, removed `.mvn/maven.config` options, the Maven Wrapper, the root-directory marker.
- **Maven 4 features**: model 4.1.0, `<subprojects>`, `<parent/>` inference, versionless reactor dependencies, automatic subproject discovery, the required build JDK recorded in `requireJavaVersion`.
- **Removed as unnecessary**: redundant child coordinates, `<modelVersion>`, reactor-only `dependencyManagement` pins, flatten-maven-plugin used only for CI-friendly versions, `UTF-8` encoding properties (now the Maven 4 default), ignored elements.
- **Outside the POM/.mvn scope** (only to prevent a Maven 4 error): GitHub Actions `java-version` below the required build JDK.

### How the Java version is determined (per project)

The minimum JDK to *run the build* is the maximum of:

- 17, which Maven 4.0.0-rc-7 requires;
- the compile `release`/`source`/`target` of every module (unless `maven-toolchains-plugin` selects a separate compiler JDK);
- the Java requirement of every plugin version used after migration (from the plugin descriptors; see `PluginCatalog.JAVA_REQUIREMENTS`).

The compilation target is not changed, except when the required build JDK can no longer compile for it (JDK 17–20 reject levels below 7, JDK 21+ below 8). It is then raised to the lowest accepted level and the change is reported. The result is written into an existing Enforcer `requireJavaVersion` rule and into GitHub Actions `java-version` entries that run Maven; it is always printed in the summary.

### `--verify`

`--verify` runs `validate` and `help:effective-pom` (maven-help-plugin 3.5.2, pinned so both runs print comparable output). It runs them with Maven 3 before writing and with Maven 4 after writing. It then compares, per project, dependencies (version, scope), managed dependencies, plugins (version, configuration, executions), plugin management, repositories and properties. Each difference is listed as **expected** when a rule declared it, or when it is a documented Maven 4 baseline change (new super-POM properties, removed super-POM plugin management, Maven 4 default plugin versions). Anything else is a **WARNING**. If either Maven installation is missing, that part is skipped with a message.

`--verify` is the only mode that touches anything outside the project directory, and only through Maven's normal use of `~/.m2` (downloads of plugins and of the Maven distribution by the wrapper).

## Safety guarantees

- **Write scope.** Every `pom.xml` of the project, `.mvn/**`, `mvnw` and `mvnw.cmd`. Any other file only through a rule of category "fix for a Maven 4 error" that names the error it prevents (enforced by the engine, `WriteScope`). Nothing outside the project directory is ever written; parent POMs outside it are only read.
- **Plan first, write last, atomically.** All changes are computed in memory. Writing stages every file as a temporary file next to its target, then renames them. If any step fails, already-replaced files are restored from backups.
- **Byte-preserving edits.** POMs are never re-serialized. The script edits exact character ranges of the original text, so comments, attribute order and quoting, entity references, indentation (tabs or spaces), line endings (LF/CRLF), encoding (from the XML declaration) and byte-order mark stay as they were outside the edited elements.
- **Idempotent.** The engine applies all rules until a pass changes nothing; a second run reports zero changes and leaves every file byte-identical.
- **Fails clearly.** Malformed XML, undecodable files, non-convergence or writes outside the scope abort with a message before anything is written.
- **Git.** In a Git working tree with uncommitted changes the script refuses to run unless `--force` is given.

## Prerequisites

- A JDK 17 or newer on the PATH (`java -version`). A JRE is not enough: the source launcher compiles the script in memory.
- Optional, for `--verify`: a Maven 3 installation and internet access (or a filled local repository).
- Optional, for the Git check: `git` on the PATH (if the project is in a Git working tree and `git` is missing, the script refuses unless `--force` is given).

The script was tested with Temurin 17.0.21 and OpenJDK 25 on Windows 11, with Maven 3.9.11 and Maven 4.0.0-rc-7.

## Language decision

**Decision: Java, as a single source file (`migrate.java`) run with the JDK 17 source launcher (`java migrate.java`, JEP 330).**

The only thing guaranteed to exist is "a standard OS and a JDK 17". Every candidate was judged on that basis.

| Candidate | Available on Linux/macOS/Windows dev machines and CI without installation? | Comment-/format-preserving XML | Robustness / error handling | Testability | Maintainability (humans and AI agents) | Portability | Verdict |
|---|---|---|---|---|---|---|---|
| **Java, single file, JDK 17 source launcher** | **Yes**: the JDK 17 is the stated precondition and Maven 4 needs it anyway | JDK DOM/StAX/Transformer lose comments' exact placement, attribute quoting, whitespace inside tags, entities and indentation, so the script ships its own small offset-recording XML reader and edits exact spans (verified: unchanged regions are byte-identical) | Static types, checked exceptions, `Optional`, records; strict compile (`-Xlint:all -Werror`) | Pure rules over an immutable state; testable with plain `javac` (tests not shipped) | Statically typed and analysable by the strongest tools (Error Prone, Checkstyle, PMD), so the IDE and AI agents can navigate it; one file, one registry | Identical behaviour on every OS (paths normalised to `/`) | **Chosen** |
| Java, several files, JDK 22+ multi-file launcher (JEP 458) | **No**: needs JDK 22+, but only 17 is guaranteed | as above | as above | as above | Slightly nicer layout (one file per rule) | as above | Rejected: an extra JDK installation for a cosmetic gain |
| Java compiled to a JAR (Maven/Gradle build) | JAR runs on 17, but needs a build tool to produce and a binary to ship | as above (and could use libraries) | as above | best | good | good | Rejected: needs a build step and a binary artifact; a single readable source file is easier to review and adapt |
| POSIX shell (bash/sh) + sed/awk/xmlstarlet | Linux/macOS yes; **Windows no** (no bash by default); xmlstarlet is never preinstalled | No reliable XML handling; sed on XML is fragile | Weak (no types, error handling by convention) | Poor | Poor for 40 rules with cross-file logic | Fails on Windows; GNU/BSD tool differences | Rejected |
| PowerShell | Windows yes; Linux/macOS **no** (pwsh is an extra install) | `[xml]` (System.Xml) loses formatting unless `PreserveWhitespace`, still re-serialises | Medium | Pester needed | Medium | Not on Linux/macOS by default | Rejected |
| Python 3 | Most Linux/macOS have it; **Windows and many CI/container images do not**; versions vary (3.6–3.13) | `xml.etree`/`minidom` drop or reorder comments, the XML declaration and whitespace; `lxml` would be a third-party install | Good | Good | Good | Version/installation drift | Rejected: not guaranteed to be present |
| Node.js / Deno | Not preinstalled | Would need npm packages for lossless XML | Good | Good | Good | needs install | Rejected |
| Groovy / Kotlin script / JBang | Not preinstalled (need an extra runtime or a downloader) | Groovy XmlSlurper re-serialises | Good | Good | Good | needs install | Rejected |
| Delegating to `mvnup` (Maven 4's own tool) | Needs Maven 4 installed, which conflicts with the zero-install constraint | `domtrip` preserves most formatting | — | — | — | — | Rejected as the sole mechanism; see [REPORT.md § mvnup](REPORT.md#3-mvnup-decision-and-rule-comparison) |

**Runtime assumed present:** a JDK (not JRE), feature version **17 or newer**, with `java` on the PATH. Nothing else.

**Trade-offs of this choice.**
- One large file (about 9,700 lines, of which about 500 are the embedded wrapper scripts) instead of one file per rule. This is mitigated by numbered sections, a header overview, a single registry and self-contained rule classes (see [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)).
- A hand-written XML reader instead of a library. It is deliberately small (elements, attributes, comments, CDATA, PIs, DOCTYPE skipped), fails loudly on anything it does not understand, and does not support namespace-prefixed POM elements.
- The source launcher compiles the file on every run (about 1.5 s on JDK 17).

**What would make me choose differently.**
- If JDK 22+ could be assumed: the same Java code split into one file per rule (JEP 458).
- If a one-time build step and a shipped binary were acceptable: a JAR using a proven lossless XML library (e.g. `domtrip`, as mvnup does).
- If only Linux/macOS CI with Python 3.8+ had to be supported and formatting preservation were not required: Python would be shorter.
- If Maven 4 could be assumed to be installed: running `mvnup apply` first and only adding the missing rules (option (c) in the task).

## Known limitations

See [REPORT.md § Cases the script cannot handle](REPORT.md#7-cases-the-script-cannot-handle) for the complete list. The main ones:

- No stable Maven 4 exists yet; the target is 4.0.0-rc-7.
- Parent POMs outside the project are read from the local repository only. If such a parent is not there, plugin versions inherited from it cannot be checked (reported; run once with Maven 3 first, or use `--verify`).
- Core extensions in `.mvn/extensions.xml`, Dockerfiles, Jenkins/GitLab pipelines, SDKMAN pins and `mvn` (instead of `./mvnw`) calls in CI are reported, not changed.
- Sources using APIs removed from the JDK (JAXB, `javax.annotation`, CORBA) are reported; fixing them changes the artifact.
- POMs whose elements use a namespace prefix (`<pom:project>`) are rejected with an error.
- The `<sources>` element, BOM packaging, condition-based profile activation and the concurrent builder are deliberately not applied ([REPORT.md § 8](REPORT.md#8-maven-4-features-evaluated-and-deliberately-not-used)).
