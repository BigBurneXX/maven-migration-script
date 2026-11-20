# Report: spring-petclinic

## 1. Summary

| | |
|---|---|
| Project | `spring-petclinic` (single module, Spring Boot 4.1.0 parent), start commit `6f344b3` |
| Date | 2026-11-19 |
| Target Maven version | 4.0.0-rc-7 (script commit `0d85cfc`) |
| Script changes | 6 (1 new fix rule, 5 engine fixes), listed in section 3 |
| Final result | **Maven 4 build green** (`mvnw.cmd verify`, JDK 17). Second run is a no-op; only in-scope files changed; `--verify`: 0 unexplained differences |
| Remaining Maven-related warnings | Plexus `@Component` in maven-checkstyle-plugin 3.6.0 and git-commit-id-maven-plugin 9.2.0 (no release without it); prefix-file transfer from `jvnet-nexus-releases` (expired TLS certificate of maven.java.net). Details in section 5 |
| Open after three attempts | none |

Migrated files: `pom.xml` (model 4.1.0, `root="true"`, UTF-8 properties removed, pluginManagement for enforcer 3.7.0,
compiler 3.16.0, surefire 3.6.1, cyclonedx 2.9.3), `.mvn/wrapper/maven-wrapper.properties` (rc-7 plus SHA-256), and
`src/checkstyle/nohttp-checkstyle.xml` (scoped fix, see 3.1).

## 2. Baseline

- Build command: `mvnw.cmd verify` (CI `.github/workflows/maven-build.yml`: `./mvnw -B verify`, matrix Java 17), JDK
  17.0.2. Flags as prescribed. The script names minimum build JDK 17, so no JDK switch was needed.
- Maven 3.9.16 (project wrapper): **BUILD SUCCESS**, 61 tests, 2 skipped (MySQL Testcontainers, no Docker). Pre-existing
  warnings: surefire 3.5.6 `systemProperties` deprecated (from Boot's managed configuration), CycloneDX schema
  `Unknown keyword` (2).
- Test suite before the first change: the suite in the test folder targeted an earlier script generation (default
  package, `--maven3-cmd`, exit 3) and failed completely (0/73). It was adapted (harness v2, section 3.7), and all
  goldens were re-blessed with the **unchanged** script. Result on the unchanged script: 66 passed, 6 failed (three
  NoHttp fixtures fail the Maven 4 build, `plexus-plugins` prints `@Component`, `kitchen-sink` keeps
  `-XX:MaxPermSize` in `--no-build` mode, malformed-POM error does not name the file).

## 3. Script changes

### 3.1 New fix rule `nohttp-model-namespace` (T2)

- **Symptom** (module `spring-petclinic`, validate phase):
  `[ERROR] pom.xml:[2,18] (extension) NoHttp: http:// URLs are not allowed but got 'http://maven.apache.org/POM/4.1.0'`
  then `maven-checkstyle-plugin:3.6.0:check (nohttp-checkstyle-validation) ... You have 2 Checkstyle violations`.
- **Root cause:** `model-version-4.1.0` writes the 4.1.0 namespace. NoHttp's built-in allowlist contains
  `^http://maven\.apache\.org/POM/4\.0\.0.*` but no 4.1.0 entry in any release (latest 0.0.11), and Maven 4 accepts
  no `https://` namespace. No rule handled it.
- **Change:** new `FixRule` `NoHttpModelNamespaceRule` (kind `SCOPED_FIX`), registered before
  `PluginVersionSearchRule`; sources `Sources.NOHTTP_CHECK`, `Sources.NOHTTP_ALLOWLIST`. It reacts only to a
  trial-build problem containing "NoHttp" and the 4.1.0 namespace. It locates the Checkstyle file through the
  `configLocation` of reactor plugins depending on `io.spring.nohttp` (resolved against the POM directory, `${basedir}`
  supported). To each `NoHttpCheck` module without an `allowlist`/`whitelist` property it adds
  `<property name="allowlist" value="^http://maven\.apache\.org/POM/4\.1\.0.*"/>` (indentation and line separator of
  the file).
- **Why general:** fires only when NoHttp rejects exactly that namespace in a trial build. The pattern mirrors
  NoHttp's own 4.0.0 entry, and the property is added to the built-in list, so nothing else the check reports changes.
  Inline allowlists, URLs, classpath or external configurations are left alone and the failure stays unresolved.
- **Effect on earlier projects:** projects whose POMs are scanned by NoHttp now get the allowlist line in their
  Checkstyle file instead of a failing build. Others: none.
- **Sources:** NoHttp `NoHttpCheck.java` and `allowlist.txt` at tag 0.0.11, plus the 0.0.11 jar bytecode
  (authoritative, SOURCES #46).
- **Verified:** unit tests `NoHttpRuleTests` (23 checks: self-closing module LF/2 spaces, CRLF/tabs with existing
  children, `${basedir}`, inline allowlist untouched, unrelated problems, no NoHttp dependency, external locations,
  second pass finds nothing). Fixtures `nohttp-pom-namespace`, `nohttp-config-crlf-tabs` (build mode: fail before,
  pass after), negative `nohttp-existing-allowlist`, `checkstyle-without-nohttp`.

### 3.2 Baseline problems parsed with the trial build's plugin prefixes (T5)

- **Symptom:** second run not a no-op: `[plugin-version-search] pom.xml: pluginManagement:
  org.cyclonedx:cyclonedx-maven-plugin 2.9.3 ... [fixes: warning ... Unknown keyword meta:enum ...]`, although the
  same warnings are in the baseline.
- **Root cause (engine):** the baseline computes an effective POM only with `--verify`. Without it, LogParser names a
  plugin outside `org.apache.maven.plugins` `prefix:cyclonedx`, while trial builds name it by GA, so key and plugin
  never match and a pre-existing warning is "fixed" by an upgrade.
- **Change:** `TrialSettings` carries the baseline `BuildResult`. `ProblemTriage.baselineProblems` re-parses its log
  with the trial model's prefixes, completed by the baseline's own (cached per prefix map).
- **Why general:** only adds prefix information; with no trial model or no baseline the old list is used.
- **Effect on earlier projects:** runs without `--verify` no longer upgrade non-Apache plugins for warnings that the
  Maven 3 baseline already prints (golden changes: `plexus-plugins-current` exit 1 → 0; the CycloneDX warnings are now
  pre-existing).
- **Source:** own code analysis plus reproduction; no external source needed.
- **Verified:** `BaselinePrefixTests`; fixture `foreign-plugin-preexisting-warning` (old script upgraded
  echo-maven-plugin 2.0.0 → 2.1.0 for a warning Maven 3 prints too; new: pre-existing, exit 0).

### 3.3 Plugin validation report made visible and parsed (T3)

- **Symptom** (Maven 4 build, VERBOSE): `Mojo EXTERNAL issue(s): ... Plugin uses Plexus Component requirements
  (@Component annotation)` for enforcer 3.6.3, compiler 3.15.0, cyclonedx 2.9.1, surefire 3.5.6, checkstyle 3.6.0,
  git-commit-id 9.2.0. The script's summary listed none of them.
- **Root cause (engine):** trial builds ran with the default validation level `INLINE`, which prints no end-of-build
  report and no EXTERNAL issues. The fix loop never saw them. In addition, `detachSharedWarnings` would merge the
  identical text of several plugins into one plugin-less warning.
- **Change:** `BuildRunner.PLUGIN_VALIDATION` (`-Dmaven.plugin.validation=VERBOSE`, before the user's build args).
  `LogScan.onValidationReport`/`onValidationItem` with patterns in `LogText` turn each report issue into a warning of
  the listed plugin (key prefix `LogText.VALIDATION_KEY`, excluded from shared-warning merging). The existing
  `plugin-version-search` then picks the lowest release line without the issue.
- **Why general:** report format of `DefaultPluginValidationManager`, identical in Maven 3.9.16 and 4.0.0-rc-7, so
  baseline and trial issues compare by the same key. Projects without validation issues are unaffected.
- **Effect on earlier projects:** projects with Plexus-based plugins now get upgrades where a Plexus-free release exists,
  and an unresolved warning where none does (golden changes: `plexus-plugins` upgrades enforcer 3.7.0, surefire 3.6.1,
  cyclonedx 2.9.3; `checkstyle-without-nohttp` and `nohttp-existing-allowlist` now report checkstyle 3.6.0 as unresolved).
- **Sources:** rc-7 `PluginDescriptorRequirementsValidator` and `DefaultPluginValidationManager`, 3.9.16
  `DefaultPluginValidationManager` (authoritative, #43-#45); plugin descriptors from Central (#47).
- **Verified:** `ValidationReportTests`; fixture `plexus-plugins` (forbid `Plexus Component requirements`: failed before,
  passes after) and negative `plexus-plugins-current`.

### 3.4 Problem stays with the fix target whose candidate is under trial (T3, wrong edit)

- **Symptom:** after 3.3, git-commit-id was upgraded 9.2.0 → 10.0.1 and listed as "fixed", although 10.0.1 still has
  the Plexus requirement and the same warning was listed as unresolved.
- **Root cause (engine, pre-existing):** while the newest version was under trial, `PluginVersionSearchRule` had no
  further candidate, so `ProblemTriage.targetFor` put the still-reported problem into a new `problem:` target; the
  judge saw no remaining problem for the plugin target and accepted the attempt.
- **Change:** `targetFor` first returns an existing target with a candidate under trial (`tentative >= 0`) that already
  tracks the problem key.
- **Why general:** applies only during a trial; all other assignments are unchanged.
- **Effect on earlier projects:** an attempt at the newest version is no longer accepted when the problem persists;
  such plugins keep their version and the problem stays unresolved (golden change: `plexus-no-fixed-release` keeps
  9.2.0 instead of 10.0.1).
- **Source:** own code analysis (no external source).
- **Verified:** `FixTargetTests` (fails without the change); fixture `plexus-no-fixed-release`.

### 3.5 `--verify`: scratch paths and the super POM's central repository (T4)

- **Symptom:** `Verification (--verify): 8 difference(s), 5 not explained` - absolute scratch paths in
  git-commit-id/checkstyle/cyclonedx configuration, and `repositories:central: https://repo.maven.apache.org/maven2 ->
  null` (twice). Note: the prompt's T4 names exit code 4, which this script never uses (0/1/2); the stated meaning,
  unexplained differences, applied.
- **Root cause (engine):** effective POMs were read without replacing the scratch directory (logs already were); rc-7's
  super POMs declare no repositories while Maven 3.9's declares `central`.
- **Change:** `BuildRunner.withoutScratch` replaces the scratch directory (also its real path, both separators) by
  `${project.basedir}`. `EffectivePomComparison.CENTRAL_REMOVED` explains a `central` repository that disappears.
- **Why general:** effective-model paths are only read by `--verify` (plugins/dependencies maps carry no paths). Only
  `central` going from present to absent is explained; any other repository change stays a warning.
- **Effect on earlier projects:** `--verify` reports fewer false warnings; no file changes.
- **Sources:** rc-7 super POMs (#16, rechecked), 3.9.16 super POM (#48), both authoritative.
- **Verified:** `VerifyTests`; harness check "every --verify difference explained" on `multi-module` (fails with the
  old script on `central`).

### 3.6 Test-JVM stderr is test output (T3)

- **Symptom:** surefire 3.5.6's `@Component` warning stayed: the fix loop bundled it with `[WARNING] [stderr] OpenJDK
  64-Bit Server VM warning: Sharing is only supported ...` from the forked test JVM; the upgrade to 3.6.1 fixed the
  first, the second (flaky) remained, so the attempt was rejected.
- **Root cause:** Maven 4 logs everything written to `System.err` as `[WARNING] [stderr] ...`; Maven 3 printed the
  forked JVM's stderr without a level. The log parser counted it as a surefire warning.
- **Change:** `LogText.isToolOutput` also treats `[stderr] ` lines as tool output during surefire/failsafe executions
  (`Sources.STDERR_PREFIX`).
- **Why general:** only within test-plugin executions, where these lines are the tested code's stderr (test output
  per the specification); other plugins' stderr is still a warning.
- **Effect on earlier projects:** projects whose tests write to stderr no longer get surefire/failsafe attempts for it;
  real surefire problems are judged on their own.
- **Source:** rc-7 `LookupInvoker` lines 406-411 (authoritative, #49); reproduced (Maven 4 `[WARNING] [stderr]`, Maven
  3 plain line).
- **Verified:** `StderrTests`; fixture `test-jvm-stderr` (failed with the previous version: surefire stayed 3.5.6 with
  forbidden output; passes now with 3.6.1).

### 3.7 Common verification

- Migration cycle passes 1-9 (pass 4, 6 and 8 were stopped and repeated because the script changed). Final pass 9:
  reset and SHA-256 check ok, dry run, `--verify` (exit 1: unresolved issues of section 5), second run 0 changes and
  byte-identical, scope = 3 files, Maven 4 build green.
- Test harness v2 (`%USERPROFILE%\maven-migration-tests\run-tests.sh`): main class `migrate.Migrate`, `--maven3/--maven4`,
  exit 2 for dirty trees, `--no-build` goldens plus `build` fixtures with trial builds, JSON check tolerant of the dry
  run's diff output, relative scratch paths normalized. Old suite archived in `archive-v1/`. New unit test classes
  `UnitTests`, `NoHttpRuleTests`, `BaselinePrefixTests`, `ValidationReportTests`, `FixTargetTests`, `VerifyTests`,
  `StderrTests`; new fixtures `foreign-plugin-preexisting-warning`, `plexus-no-fixed-release`, `test-jvm-stderr`;
  existing nohttp/plexus fixtures switched to build mode. Fixtures needing the removed `--local-repo` option are
  skipped (`nohttp-external-parent`, `plexus-inherited`, `repo-parent`).
- Full suite on the final script: 86 passed, 11 failed. 9 failures were golden differences, each reviewed as intended
  (sections 3.1-3.6) and then re-blessed; the remaining 2 are pre-existing with the unchanged script (`kitchen-sink`
  Maven 4 validate, malformed-POM message). After re-blessing, the suite without Maven runs: 34 passed, 1 failed
  (the pre-existing malformed-POM check). All 7 unit-test classes pass (46 checks).
- Quality gate (`quality-gate-agents.sh`, compared with the unchanged script): google-java-format clean, javac
  `-Xlint:all -Werror` clean, Error Prone and PMD **no new findings**. Checkstyle: 2 new findings only under the
  test folder's older, stricter config (`OneTopLevelClass` for the new rule class, `BuildRunner.run` 62 > 60 lines);
  both are within the configuration documented in REPORT.md §10 (`OneTopLevelClass` off, method length 80). The gate
  configs in the test folder do not match the documented ones: the unchanged script itself has 101/260/31 findings.
- `--help` works; `--list-rules` does not exist in this script generation (exit 2, as before).

## 4. Documentation updated

- REPORT.md: fix-rule count 6 → 7; §4.2 rows `nohttp-model-namespace` and `plugin-version-search`; attribution notes
  (baseline prefixes, VERBOSE validation, stderr, fix-target judging, `--verify` normalization and `central`);
  coverage-matrix row for Plexus `@Component`; §7 row NoHttp + model 4.1.0; §8 plugins without a Plexus-free release.
- SOURCES.md: #16 extended; new #43-#49.
- README.md: "seven fix rules"; known limitations for NoHttp and Plexus `@Component` plugins.
- docs/ARCHITECTURE.md: `nohttp-model-namespace` named as a `SCOPED_FIX` rule that loads `FIX_ONLY` files.

## 5. Open points and observations

Remaining (outside the script's scope, reported by the script as unresolved):
- maven-checkstyle-plugin 3.6.0 and git-commit-id-maven-plugin 9.2.0 use Plexus `@Component`; no release is free of it
  (checkstyle latest 3.6.0; git-commit-id 10.0.0/10.0.1 still have it - tried and reverted).
- `Could not transfer metadata /.meta/prefixes.txt from/to jvnet-nexus-releases (https://maven.java.net/...)`:
  repository declared by `net.java:jvnet-parent:5` (a dependency's parent); the server's certificate expired on
  2026-04-01. Maven 4 (Resolver 2) fetches prefix files for every remote repository. Needs a mirror in `settings.xml`
  or the repository's owner; not fixable within the project.

Not acted on (no trigger):
- `[WARNING] [stderr] OpenJDK ... Sharing is only supported ...` and `Tests run ... Skipped` lines: test-JVM output.
- Pre-existing: surefire `systemProperties` deprecated (Boot's managed config), CycloneDX `Unknown keyword` (2).
- Test counts vary between builds (Postgres/MySQL Testcontainers classes depend on Docker availability).

Suggestions / observations:
- `package migrate;` (new in `0d85cfc`) breaks `java migrate.java` on JDK 22+ (JEP 458 source launcher requires the
  file to be in a `migrate/` directory): with the default `java` here (JDK 25) the script does not start
  ("end of path to source file does not match its package name"). README claims tests with JDK 25. All runs here used
  JDK 17. Not changed (no trigger on this project with the prescribed JDK).
- `--dry-run --format json` prints the unified diffs and a header on stdout before the JSON object, so stdout is not
  valid JSON; JSON is written in the platform charset (cp1252 on JDK 17).
- The effective POM is written to `<scratch>/target-effective-pom.xml`, inside the project copy, so basedir scanners
  (here NoHttp) also check it during trial builds. Harmless here; could be written outside the scratch copy.
- Validation-report problems use module `*`; `ProblemTriage.causedCandidates` therefore never counts them as caused by
  a change in another plugin.
- Pre-existing harness findings with the unchanged script: `kitchen-sink` keeps `-XX:MaxPermSize` in `.mvn/jvm.config`
  under `--no-build` (Maven 4 JVM does not start); a malformed POM aborts with exit 2 without naming the file.
