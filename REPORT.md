# Migration report

This report explains what `migrate.java` changes, why, and on what evidence. Usage is in [README.md](README.md),
sources in [SOURCES.md](SOURCES.md), and the design in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md). Numbers such as
*S13* refer to rows of SOURCES.md.

Contents:
1. [Target version and Java](#1-target-version-and-java)
2. [Language decision](#2-language-decision)
3. [mvnup rules](#mvnup-rules)
4. [All changes the script makes](#4-all-changes-the-script-makes)
5. [Coverage matrix: every Maven 4 change and feature](#5-coverage-matrix)
6. [Plugin and extension version choices](#6-plugin-and-extension-version-choices)
7. [Problems caused by optional features](#7-problems-caused-by-optional-features)
8. [Cases not handled](#8-cases-not-handled)
9. [Verified by experiment](#verified-by-experiment)
10. [Tooling confirmation](#10-tooling-confirmation)
11. [Assumptions and judgment calls](#11-assumptions-and-judgment-calls)

## 1. Target version and Java

**Target: Maven 4.0.0-rc-7**, held in the constant `Target.MAVEN_VERSION`. On 2026-11-18 no stable Maven 4 existed:
the download page lists 4.0.0-rc-7 as "Preview" (S1), and the history calls it "not yet GA" (S2). The repository
metadata lists no newer 4.x (S4). The specification asks for "the latest stable Maven 4 version". Because none exists,
the newest release candidate was chosen, and that choice was confirmed with the user. The distribution checksum
(`Target.DISTRIBUTION_SHA256`) was computed from the downloaded file after its SHA-512 matched the official one (S5).

Constants derived from the target:

| Constant | Value | Source |
|----------|-------|--------|
| Model version / namespace | 4.1.0, `http://maven.apache.org/POM/4.1.0`, `https://maven.apache.org/xsd/maven-4.1.0.xsd` | S14 (`maven.mdo` of rc-7: 4.1.0 is the newest model; 4.2.0 does not exist in rc-7) |
| Java required by Maven | 17 | S1, S6 |
| Wrapper | 3.3.4, type `only-script` | S11, S12, S29 |
| Default lifecycle plugin versions | clean 3.5.0, compiler 3.16.0, deploy 3.2.0, ear 3.4.0, ejb 3.3.0, install 3.2.0, jar 3.5.1, plugin 3.16.0, rar 3.1.0, resources 3.5.0, site 3.22.0, surefire 3.6.0, war 3.5.1 | S17 |
| Compiler for `<sources>` | maven-compiler-plugin 4.0.0-beta-4 | S13 (mvnup), S28, experiment E3 |
| Nisse / Nashorn | 0.4.4 / 15.7 | S13 (mvnup) |

**Java determination (specification section 3).**
- The *minimum build JDK* is computed as max(17, Maven's own requirement of 17, the `requiredJavaVersion` of every
  plugin and extension used after migration).
- Plugin requirements come from each artifact's `META-INF/maven/plugin.xml`, read from the local repository after the
  trial build has resolved it (S27). They are not taken from mvnup's `minJdk` column, which is wrong for checkstyle
  (see the flagged claims in SOURCES.md).
- The value is written into existing enforcer `requireJavaVersion` rules by `enforcer-require-java`; otherwise it is
  only reported.
- The compilation target is raised only when the minimum build JDK cannot compile for it (`compiler-target-floor`,
  following `JdkSourceLevelSupport` of rc-7, S21). JDK 17–20 accept `--release` 7 and higher; JDK 21+ accept 8 and
  higher. The target is raised exactly to that lowest level.
- Levels are normalized to feature numbers, so `1.8` becomes `8`, because maven-compiler-plugin 4 reads `1.8` as
  release 1 (E4).

## 2. Language decision

See [README.md, "Language decision"](README.md#language-decision). The script is a Java 17 single-file program, started
with `java migrate.java`. It needs nothing beyond the JDK that Maven 4 needs anyway, has strong static tooling, and
Maven itself uses the same source-launch technique for `JvmConfigParser.java` (S19).

<a id="mvnup-rules"></a>
## 3. mvnup rules and how each is covered

**Decision: option (b), reimplement.** The reasons are in [README.md, "mvnup decision"](README.md#mvnup-decision).
Everything mvnup does in rc-7 was read from its source: all 30 classes under
`impl/maven-cli/.../mvnup/goals/` (S13). `mvnup apply --all` was also run on a sample project to compare (E9).

| mvnup strategy / step | What it does | Covered by | Deviation and reason |
|-----------------------|--------------|------------|----------------------|
| `ModelUpgradeStrategy` (namespace, schemaLocation, modelVersion) | upgrades to 4.1.0 | `model-version-4.1.0` | none |
| `ModelUpgradeStrategy` (modules) | `<modules>` → `<subprojects>` | `modules-to-subprojects` | profile-level lists are kept as `<modules>`, because rc-7 cannot downgrade such a consumer POM (E6) |
| `ModelUpgradeStrategy` (phases) | `pre-*`/`post-*` → `before:*`/`after:*` | `lifecycle-phase-aliases` | none |
| `InferenceStrategy` (limited/full parent inference) | removes the child's groupId/version, and the reactor parent's GAV | `parent-inference` | the GAV is removed only when the parent POM at `relativePath` has exactly those coordinates |
| `InferenceStrategy` (dependency inference) | removes versions of reactor dependencies | `reactor-dependency-versions` | removed only when the version resolves to the subproject's version |
| `InferenceStrategy` (dependency inference redundancy) | removes managed reactor entries | `reactor-managed-dependencies` | entries with scope, type, classifier or exclusions, and BOMs, are kept |
| `InferenceStrategy` (subprojects inference) | removes lists equal to the discovered subdirectories | `subproject-discovery` | none |
| `InferenceStrategy` (model version inference) | removes `<modelVersion>` | `model-version-inference` | none |
| `CompatibilityFixStrategy` (combine.children/self) | fixes invalid values | `invalid-combine-attributes` | invalid values are removed, which is what Maven 3 effectively did. The mvnup docs say `override` becomes `merge`, but its code removes (flagged in SOURCES.md) |
| `CompatibilityFixStrategy` (repository `${basedir}`) | `${basedir}` → `${project.basedir}` in repository URLs | `deprecated-expressions` | none |
| `CompatibilityFixStrategy` (deprecated `${version}` etc.) | `${version}`/`${groupId}`/`${artifactId}` → `${project.*}` | `deprecated-expressions` | extended to `${pom.*}`, `${maven.multiModuleProjectDirectory}` and `${executionRootDirectory}`, which mvnup misses (E1, E9) |
| `CompatibilityFixStrategy` (parent relativePath) | fixes paths to missing POMs | `parent-relative-path` | none |
| `CompatibilityFixStrategy` (undefined properties) | comments out dependencies and repositories that use undefined properties | **not applied** | the property may be defined on the command line, in `settings.xml` profiles or by CI, and commenting out would change what the build does. If it breaks under Maven 4, the trial build reports it |
| `DuplicateElementStrategy` | removes duplicate scalar elements (last wins) | `duplicate-elements` | none. mvnup's claim that Maven 3 accepts duplicates is wrong for 3.9.6 root POMs (E7); the rule is harmless |
| `DeduplicateDependenciesStrategy` | removes duplicate dependencies and plugins | `duplicate-declarations` | an earlier plugin declaration's unique children are merged into the kept one, as Maven 3 did (E8) |
| `EnforcerVersionRangeStrategy` | widens `requireMavenVersion` | `enforcer-require-maven` | the minimum is set to the target version, because model 4.1.0 needs Maven 4 |
| `PluginUpgradeStrategy` (PLUGIN_UPGRADES, PLUGIN_DEPENDENCY_UPGRADES, PLUGIN_MIGRATIONS) | upgrades plugins to minimum versions; migrates `org.scala-tools:maven-scala-plugin` | `known-plugin-minimums` | the checkstyle `minJdk` is not copied (flagged). Versions are only raised, never lowered |
| `PluginUpgradeStrategy` (effective-model analysis) | overrides plugins inherited from external parents | `inherited-plugin-minimums` | uses the effective POM of the first trial build |
| `ModuleNameFixStrategy` | fixes `Automatic-Module-Name` | fix rule `automatic-module-name` | applied only when a trial build fails on it |
| `NashornCompatibilityStrategy` | adds nashorn-core to antrun for JavaScript | fix rule `antrun-nashorn` | applied only when the build fails on it |
| `ResourceFilteringStrategy` | adds `nonFilteredFileExtensions` for binary files in filtered resources | fix rule `filtered-binary-resources` | applied only on a `MalformedInputException`, and only for extensions that actually occur |
| `SourceStrategy` | moves source directories and the compiler level into `<sources>` | `build-sources` + `compiler-for-sources` | mvnup moves the level into `<targetVersion>` but leaves compiler 3.x in place, which ignores it (E3). The script pins compiler 4.0.0-beta-4 wherever a `targetVersion` is written. Resources are migrated too |
| `ToolchainPluginStrategy` | adds maven-toolchains-plugin when the source level needs an old JDK | **replaced** by `compiler-target-floor` | specification section 3: the target is raised to the lowest level the build JDK supports, instead of requiring an old JDK through toolchains |
| `RepositoryHttpsUpgradeStrategy` | `http://` → `https://` in repository URLs | **suggestion only** (`http-repositories`) | not a Maven 4 change: Maven has blocked external HTTP repositories since 3.8.1 (S42), and the HTTPS server may differ |
| `AbstractUpgradeGoal`: create `.mvn` | avoids the root-directory warning | `maven-wrapper` (creates `.mvn/wrapper`) + `root-attribute` | none |
| `AbstractUpgradeGoal`: os-maven-plugin → Nisse | replaces the extension and adds `-Dnisse.compat.osDetector` | `os-detector-to-nisse` | also handles os-maven-plugin declared as a build extension in a POM |
| `AbstractUpgradeGoal`: remove Develocity extension | removes it | fix rule `extension-version-search` | the lowest working version is searched first. Removal is the last resort (E5) |

## 4. All changes the script makes

The rule registry (`RuleRegistry` in `migrate.java`) has **30 migration rules**, applied to file content until nothing
changes, and **7 fix rules**, applied in reaction to trial-build problems. Every change the script makes carries its
rule id, rationale and source in the summary.

### 4.1 Migration rules

| Id | Kind | What | Why |
|----|------|------|-----|
| `maven-wrapper` | required | wrapper 3.3.4 `only-script`, `distributionUrl` for rc-7, `distributionSha256Sum` | the project is built with Maven 4 through the wrapper (migration guide step 2). Jar-based wrappers bypass Maven 4's `bin/mvn` (E2) |
| `maven-config-options` | required | `.mvn/maven.config`: removes `-cpu/-npu/-npr/-up/-llr`, `--debug` → `-X`, `-gs/-gt` → `-is/-it`; rewrites the file as UTF-8 | unknown options make Maven 4 fail at startup, and `--debug` now starts JDWP (S18, S19) |
| `jvm-config-syntax` | required | `.mvn/jvm.config`: tabs between arguments → spaces; reports `#` inside arguments | Maven 4's `JvmConfigParser` splits only on spaces and treats `#` as a comment (S19, E10) |
| `known-plugin-minimums` | plugin upgrade | raises plugins below mvnup's minimum to that minimum; migrates maven-scala-plugin | S13 |
| `inherited-plugin-minimums` | plugin upgrade | the same for plugin versions inherited from external parents (adds pluginManagement in the topmost local POM) | S13 |
| `os-detector-to-nisse` | plugin upgrade | os-maven-plugin → Nisse 0.4.4 plus `-Dnisse.compat.osDetector` | E11 |
| `invalid-combine-attributes` | required | removes invalid `combine.*` values | S13 |
| `duplicate-elements` | required | removes duplicate scalar elements, keeping the last | S13 |
| `duplicate-declarations` | required | removes duplicate dependencies and plugins | S7, S13, E8 |
| `deprecated-expressions` | required | `${pom.*}`, `${version}`/`${groupId}`/`${artifactId}`, `${basedir}` in repository URLs, `${maven.multiModuleProjectDirectory}` → `${session.rootDirectory}`, `${executionRootDirectory}` → `${session.topDirectory}` | S6, S7, E1 |
| `parent-relative-path` | required | points a broken `relativePath` at the reactor parent | S13 |
| `lifecycle-phase-aliases` | required | `pre-*`/`post-*` → `before:*`/`after:*` | S6 |
| `enforcer-require-maven` | required | `requireMavenVersion` → `[4.0.0-rc-7,)` | S7 |
| `model-version-4.1.0` | modernization | modelVersion, xmlns, schemaLocation → 4.1.0 | S6, S14 |
| `modules-to-subprojects` | modernization | top-level `<modules>` → `<subprojects>` | S7, E6 |
| `root-attribute` | modernization | `root="true"` on the root POM | S6 |
| `compiler-target-floor` | required | raises `release`/`source`/`target` that the build JDK cannot compile for | S21, S33 |
| `build-sources` | modernization | compiler level, `sourceDirectory`, `testSourceDirectory`, resources → `<build><sources>` | S7, S15 |
| `compiler-for-sources` | plugin upgrade | maven-compiler-plugin 4.0.0-beta-4 where a `targetVersion` is declared | E3 |
| `enforcer-require-java` | required | writes the minimum build JDK into `requireJavaVersion` | specification section 3 |
| `bom-packaging` | modernization | `pom` → `bom` packaging for pure BOMs | S6 |
| `parent-inference` | modernization | removes inherited coordinates and the reactor parent's GAV | S6 |
| `reactor-dependency-versions` | modernization | removes versions of dependencies on subprojects | S6 |
| `default-encoding-properties` | removal | removes UTF-8 encoding properties (Maven 4's super POM defaults) | S16 |
| `flatten-ci-friendly` | removal | removes flatten-maven-plugin in `resolveCiFriendliesOnly` mode | S6 |
| `reactor-managed-dependencies` | removal | removes dependencyManagement entries that only pin a subproject's version | S13 |
| `subproject-discovery` | removal | removes `<subprojects>` lists that equal the discovered directories | S6 |
| `model-version-inference` | removal | removes `<modelVersion>` (inferred from the namespace) | S13 |
| `http-repositories` | advice | suggests HTTPS for `http://` repository URLs; changes nothing | see section 3 |
| `ci-build-environment` | scoped fix | GitHub Actions workflows, `.gitlab-ci.yml`, `Jenkinsfile`, `Dockerfile`/`Containerfile`: raises the JDK to the minimum, `mvn` → `./mvnw`, the Maven image → `maven:4.0.0-rc-7-eclipse-temurin-<jdk>`, `--debug` → `-X` | prevents "Maven requires Java 17" and Maven 3 failing on 4.1.0 POMs; this is the smallest change (S31) |

### 4.2 Fix rules (scoped fixes, applied only when a trial build shows the problem)

| Id | Problem | Fix |
|----|---------|-----|
| `default-binding-versions` | Maven 4 warning "Version not locked for default bindings plugins" | pins exactly the version rc-7 uses, so the build does not change |
| `extension-version-search` | a core extension fails | lowest newer release line that works; Develocity is removed as the last resort |
| `filtered-binary-resources` | `MalformedInputException` while filtering | `nonFilteredFileExtensions` for the extensions that occur |
| `automatic-module-name` | invalid `Automatic-Module-Name` | dashes and other invalid characters become dots |
| `antrun-nashorn` | antrun `<script language="javascript">` fails on JDK 17 | adds `org.openjdk.nashorn:nashorn-core:15.7` as a plugin dependency |
| `nohttp-model-namespace` (scoped fix) | the NoHttp Checkstyle check rejects the `http://maven.apache.org/POM/4.1.0` namespace | adds `<property name="allowlist" value="^http://maven\.apache\.org/POM/4\.1\.0.*"/>` to each `NoHttpCheck` module without an inline allowlist in the project's Checkstyle file (`configLocation` of a plugin depending on `io.spring.nohttp`). It is the 4.1.0 counterpart of NoHttp's built-in 4.0.0 entry; the property adds to the built-in list (S46) |
| `plugin-version-search` | any plugin that fails or warns under Maven 4, including issues of the plugin validation report (e.g. Plexus `@Component`, S43) | candidates from `maven-metadata.xml`. The search tries the lowest newer release line first, then the highest, then bisects; each line's latest patch is used |

How a problem is attributed to the migration:
- The problem must not appear in the Maven 3 baseline. Matching is by key, or by message similarity of at least 0.6
  for warnings and failures. The baseline log is parsed with the plugin prefixes of the trial build's effective POM
  (completed by the baseline's own), so warnings of plugins outside `org.apache.maven.plugins` match even when the
  baseline produced no effective POM (without `--verify`).
- All builds run with `-Dmaven.plugin.validation=VERBOSE` (before the user's `--build-args`, which can override it),
  because the default level hides the EXTERNAL issues Maven 4 adds (S44). Each issue of the end-of-build report is a
  warning of the plugin it is listed under.
- Compiler and test output is not a Maven warning. This includes `[WARNING] [stderr] …` lines inside a surefire or
  failsafe execution: Maven 4 logs everything written to `System.err` with that prefix (S49), so the stderr of the
  forked test JVM, which Maven 3 printed without a level, would otherwise count as a plugin warning.
- A problem is not counted as caused by the migration if it appears only because the build now gets further.
- Bytecode levels of the produced classes are compared with the baseline, so a silently changed target is detected.
- A problem that is still reported while a candidate is being tried stays with the fix target of that candidate, so
  the attempt fails. (When the newest version is tried, the fix rule has no further candidate for the problem; it
  used to move to a new target, and the attempt counted as a fix.)

`--verify` compares the effective POMs after replacing each build's scratch directory with `${project.basedir}`, so
absolute paths in plugin configurations do not show up as differences. The `central` repository that only the Maven 3
effective POM lists is *expected*: rc-7's super POMs declare no repositories, Maven 3.9's declares `central` (S16, S48).

<a id="5-coverage-matrix"></a>
## 5. Coverage matrix: every Maven 4 change and feature

"Applied" means a rule changes projects that contain the construct. The specification allows exactly two reasons to
skip a feature: the project contains nothing the feature applies to, or the target version does not ship it. For
features without a project construct to replace, see assumption A1.

| Maven 4 change / feature | Status | Rule / reason | Source |
|--------------------------|--------|---------------|--------|
| Java 17 required to run Maven | applied | minimum build JDK, `enforcer-require-java`, `ci-build-environment`, `compiler-target-floor` | S1, S6 |
| Model 4.1.0 | applied | `model-version-4.1.0` | S6, S14 |
| Build POM / consumer POM split | automatic | Maven generates the consumer POM itself; nothing in the project replaces it | S6 |
| `preserveModelVersion` | nothing to apply | opt-in that publishes a 4.1.0 consumer POM. The project contains no construct it replaces (A1) | S14 |
| `root="true"` / `${project.rootDirectory}` | applied | `root-attribute`, `deprecated-expressions` | S6 |
| `<subprojects>` (replaces `<modules>`) | applied (top level) | `modules-to-subprojects`. The profile level is not shipped in a usable form by rc-7 (E6) | S7 |
| Subproject discovery | applied | `subproject-discovery` | S6 |
| Parent inference / `relativePath` default | applied | `parent-inference`, `parent-relative-path` | S6 |
| Versionless reactor dependencies | applied | `reactor-dependency-versions`, `reactor-managed-dependencies` | S6 |
| CI-friendly versions natively | applied | `flatten-ci-friendly` (removes the workaround) | S6 |
| `bom` packaging | applied | `bom-packaging` | S6 |
| Classified BOM import (`<classifier>` on import) | nothing to apply | new capability; no Maven 3 construct emulates it | S6 |
| `before:`/`after:` phases | applied | `lifecycle-phase-aliases` | S6 |
| `all`/`each` and other new lifecycle phases | nothing to apply | new hooks; existing bindings keep their phases | S6 |
| `<build><sources>` (unified sources, `targetVersion`) | applied | `build-sources`, `compiler-for-sources` | S7, S15 |
| Modular sources (`<module>` in `<source>`) | nothing to apply | applies only to multi-module JPMS source trees (module-source hierarchy). Converting a layout would move files, which is not a migration change (A2) | S14 |
| New dependency types (`classpath-jar`, `modular-jar`, `processor`, …) | not applied | judgment call A3: they are read only by the 4.x pre-release plugins, and the constructs they could replace (`annotationProcessorPaths`) are neither deprecated nor redundant in rc-7 | S6 |
| Profile activation `<condition>` / `<packaging>` | nothing to apply | existing `<property>`/`<file>`/`<jdk>`/`<os>` activations stay valid and are not deprecated (A1) | S6 |
| Super POM: UTF-8 default encoding | applied | `default-encoding-properties` | S16 |
| Super POM: pinned default plugin versions | applied | fix rule `default-binding-versions` (only when Maven 4 warns) | S17 |
| `${pom.*}` no longer interpolated; deprecated `${version}` etc. | applied | `deprecated-expressions` (E1) | S6 |
| Strict POM parsing (duplicates, invalid combine values) | applied | `duplicate-elements`, `duplicate-declarations`, `invalid-combine-attributes` | S13 |
| `pre-*`/`post-*` phases deprecated | applied | `lifecycle-phase-aliases` | S6, S7 |
| CLI changes (removed `-cpu/-npu/-npr/-up/-llr`, `--debug` = JDWP, `-gs/-gt` deprecated) | applied | `maven-config-options`, `ci-build-environment` | S18, S19, S22 |
| `jvm.config` parser | applied | `jvm-config-syntax` (E10) | S19 |
| `maven.config` read as UTF-8 | applied | `maven-config-options` re-encodes non-UTF-8 files | S18, S23 |
| `.mvn/maven-user.properties` / `maven-system.properties` | nothing to apply | new places for properties; nothing in Maven 3 projects is deprecated in their favour (A1) | S20 |
| Project-local `.mvn/settings.xml` | nothing to apply | new option; user `settings.xml` lies outside the project and is never written | S20 |
| Extension `<configuration>` in `extensions.xml` | nothing to apply | new capability; no Maven 3 construct emulates it | S14 |
| `--fail-on-severity`, `-P?optional` profiles, `mvnenc`, `mvnsh` | nothing to apply | command-line tools and options; `maven.config` uses none of them in a way Maven 4 rejects | S6, S18 |
| Resolver 2 / `PathConflictResolver` default | automatic | can change dependency resolution; the trial builds and `--verify` (dependency comparison) show the effects | S3, S20 |
| `installAtEnd`/`deployAtEnd` default true | not applicable to rc-7 | the claim holds only for the 4.x install/deploy plugins; rc-7 binds 3.2.0 (flagged) | S25, S26 |
| Plugins and extensions incompatible with Maven 4 | applied | `known-plugin-minimums`, `inherited-plugin-minimums`, `os-detector-to-nisse`, fix rules | S13 |
| Plugin validation: Plexus `@Component` requirements reported as EXTERNAL issue (new since 3.10.0/4; shown only with `maven.plugin.validation=VERBOSE`) | applied on warning | trial builds request the report; `plugin-version-search` picks the lowest release line without the issue; plugins with no such release are reported as unresolved | S43, S44, S45, S47 |
| Wrapper for Maven 4 | applied | `maven-wrapper` | S7, S11 |
| `requireMavenVersion` excluding 4 | applied | `enforcer-require-maven` | S7 |
| Removal of JDK Nashorn (via Java 17) | applied on failure | `antrun-nashorn` | S13 |
| Strict UTF-8 resource filtering | applied on failure | `filtered-binary-resources` | S13 |
| `Automatic-Module-Name` validation | applied on failure | `automatic-module-name` | S13 |
| HTTP repository blocking | suggestion | `http-repositories` (Maven 3.8.1 behaviour, not Maven 4) | S13, S42 |

## 6. Plugin and extension version choices

- **Policy:** a plugin is upgraded only if it is known to fail with Maven 4 (mvnup's table, S13) or fails or warns in a
  trial build. It goes to the lowest version that works. Within a release line, the latest patch is used only when it
  fixes a relevant bug. No plugin is ever downgraded.
- **Fixed choices**, held in the `Knowledge` section of the script:

| Artifact | Version | Reason |
|----------|---------|--------|
| maven-compiler-plugin | ≥ 3.11.0; **4.0.0-beta-4** where `<sources>` declares `targetVersion` | 3.x ignores `targetVersion` (E3). beta-1 and beta-2 fail on rc-7; beta-3, 4 and 5 work. beta-4 is mvnup's choice and within the working range |
| maven-shade-plugin | ≥ 3.5.0 | 3.2.4 fails with `NoSuchMethodError Plugin.getGoals()` (verified) |
| maven-surefire / failsafe / surefire-report | ≥ 3.5.2 | S13 |
| maven-enforcer-plugin | ≥ 3.5.0 | S13 |
| maven-resources-plugin | ≥ 3.3.1 (never the 4.0.0-beta-1 pre-release) | S13 |
| maven-jar / install / deploy / clean | ≥ 3.4.1 / 3.1.4 / 3.1.4 / 3.5.0; pre-releases moved to 4.0.0-beta-1/-2 | S13 |
| maven-war / ear | ≥ 3.4.0 | JDK 17 reflection limits (S13) |
| maven-checkstyle-plugin | ≥ 3.6.0 (no JDK 21 requirement) | S13, S27 |
| maven-toolchains-plugin | ≥ 3.2.0 | S13 |
| exec / flatten / jaxb2 / gmavenplus / scala / quarkus / bundle / bnd | mvnup minimums | S13 |
| extra-enforcer-rules (plugin dependency) | ≥ 1.4 | S13 |
| os-maven-plugin → Nisse | 0.4.4 | S13, E11 |
| nashorn-core | 15.7 | S13 |
| Develocity extension | lowest working release found by search (2.4.2 in tests) | E5 |
| Maven Wrapper | 3.3.4 (only-script) | current release; 3.3.0+ needed for script-only mode on Windows (S12) |

Versions chosen by the fix loop for a particular project appear in its summary, with every attempt.

## 7. Problems caused by optional features

| Feature | Problem | Handling |
|---------|---------|----------|
| `<sources>` with `targetVersion` | compiler 3.x silently compiles for its default level | `compiler-for-sources` pins compiler 4.0.0-beta-4. The bytecode check would catch any regression |
| compiler 4 | reads `1.8` as release 1 | levels normalized (E4) |
| `<sources>` in parent and child | sources merge per source, so a child's own main-java source loses the inherited `targetVersion` | the `targetVersion` is repeated in the child |
| compiler 4 + Develocity extension | Develocity 2.4.2 cannot introspect compiler 4 mojos | reported as unresolved (exit 1); the build succeeds |
| profile `<subprojects>` | consumer POM cannot be downgraded | kept as `<modules>` (E6) |
| `bom` packaging with an in-reactor import | Maven 4 warns about importing a BOM from the same reactor | reported as unresolved; Maven offers no alternative |
| removal of encoding properties | a parent outside the project may define another encoding | removed only when every inherited value is UTF-8 |
| model 4.1.0 namespace + NoHttp Checkstyle check scanning POMs | NoHttp rejects `http://maven.apache.org/POM/4.1.0` (its built-in allowlist covers only 4.0.0, S46); Maven 4 accepts no `https://` namespace | `nohttp-model-namespace` adds the 4.1.0 allowlist pattern to the project's Checkstyle file. A `NoHttpCheck` with an inline `allowlist`/`whitelist`, or a configuration outside the project, is not edited; the failure is then reported as unresolved |

## 8. Cases not handled

- Plugins whose failure under Maven 4 is not fixed by any release (all candidates fail): reported as unresolved with
  all attempts. The same holds for plugin validation issues such as Plexus `@Component` requirements when no release
  is free of them (e.g. maven-checkstyle-plugin 3.6.0 and git-commit-id-maven-plugin 10.0.1, the latest releases on
  2026-11-19, S47).
- Builds that need external services, credentials not in `settings.xml`, or interactive input: their failures also
  occur in the baseline and are reported as pre-existing.
- Parent POMs outside the project directory that would need changes. They are never written; their plugins are
  overridden locally (`inherited-plugin-minimums`), and anything else is reported.
- A `#` inside a `jvm.config` argument cannot be expressed for Maven 4's parser; it is reported.
- CI systems other than GitHub Actions, GitLab CI, Jenkins and Docker/Containerfiles are not edited, and neither are
  JDK pins such as `.sdkmanrc` or `.java-version`.
- `-emp`/`-ep` (password encryption, moved to `mvnenc` in Maven 4) are commands, not configuration. If they appear in
  `.mvn/maven.config`, Maven 4 fails at startup and the failure is reported, but the script does not fix it.
- Projects that need a JDK older than 17 at *runtime of the build*, for example tests that require Java 8 APIs: the
  target is raised as little as possible, but tests that check the JDK version itself are not changed.
- Undefined property expressions (see section 3).

<a id="verified-by-experiment"></a>
## 9. Verified by experiment

All experiments ran on 2026-11-18/19 on Windows 11 with Maven 3.9.6, Maven 4.0.0-rc-7 (S5), JDK 17.0.2, 21.0.1 and 25.
Small sample projects were built in the scratch directory.

| # | Claim | Result |
|---|-------|--------|
| E1 | rc-7 interpolates `${pom.version}` | **No**: it is left as the literal text `${pom.version}`, without a warning. `${version}` still works but is deprecated |
| E2 | the jar-based wrapper 3.1.1 can start rc-7 | it starts rc-7 but bypasses `bin/mvn`, so `jvm.config` parsing and the script options `--enc`, `--up`, `--debug` are lost. Hence the switch to `only-script` |
| E3 | maven-compiler-plugin 3.x honours `<sources><targetVersion>` | **No**: it produced Java 8 bytecode instead of 11. Compiler 4.0.0-beta-1 and beta-2 fail on rc-7; beta-3, 4 and 5 work |
| E4 | compiler 4 accepts `1.8` | **No**: it is read as release 1, so levels are normalized to `8` |
| E5 | Develocity extension under rc-7 | 1.21.6 to 2.3.4 report internal errors. 2.4.2 works, but logs "Could not extract goal execution properties." for compiler 4 mojos |
| E6 | profile-level `<subprojects>` | rc-7 warns that the consumer POM "cannot be downgraded to model version 4.0.0" |
| E7 | Maven 3 accepts duplicate scalar elements | **No** for 3.9.6 root POMs (`Duplicated tag: 'name'`) |
| E8 | Maven 3 semantics of duplicate declarations | effective POMs show that the last dependency wins and duplicate plugins are merged into the last one |
| E9 | `mvnup apply --all` on a sample | it damaged formatting (`<parent>\n</parent>`, lost comments) and missed `${pom.version}`, `root="true"` and `${maven.multiModuleProjectDirectory}` |
| E10 | rc-7 `jvm.config` parsing | `#` starts a comment anywhere; only spaces separate arguments |
| E11 | os-maven-plugin under rc-7 | prints "[WARNING] Failed to inject repository session properties."; Nisse with the compat flag works |
| E12 | `maven:4.0.0-rc-7-eclipse-temurin-{17,21,25}` images | exist on Docker Hub (S31) |
| E13 | checkstyle 3.6.0 Java requirement | its descriptor says `requiredJavaVersion` 1.8, not 21 |
| E14 | in-reactor BOM import | rc-7 warns, and no POM change avoids it |
| E15 | end-to-end | four test projects (legacy multi-module, Spring Boot style, multi-module with BOM/profiles/resources, edge cases with extensions/antrun/os-maven-plugin/duplicates/CI files):<ul><li>each migrated project builds offline with its own `./mvnw verify`;</li><li>a second run makes zero changes and leaves every file byte-identical;</li><li>exit codes are as expected (1 only for the two known unresolvable warnings above).</li></ul> |

## 10. Tooling confirmation

The delivered `migrate.java` was checked with the strictest available configuration (development-only, not delivered):

- **javac** (JDK 17): `-Xlint:all -Werror`, with 0 warnings.
- **Error Prone 2.53.0**: all checks enabled, including all disabled-by-default checks, as warnings that `-Werror` turns
  into errors. The result is **0 findings**. The following checks are switched off, each for a reason:
  - `MultipleTopLevelClasses`, `ClassName`, `PackageLocation`: the deliverable is a single source file
    (`migrate.java`) run by the source launcher.
  - `TraditionalJavadocToMarkdown`: Markdown Javadoc needs JDK 23, and the script must run on JDK 17.
  - `ReturnMissingNullable`, `ParameterMissingNullable`, `FieldMissingNullable`, `AddNullMarkedToClass`: these need a
    nullness-annotation library, and the script has no dependencies.
  - `StringSplitter`, `ImmutableMemberCollection`: their fixes need Guava.
  - `SystemOut`: printing the summary is the script's job.
  - `Var`, `Varifier`: opposite style preferences for local variables; the code follows neither consistently enough.
  - `UnnecessaryFinal`: contradicts Checkstyle's `VariableDeclarationUsageDistance`, where `final` marks a value
    captured before later state changes.
  - `Java8ApiChecker`: the script targets Java 17.
- **Checkstyle 14.4.0**: a Google-style configuration with 4-space indentation and line length 120. Javadoc is
  required on every type and every non-private method. Complexity limits are cyclomatic complexity 15 and method
  length 80. The result is **0 violations**. Deviations from `google_checks.xml`: `OuterTypeNumber` and
  `OneTopLevelClass` are off (single file), and `OperatorWrap` excludes the enhanced-for colon, which
  google-java-format keeps at the end of the line.
- **PMD 7.29.0**: all categories, with listed exclusions, each documented in the ruleset. Examples: `OnlyOneReturn`,
  `CommentDefaultAccessModifier` (package-private is the default in a single file), `AvoidFieldNameMatchingMethodName`
  (record-style accessors). The result is **0 violations**.
- **google-java-format 2.0.0** (AOSP style) formats the file.
- **Tests**: 75 unit tests (XML round trip, editor, versions, rules, log parser, diff) and the four-fixture harness
  (E15).

## 11. Assumptions and judgment calls

- **A1: "Apply every Maven 4 feature".** This is read as: replace every construct in the project that a Maven 4
  feature supersedes or makes redundant, and enable every feature that changes how the existing build is declared.
  Features that only add new capabilities (`preserveModelVersion`, `<condition>` activation, extension configuration,
  `maven-user.properties`) have no construct in a Maven 3 project to apply to, which is reason 1 for skipping. Adding
  them anyway would change what the build does, which the specification forbids.
- **A2: Modular sources.** Converting a project into a module-source hierarchy moves source files. That is a
  restructuring, not a migration change.
- **A3: New dependency types.** Not applied (see the coverage matrix). If annotation processors should move to
  `processor`-typed dependencies, this can be added as one rule that runs together with `compiler-for-sources`.
- **A4: Release candidate.** The target is rc-7, because no GA release exists (section 1).
- **A5: Enforcer `requireMavenVersion`** is set to the target version and not to `[4.0.0,)`. Model 4.1.0 POMs need
  Maven 4, and only rc-7 is verified.
- **A6: Profile `<modules>`** stay, because of E6.
- **A7: `ToolchainPluginStrategy`** is replaced by raising the target (specification section 3), since a toolchain would
  require an old JDK that the build JDK rule is meant to avoid.
- **A8: Undefined properties** are not commented out (section 3).
- **A9: Scoped CI fixes.** These change only what would otherwise run Maven 3 or a JDK below the minimum. Test commands,
  matrices and other steps stay untouched.
