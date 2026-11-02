# maven4-migrate

Migrates any Maven 3 project to **Maven 4** and **POM model 4.1.0** in one command: it fixes everything Maven 4
rejects, removes what Maven 4 makes unnecessary and adopts Maven 4 features (subprojects, parent and dependency
inference, `bom` packaging, `before:`/`after:` phases, consumer POM flattening, ...). Formatting and comments of the
POMs are preserved; only the edited spots change.

```
java migrate_v2.java [options] <project-dir>      # Phase 2 (recommended)
java migrate_v1.java [options] <project-dir>      # Phase 1, single file, identical behaviour
```

> **Target version.** On 2026-10-29 there is **no GA release of Maven 4** yet; the latest 4.x release is
> **4.0.0-rc-7** (2026-09-24), which is the default of `--maven-version` (see SOURCES.md S1, S2). The rules encode
> the behaviour of 4.0.0-rc-7. When 4.0.0 GA is out, pass `--maven-version 4.0.0` and re-check the default plugin
> versions in `v2/src/main/java/maven4migrate/rules/support/Maven4Defaults.java` (and `MAVEN4_DEFAULT_VERSIONS` in
> `migrate_v1.java`).

## Prerequisites

* A **JDK 17 or newer** (Maven 4 itself needs Java 17). A JRE is not enough: the scripts are compiled in memory by
  the JDK's compiler. Nothing else: no Maven, no Python, no internet access, no build step.
* Tested on Windows 11 with OpenJDK 25 and Temurin 17.0.20; the scripts use only portable Java APIs and are pure
  ASCII, so they behave the same on Linux and macOS.

Maven 4 itself requires only Java 17 to run; it compiles for older targets with `--release` or toolchains (S4). The
migrated projects target `--java-version` (default 21), so the build machine needs a JDK of at least that version.

## Usage

```
java migrate_v2.java --dry-run my-project              # show what would change, write nothing
java migrate_v2.java my-project                        # migrate in place
java migrate_v2.java --format json my-project > log.json
java migrate_v2.java --java-version 17 --no-bom-packaging my-project
java migrate_v2.java --list-rules
```

| Option | Meaning |
|--------|---------|
| `--dry-run` | Compute and print all changes, write nothing. |
| `--format text\|json` | Change log format. JSON is stable and machine readable (schema in docs/ARCHITECTURE.md). |
| `--maven-version <v>` | Target Maven 4 version (default `4.0.0-rc-7`); used for the wrapper and enforcer rules. |
| `--java-version <n>` | Target Java release (default `21`). Levels below are raised, higher levels are kept. |
| `--disable <id>[,<id>...]` | Switch off optional rules or checks by id. |
| `--keep-source-target` | Raise `source`/`target` but do not convert them to `release`. |
| `--minimal-plugin-upgrades` | Raise plugins only to the Maven 4 minimum, not to Maven 4's default versions. |
| `--no-subprojects` | Keep `<modules>` (also keeps explicit lists). |
| `--no-subproject-discovery` | Keep explicit `<subprojects>` lists. |
| `--no-inherited-coordinates` | Keep `groupId`/`version` equal to the parent's. |
| `--no-parent-inference` | Keep full `<parent>` coordinates. |
| `--no-dependency-inference` | Keep versions of dependencies on reactor projects. |
| `--no-java-upgrade` | Do not touch the Java level. |
| `--no-plugin-locking` | Do not add `pluginManagement` entries for default-lifecycle plugins. |
| `--keep-flatten-plugin` | Keep flatten-maven-plugin. |
| `--keep-encoding-properties` | Keep `project.build.sourceEncoding=UTF-8` etc. |
| `--no-bom-packaging` | Keep packaging `pom` for BOMs. |

Exit codes: `0` success (with or without changes), `1` usage error, `2` migration aborted - **nothing was
written** (unreadable/malformed POM, verification failure).

Recommended workflow: commit, run with `--dry-run`, run, review `git diff`, build with Maven 4
(`mvn verify`), work through the WARNING lines of the summary.

## What it changes

Every change is logged with file, rule and reason; the summary lists every problem that needs manual work. Rule
sources (S-numbers) refer to [SOURCES.md](SOURCES.md). Full details, safety arguments and the features that were
deliberately not used are in [REPORT.md](REPORT.md).

**Required for Maven 4** (cannot be disabled): duplicate elements and declarations, invalid `combine.*` attributes,
model version 4.1.0 (+ namespace/schema), removed/deprecated model elements, `${pom.*}` and other legacy
expressions, `pre-*`/`post-*` phases, wrong parent `relativePath`, Maven 4 incompatible plugin versions,
`Automatic-Module-Name` with dashes, Nashorn for antrun JavaScript, enforcer ranges that exclude Maven 4,
`.mvn/maven.properties` rename, well-known HTTP repositories, root marker, obsolete `.mvn/maven.config` options,
Maven Wrapper distribution (also the wrappers of subprojects that have their own). Also on by default (can be switched off with `--disable nohttp-allowlist`): the 4.1.0
POM namespace is added to the allowlist of project nohttp checkstyle configurations, which otherwise reject it.

**Modernizations** (on by default, each with an opt-out): `<subprojects>`, subproject discovery, inherited
coordinates, parent inference, reactor dependency version inference, Java release, Maven 4 default plugin versions
and plugin locking, flatten-maven-plugin removal (+ consumer POM flattening), UTF-8 encoding properties,
`bom` packaging.

**Checks** (report only): core/build extensions, Maven 3 encrypted passwords in project settings files, BOM
imports from the same reactor, profiles for JDKs < 17, `legacy` repository layout, non-UTF-8 files in filtered
resources, unresolvable inferred parents.

## Known limitations

* Parents and BOMs that come from a repository (not part of the project) are not downloaded or analysed: plugin
  versions or Java levels they define are not checked (a note says so; `mvnup check --plugins` with Maven 4 can
  analyse the effective POM).
* Only the reactor reachable from `<project-dir>/pom.xml` is migrated; POMs outside the directory are never touched,
  module paths with `${...}` are reported, not followed.
* Profile properties and properties of external parents are unknown to the property resolution, so such values are
  left alone (and reported where it matters).
* Removing an element leaves comments that described it, except inside containers that become empty.
* Conflicting duplicate plugin declarations are reported, not merged.
* `<sources>`, `-b concurrent`, `.mvn/maven.config` -> `maven-user.properties` and some other Maven 4 features are
  deliberately not applied (see REPORT.md, "Evaluated and not used").
* The DTD entities of a POM with an internal `DOCTYPE` subset are not expanded (practically never used in POMs).

## Repository layout

```
migrate_v1.java          Phase 1: the complete tool in one file
migrate_v2.java          Phase 2 launcher: compiles v2/src/main/java in memory and runs it
v2/                      Phase 2 sources, unit tests and the development build (pom.xml, checkstyle.xml)
tests/RunFixtures.java   end-to-end fixture runner for both versions (also runs real Maven builds)
tests/fixtures/<name>/   input/ (Maven 3 project), expected/ (golden result), expected-log.json, ...
docs/ARCHITECTURE.md     design, data flow, how to add/change/remove a rule, JSON schema
AGENTS.md                instructions for AI coding agents
SOURCES.md               every source used, per rule
REPORT.md                language decision, changes, limitations, evaluated features, assumptions
```

## Language decision

Short version (the full comparison is in [REPORT.md](REPORT.md#1-language-decision)): **Java**, run from source.

| Candidate | Available with only OS + JDK? | Lossless XML editing | Verdict |
|-----------|-------------------------------|----------------------|---------|
| **Java single-file source launch** (JEP 330, JDK 11+) | Yes, on every OS: Maven 4 needs a JDK anyway | Not with DOM/SAX (they rewrite the XML, verified, S13), but a small offset-preserving tokenizer is ~400 lines of plain Java | **Chosen** (v1: one file; v2: a launcher that compiles the package in memory, because multi-file launch needs JDK 22, S16) |
| Bash / POSIX shell | Linux/macOS yes, Windows no (without Git Bash/WSL) | No XML parser at all; sed/awk edits are not structure-aware | Rejected |
| PowerShell | Windows yes; Linux/macOS only after installing pwsh | `[xml]` round trip normalises whitespace/attributes | Rejected |
| Python 3 | Not on Windows by default, not guaranteed on CI images | ElementTree drops comments, the XML declaration and CDATA and renames namespaces (verified, S13); lxml needs pip | Rejected |
| Node.js, Groovy, Kotlin script, JBang | Need an extra runtime/compiler download | Libraries needed | Rejected |
| `mvnup` (ships with Maven 4) | Needs Maven 4 installed | Lossless (DomTrip library) | Not chosen as *the* tool: narrower rule set, some unsafe inferences (see REPORT.md); recommended as a second opinion |
| OpenRewrite (rewrite-maven-plugin) | Needs Maven + plugin and recipe downloads | Lossless | Rejected: not zero-install (its Maven 4 coverage was not evaluated) |

The tool assumes **JDK 17+** is installed and on the `PATH` (`java`). Trade-off: a JDK, not a JRE, is required and
the first start takes ~1-2 s for in-memory compilation. If a guaranteed Python with lxml (or a Maven 4 installation)
were available everywhere, a script around those would be shorter; with "OS + JDK only" Java is the only choice
that works identically on Windows, Linux and macOS.

## Development setup (not needed to run the tool)

Requirements: JDK 21+ (Error Prone and Checkstyle need it; the code still targets Java 17) and Maven 4.0.0-rc-7
(the dev build itself uses POM model 4.1.0).

```
mvn -f v2 verify                 # unit tests, end-to-end fixture tests, Error Prone + NullAway (-Werror),
                                 # Checkstyle and Spotless checks
mvn -f v2 spotless:apply         # format (palantir-java-format)
java tests/RunFixtures.java --script migrate_v1.java --compare-with migrate_v2.java
                                 # both versions on all fixtures, byte-identical results and logs
java tests/RunFixtures.java --script migrate_v2.java --maven3 <maven-3.9-home> --maven4 <maven-4-home>
                                 # also build every fixture with real Maven before/after
java tests/RunFixtures.java --update      # regenerate golden files (review the diff!)
```
