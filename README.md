# migrate.java: Maven 3 to Maven 4 migration script

`migrate.java` migrates a Maven 3 project to **Maven 4.0.0-rc-7**. It runs unattended and is reusable for any project.
It works in two steps:

1. **Apply** every Maven 4 change that fits the project. That covers the wrapper, `.mvn` configuration, model 4.1.0 and
   the features built on it, plus removing what Maven 4 makes unnecessary.
2. **Fix** every problem those changes cause. The project is built with Maven 4 in scratch copies, and each problem
   is fixed with the smallest change that works. Every attempt is recorded.

> **Target version: 4.0.0-rc-7 is a release candidate.** On the day the script was written (2026-11-18), no stable
> (GA) Maven 4 had been released. 4.0.0-rc-7 (2026-09-24) is the newest Maven 4 release
> ([download page](https://maven.apache.org/download.cgi), [history](https://maven.apache.org/docs/history.html)).
> The target is a single constant (`Target.MAVEN_VERSION`), printed in every run. To retarget the script to the GA
> release, update the `Target` and `Knowledge` sections and check the rules against the GA release notes
> (see [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md#retargeting)).

Other documents:
- [REPORT.md](REPORT.md): what is migrated and why, including the coverage matrix, mvnup comparison and plugin choices.
- [SOURCES.md](SOURCES.md): every source used.
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md): design, and how to add a rule.
- [AGENTS.md](AGENTS.md): guide for maintainers, human or AI.

## Prerequisites

| What | Why | Required? |
|------|-----|-----------|
| JDK 17 or newer (`java` on the PATH) | runs the script; Maven 4 itself needs Java 17 | yes |
| Network access to the project's repositories | wrapper and Maven 4 download, plugin version lookup, trial builds | for trial builds |
| Maven 3 (`mvn` on the PATH, or `--maven3`) | baseline build of the unmodified project, so the script knows which problems already existed | recommended; without it, the cause of each problem is reported as *unverified* |
| Git | refusal to run on a dirty working tree | optional; without a Git working tree there is nothing to check |

Nothing has to be installed or compiled. The script is a single Java source file started by the JDK's source launcher
([JEP 330](https://openjdk.org/jeps/330)) and uses only the JDK.

## Usage

```
java migrate.java [options] [project-dir]
```

`project-dir` defaults to the current directory. Examples:

```sh
java migrate.java --dry-run ~/src/my-project            # show what would change, as unified diffs
java migrate.java ~/src/my-project                      # migrate
java migrate.java --format json my-project > result.json
java migrate.java --verify --goals "verify" --build-args "-DskipITs" my-project
java migrate.java --no-build my-project                 # content rules only, no trial builds
```

| Option | Meaning |
|--------|---------|
| `--dry-run` | Do everything, including the trial builds, but write nothing to the project. Shows a unified diff of every planned change. |
| `--force` | Run even when the Git working tree has uncommitted changes. Without it the script refuses, so the migration can always be reviewed and reverted with Git. |
| `--format text\|json` | Format of the summary on stdout (default `text`). JSON has a stable schema (`schemaVersion` 1). |
| `--verify` | After migrating, compare the effective POMs from before (Maven 3) and after (Maven 4) semantically. Each difference is classified as *expected* (caused by a recorded change) or *warning*. |
| `--maven3 <cmd>` | Maven 3 command for the baseline and `--verify` (default: `mvn` on the PATH). |
| `--maven4 <cmd>` | Maven 4 command for `--verify` (default: the migrated project's `./mvnw`). |
| `--goals "<goals>"` | Goals of the baseline and trial builds (default `verify`). `install` and `deploy` are rejected: trial builds never install or deploy. |
| `--build-args "<args>"` | Extra arguments for baseline and trial builds, e.g. `"-DskipTests"` or `"-Pci"`. |
| `--jdk <path>` | A JDK installation to consider for trial builds; repeatable. JDKs are also found through `JAVA_HOME`, the PATH and `~/.m2/toolchains.xml`. |
| `--timeout <seconds>` | Timeout per build (default 3600). A timeout counts as a failed attempt. |
| `--no-build` | Run no builds. Only the content rules are applied, and the summary says that the result was not built. |
| `--settings <file>` | `settings.xml` with mirrors, credentials and proxies, read only (default `~/.m2/settings.xml`). |
| `--log-dir <dir>` | Directory for build logs (default `<system temp>/maven4-migrate-logs/<timestamp>`). |
| `--help` | Print the help text. |

**Exit codes:** `0` means migrated without unresolved issues. `1` means migrated, but unresolved issues remain (listed
in the summary). `2` means a usage error or a fatal error, in which case nothing was written.

### What the script writes

- **Inside the project:** every `pom.xml` of the reactor, `.mvn/**`, `mvnw` and `mvnw.cmd`. Other files are changed
  only to fix a migration problem, each with the smallest change that does not alter what the artifact does or what a
  test checks; examples are a CI workflow that would run Maven 3, or a Java version in a Dockerfile. All files are
  written once, at the end. Each file is written atomically through a temporary file in the same directory followed by
  a rename. Encoding, BOM, line endings, indentation and untouched text are preserved byte for byte.
- **Outside the project:** only scratch copies of the project in the system temp directory, the build logs, and
  Maven's own normal use of `~/.m2` during trial builds and `--verify` (local repository and wrapper downloads).
  `settings.xml`, `toolchains.xml` and parent POMs outside the project are only read, never written.

### Reading the summary

The summary (text or JSON) contains:
- the target Maven version;
- the **minimum build JDK**, with the reason for each requirement;
- the JDK used for trial builds;
- every **change**: rule id, file, what changed, why, source, and the build that confirmed it;
- every **unresolved issue**: what is broken, which changes caused it, every attempt and its result, and the
  consequence;
- the problems that were fixed;
- **pre-existing problems**: ones that the Maven 3 baseline shows too, which the script does not touch;
- optional suggestions;
- the `--verify` result;
- the files written (or that would be written);
- the location of every build log.

Running the script a second time on a migrated project makes no changes. The script is idempotent.

## How it works (short)

1. **Load** the reactor POMs, `.mvn/**` and the wrapper scripts into an immutable in-memory state. XML is held by a
   lossless parser that keeps the exact source text and edits by splicing text.
2. **Baseline:** build the unmodified project once with Maven 3 in a scratch copy.
3. **Apply** the 30 migration rules until none finds anything more to do (a fixpoint).
4. **Fix loop:**
   - Build the migrated state with Maven 4 through its wrapper, in scratch copies, with goals up to `verify`.
   - Turn the log into problems and separate the pre-existing ones out.
   - Ask the seven fix rules for candidates, such as plugin versions from `maven-metadata.xml` (lowest first), extension
     versions, or resource or manifest fixes.
   - Try at most 5 candidates per problem. Independent problems are fixed in the same trial build, and failed attempts
     are reverted.
   - Build results are cached by content hash. After the first build that resolved everything, builds run offline.
5. **Write** each file once, atomically. **Report.**

Details are in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Java versions

- **Minimum build JDK** = max(17, Maven 4.0.0-rc-7's requirement of 17, the `requiredJavaVersion` of every plugin and
  extension the migrated project uses). Plugin requirements come from the plugin descriptors.
- Where the project already declares a build JDK (enforcer `requireJavaVersion`), the minimum is written there.
  Otherwise it is only reported in the summary.
- The **compilation target** (`release`/`source`/`target`) is left unchanged unless the minimum build JDK can no longer
  compile for it. JDK 21+ cannot target 7 or lower, and JDK 17 cannot target 6 or lower. In that case it is raised to
  the lowest level that works, and the change is reported.
- If no JDK at or above the minimum is installed, the trial builds cannot run. The script then applies the content
  rules, reports the missing JDK, and exits with 1.

## Language decision

The specification allowed any language, but assumed only a standard OS plus JDK 17. The criteria were:

- runs with nothing but that, on Linux, macOS and Windows;
- edits XML without losing formatting;
- has a real type system and strict tooling for maintainability;
- handles HTTP, ZIP, processes and parallelism;
- is the language Maven maintainers read.

| Candidate | Runs with only OS + JDK 17 | Lossless XML editing | Types and static analysis | HTTP, ZIP, processes, parallelism | Verdict |
|-----------|-------------------------|----------------------|---------------------------|------------------------------------|---------|
| **Java 17 single-file program** (`java migrate.java`) | **yes**: the JDK's source launcher (JEP 330) compiles and runs it in one step | own small parser (the JDK's DOM/StAX/SAX lose formatting: attribute quotes and order, whitespace in tags, entities, the XML declaration) | **strong**: javac `-Xlint:all -Werror`, Error Prone, Checkstyle, PMD | `java.net.http`, `java.util.zip`, `ProcessBuilder`, `java.util.concurrent` | **chosen** |
| POSIX shell (sh/bash) + `mvnw.cmd` twin | no on Windows (no sh), and two implementations to maintain | sed/awk on XML is unreliable | none worth the name (shellcheck) | curl/unzip may be missing | rejected |
| Python 3 | no: not part of a standard Windows install, and the version varies on macOS/Linux | `xml.etree`/`minidom` lose formatting as well | optional (mypy) | yes | rejected (extra runtime) |
| Node.js / TypeScript | no: extra runtime, and TS needs a compile step and `npm install` | needs npm packages | strong (TS) | yes | rejected (extra runtime) |
| Kotlin script / Groovy / JBang | no: needs kotlinc, Groovy or JBang on top of the JDK | Groovy's XmlSlurper loses formatting | Kotlin strong, Groovy weak | yes | rejected (extra installation) |
| PowerShell | not on standard Linux/macOS | `[xml]` loses formatting | weak | yes | rejected |
| Java multi-file / jar with Maven build | needs a build or a binary in the repository | | strong | yes | rejected: not a single reusable `migrate.*` |

Java is also the language of Maven and its maintainers. Maven 4 itself uses the same technique: its `bin/mvn` runs
`JvmConfigParser.java` through the source launcher. The cost of the choice is a large single file of about 13,000
lines. It is kept navigable by `SECTION:` markers, one class per rule and a single registry
([docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)).

## mvnup decision

Maven 4 ships `mvnup`, its own upgrade tool. The specification allowed three options: (a) delegate to mvnup,
(b) reimplement its rules, or (c) combine the two. **This script reimplements mvnup's rules (option b)**, based on
mvnup's rc-7 source code (all 30 classes were read; see SOURCES.md #13). The reasons:

1. **mvnup damages formatting.** It rewrites the whole POM through its DOM library. On a sample project
   `mvnup apply --all` produced `<parent>\n</parent>` and dropped comments, while the specification requires edits that
   preserve formatting.
2. **It cannot plan.** mvnup writes in place, file by file, and not atomically. The script needs the result in memory
   for `--dry-run` diffs, for scratch-copy trial builds, and for a single atomic write at the end.
3. **It misses and breaks things the specification requires.** It does not rewrite `${pom.version}`, which rc-7 leaves
   uninterpolated without a warning. It does not add `root="true"` although its Javadoc claims to. It does not rewrite
   `${maven.multiModuleProjectDirectory}`. It moves the compiler level into `<sources><targetVersion>`, which
   maven-compiler-plugin 3.x silently ignores (the bytecode level changed from 11 to 8 in a test). It also pins plugins
   to the versions in its table, without checking whether they are needed.
4. **It cannot fix build problems.** mvnup only edits POMs. Section 6 of the specification requires building,
   diagnosing and retrying.

Every mvnup rule is covered and listed in [REPORT.md, "mvnup rules"](REPORT.md#mvnup-rules), including the rules
deliberately not applied and the reason for each.

## Known limitations

- **Release candidate:** see the note at the top of this file.
- **Develocity with maven-compiler-plugin 4:** the newest working Develocity extension (2.4.2) logs "Could not extract
  goal execution properties" for compiler 4 mojos. That compiler is required wherever `<sources>` declares a
  `targetVersion`. The issue is reported as unresolved (exit code 1); the build itself succeeds.
- **In-reactor BOM import:** importing a BOM that is built in the same reactor makes Maven 4 warn. Maven offers no
  alternative, so the warning is reported as unresolved.
- **NoHttp Checkstyle check:** NoHttp rejects the `http://` namespace of model 4.1.0. The script adds the 4.1.0
  allowlist pattern to the project's NoHttp Checkstyle file (`nohttp-model-namespace`), but not when the
  `NoHttpCheck` already has an inline `allowlist`, or when the configuration is not a project file; the failure is
  then reported as unresolved.
- **Plexus `@Component` plugins:** Maven 4 reports plugins that use Plexus Component requirements as a plugin
  validation issue (visible with `-Dmaven.plugin.validation=VERBOSE`, which trial builds use). Plugins are upgraded
  to the lowest release without it; where no release exists (on 2026-11-19 for example maven-checkstyle-plugin 3.6.0
  and git-commit-id-maven-plugin 10.0.1), the warning is reported as unresolved.
- **Profile `<modules>`** stay `<modules>`, because rc-7 cannot write consumer POMs with profile `<subprojects>`
  (REPORT.md).
- **Properties that are never defined** are not commented or removed, because they may come from the command line or
  CI. The trial build reports any that break.
- **Builds that need external services** (databases, Docker, credentials that are not in `settings.xml`) fail in the
  baseline as well. Their problems are classified as pre-existing and left untouched.
- **Windows file permissions:** `mvnw` is marked executable only on POSIX file systems. On Windows, Git keeps the mode
  of an existing `mvnw`. A newly created one must be marked once with `git update-index --chmod=+x mvnw` before it is
  committed.
- The script was tested on Windows 11 with JDK 17, 21 and 25, and on four test projects:
  - a legacy multi-module build;
  - a Spring Boot-style application;
  - a multi-module build with BOM, profiles and resources;
  - an edge-case project with extensions, antrun, os-maven-plugin, duplicate elements and CI files.
