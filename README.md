# migrate.java — Maven 3 → Maven 4 project migration

`migrate.java` migrates any Maven 3 project (single- or multi-module, with or without `.mvn/`) to
**Apache Maven 4.0.0-rc-7** with **POM model 4.1.0**. It applies every change Maven 4 requires and every
optional Maven 4 feature that has a counterpart in the project, edits POMs without destroying formatting or
comments, and writes a `REPORT.md` that lists each change with its reason and source.

## Target version

| | |
|---|---|
| Maven | **4.0.0-rc-7** — the newest Maven 4 release on Maven Central. No 4.0.0 GA exists yet (checked 2026-11-20 against `org/apache/maven/apache-maven/maven-metadata.xml`); the release notes call rc-7 "the last before the Maven 4.0.0 GA release". |
| POM model | 4.1.0 (`http://maven.apache.org/POM/4.1.0`) |
| Maven-4 plugins used | `maven-compiler-plugin` 4.0.0-beta-5, `maven-install-plugin`/`maven-deploy-plugin` 4.0.0-beta-3 |

All versions live in section 1 (`Target`) of `migrate.java`; retargeting (e.g. to 4.0.0 GA) means editing that
section and re-checking the rules listed in `SOURCES.md` → *Experiments*.

## Prerequisites

- A JDK **17 or newer** (Maven 4 itself requires Java 17). Nothing else: no Maven, no internet access, no
  libraries. The script was developed and verified with OpenJDK 17.0.2.
- To *build* the migrated project you need Maven 4.0.0-rc-7 (or the Maven Wrapper, which the script points to
  rc-7).

## Usage

```
java migrate.java [options] <project-dir>
```

| Option | Effect |
|---|---|
| `--dry-run` | Run every rule but write nothing; the complete report is printed to stdout. |
| `--quiet` | Do not print the one-line summary after a successful run. |
| `--help`, `-h` | Print usage. |
| `--version` | Print the target Maven version. |

`<project-dir>` must contain a `pom.xml`. The script discovers the build from there: `<modules>`/`<subprojects>`
(including those declared in profiles), automatically discovered subprojects (4.1.0 POMs), and parent POMs
inside the directory reached via `relativePath`. POMs not part of the build (for example `src/it/**` invoker
projects or archetype resources) are not touched.

Exit codes: `0` success (also when nothing had to change), `1` usage error, `2` migration error — in that case
**no file was modified**.

Typical workflow:

```
java migrate.java --dry-run path/to/project   # review the plan
java migrate.java path/to/project             # apply; read path/to/project/REPORT.md
cd path/to/project && mvn verify              # with Maven 4.0.0-rc-7
```

Running the script again on a migrated project changes nothing (it prints "Nothing to migrate" and leaves the
existing `REPORT.md` untouched).

## What it changes

42 rules run in a fixed order (see the registry in `migrate.java`, section 3). In short:

- **`.mvn` configuration:** Maven Wrapper → rc-7 (URL and checksum), both the root wrapper and the wrappers of
  subprojects in the build that can be built on their own (`<subproject>/.mvn/wrapper/maven-wrapper.properties`,
  e.g. for CI jobs that run `cd module && ./mvnw verify`); `.mvn/maven.config` options removed or renamed
  in Maven 4 (`--debug`→`--verbose`, `-gs`→`-is`, `-gt`→`-it`, `-cpu`/`-npu`/`-up`/`-npr`/`-llr` dropped); `-D`
  user properties → `.mvn/maven-user.properties`; deprecated `.mvn/maven.properties` merged into it;
  incompatible core extensions (os-maven-plugin → Nisse, Develocity removed).
- **Maven 4 compatibility fixes:** duplicate elements/dependencies/plugins, invalid `combine.*` attributes,
  `${pom.*}`/`${version}`/`${basedir}` (→ `${project.basedir}`, except in `<activation><file>`)/
  `${session.executionRootDirectory}`/`${maven.multiModuleProjectDirectory}`,
  root-directory plugin workarounds → `${project.rootDirectory}`, wrong parent `relativePath`, `http://`
  repositories, `pre-*`/`post-*` phases → `before:`/`after:`, enforcer ranges excluding Maven 4, deprecated model
  elements, binary files in filtered resources, invalid `Automatic-Module-Name`, Nashorn for antrun JavaScript.
- **Plugins:** minimum Maven 4 compatible versions (mvnup table), Maven 4 compiler/install/deploy plugins,
  locked default lifecycle plugin versions, toolchains for retired Java levels, compiler 4 parameter changes,
  `annotationProcessorPaths` → `processor` dependencies, `installAtEnd`/`deployAtEnd=true` removed,
  flatten-maven-plugin removed where it only resolved CI-friendly versions.
- **Model 4.1.0 features:** model version/namespace, `root="true"`, `<subprojects>`, Java release →
  `<sources><source><targetVersion>`, source/test/script directories and resources → `<sources>`, `bom`
  packaging, `<activation><packaging>`, parent/groupId/version/dependency inference, removal of redundant
  managed dependencies and subproject lists, inferred `modelVersion`.
- **Build checks that see the new namespace:** when `maven-checkstyle-plugin` runs the nohttp `NoHttpCheck`
  (whose built-in allowlist knows only the 4.0.0 POM namespace), the pattern
  `^http://maven\.apache\.org/POM/4\.1\.0.*` is added to that check's `allowlist` property, in a Checkstyle
  config file inside the project (`configLocation`) or in inline `<checkstyleRules>`.
- **Advisories** (report only): constructs that need a human decision (system scope, LATEST/RELEASE, BOM imported
  from the same build, property expressions in subproject paths, …).

## Output

- Modified files, written atomically (staged next to the target, then moved), only inside `<project-dir>`.
- `<project-dir>/REPORT.md`: summary per rule, every change per file (rule, what, why, source), advisories that
  need manual follow-up, and the rules that found nothing to change. In `--dry-run` the same report goes to
  stdout. `http://` in table cells is written as `http&#58;//` (renders identically) so that URL scanners the
  project's own build runs over all files, such as nohttp, do not flag the report.

## Language decision

**Java 17, as a single-file source program** (`java migrate.java`, JEP 330).

- The only thing the environment guarantees is a standard OS plus JDK 17 — which Maven 4 itself requires. Java is
  therefore the one language that is certainly available on every machine that can build the migrated project.
  Shells differ between Windows and Unix, and Python, Groovy, Kotlin scripts or Node are not guaranteed.
- No build step and no dependencies: the JDK launches the source file directly; nothing is downloaded.
- Preserving formatting and comments needs a lossless XML editor. The JDK's DOM/StAX APIs normalize attributes,
  whitespace and the prolog, so the script contains a small parser that keeps every byte of untouched markup and
  verifies before editing that each POM round-trips exactly.
- No JDK newer than 17 is required (the script uses only Java 17 language features and APIs).

## Known limitations

- **No dependency resolution / no network.** Parents and BOMs outside the project directory are not resolved.
  Consequences: plugins inherited from an external parent are not upgraded and lifecycle plugin versions are not
  locked for such POMs (an advisory says so); `${...}` values defined only in external parents cannot be
  resolved (affected rules skip and advise).
- **Maven 4 betas.** Only plugins whose Maven 4 version delivers a Maven 4 feature are switched to a 4.x beta
  (compiler, install, deploy). `maven-jar-plugin` 4.0.0-beta-2 attaches the main artifact twice and
  `maven-source-plugin` 4.0.0-beta-1 fails with rc-7, so those (and resources/clean) stay on 3.x. With
  `maven-enforcer-plugin` 3.5.0 the 4.x install plugin fails; the script therefore raises enforcer to 3.6.0.
  Other old Maven 3 plugins in the same build could interact similarly with the 4.x install/deploy plugins.
- **Annotation processors** are converted to `<type>processor</type>` dependencies. With rc-7 + compiler
  4.0.0-beta-5 the *transitive* dependencies of such a dependency end up on the class path instead of the
  processor path, so processors with runtime dependencies (e.g. AutoService, Dagger) need those dependencies
  declared as `processor` too. Each conversion is listed as an advisory.
- **Profile activation.** Only `<property><name>packaging</name>` activations are converted (to
  `<activation><packaging>`). Other activations are not rewritten as `<condition>` because conditions resolve
  POM properties as well and have no `null` literal, so a 1:1 translation is not possible. A `pom`-packaged POM
  that uses the new activation gets `preserve.model.version="true"` (rc-7 refuses to install it otherwise), which
  makes its published POM readable for Maven 4 consumers only.
- **Resources** are not moved to `<sources>` when a parent and a child both declare them (Maven 3 replaced the
  inherited list, `<sources>` merge it) or when a profile declares them (profiles have no `<sources>`).
- **Subproject discovery:** removing a `<subprojects>` list makes the build order of subprojects *without*
  dependencies on each other follow the directory listing.
- **Java level:** when a subproject that has Java source directories declares no level (neither itself nor
  through its parents in the build), the former compiler 3.x default (Java 8) is made explicit in that
  subproject's inheritance root — not in an aggregator it does not inherit from. Subprojects without
  `src/main/java`/`src/test/java` (or a declared source directory) and `pom`/`bom` projects do not trigger it.
  With an external parent the parent's level is kept as is (decided per inheritance root).
- Property resolution is simplified (project properties, `.mvn` user properties, `project.*`; no profiles,
  settings or environment).
- Only the project directory is changed: `settings.xml`, `toolchains.xml`, CI pipelines, `MAVEN_OPTS` and the
  `mvnw` scripts themselves are not modified. Report plugins under `<reporting>` are not upgraded.
- **Subproject `.mvn` directories:** only their `wrapper/maven-wrapper.properties` is migrated. A subproject's own
  `.mvn/maven.config`, `.mvn/maven.properties` or `.mvn/extensions.xml` (used when it is built on its own) is
  not rewritten; the rules for those files read the root `.mvn` only.
- POMs that cannot be round-tripped byte-for-byte (unusual encodings) are refused, not edited. A comment directly
  above a removed element stays in place.
- **nohttp:** only Checkstyle configs that are files inside the project (or inline `<checkstyleRules>`) are
  edited; a config loaded from the class path or a URL, or one configured in an external parent, gets an
  advisory (class path/URL) or is not seen (external parent). Other URL scanners (e.g. the nohttp Gradle
  plugin or CLI) are not handled.
- The written files are each replaced atomically, but the set of files is not one transaction.

## Files

| File | Content |
|---|---|
| `migrate.java` | The script: target constants, rule registry, rules, engine, POM/XML helpers. |
| `SOURCES.md` | Every source used, plus the experiments run against Maven 4.0.0-rc-7. |
| `docs/ARCHITECTURE.md` | Design, data flow, and how to add/change/remove a rule (worked example). |
| `AGENTS.md` | Instructions for AI coding agents working on the script. |
