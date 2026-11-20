# Sources

Every source used to build `migrate.java`, with the date it was accessed, the version it describes, what it informed,
and whether it is **authoritative** (official Apache Maven / JDK / tool-vendor material, or the Maven source code at
the release tag) or **secondary** (issues, blogs, third-party documentation). Rule ids refer to `RuleRegistry` in
`migrate.java` and to the coverage matrix in [REPORT.md](REPORT.md).

Claims that could **not** be verified against an authoritative source, or where an authoritative source turned out to
be wrong for the target version, are listed separately in [Flagged claims](#flagged-claims) at the end.

All URLs were accessed on **2026-11-18** unless noted otherwise.

## 1. Target version and distribution

| # | URL | Describes | Informed | Kind |
|---|-----|-----------|----------|------|
| 1 | https://maven.apache.org/download.cgi | Maven 4.0.0-rc-7 ("Preview"), 3.10.1, 3.9.16; Java 17 requirement | Target selection (no GA 4.x exists), `Target.MAVEN_MIN_JAVA` | authoritative |
| 2 | https://maven.apache.org/docs/history.html | release history (4.0.0-rc-7 released 2026-09-24, "not yet GA") | Target selection | authoritative |
| 3 | https://maven.apache.org/docs/4.0.0-rc-7/release-notes.html | 4.0.0-rc-7 | coverage matrix (PathConflictResolver default, profile-condition fixes, "run mvnup"), section 7 | authoritative |
| 4 | https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/maven-metadata.xml | all published Maven versions (latest 4.x: 4.0.0-rc-7) | Target selection | authoritative |
| 5 | https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/4.0.0-rc-7/apache-maven-4.0.0-rc-7-bin.zip (+ `.sha512`) | rc-7 binary distribution | `Target.DISTRIBUTION_SHA256` (SHA-512 matched the official file; SHA-256 computed from the verified file) and all trial builds | authoritative |

## 2. Official Maven 4 documentation

| # | URL | Describes | Informed | Kind |
|---|-----|-----------|----------|------|
| 6 | https://maven.apache.org/whatsnewinmaven4.html (last published 2026-11-17) | Maven 4 up to rc-7 | model 4.1.0, root, subprojects, parent inference, reactor dependency versions, CI-friendly versions, bom packaging, before/after phases, `${pom.*}` removal, encoding, Java 17, consumer POM, condition activation, new dependency types (coverage matrix) | authoritative |
| 7 | https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html (last published 2026-11-17) | migration steps prepare/test/migrate | `maven-wrapper`, `enforcer-require-maven`, `phase-aliases`, `deprecated-expressions` (root-directory properties), `root-attribute`, `modules-to-subprojects`, `build-sources`, plugin policy | authoritative |
| 8 | https://maven.apache.org/tools/mvnup.html (last published 2026-11-17) | mvnup goals and options | section 7 (mvnup decision) and the mvnup table in REPORT.md | authoritative (its example output is labelled "UPDATE WITH CURRENT Code", i.e. partly stale) |
| 9 | https://maven.apache.org/plugins/index.html (last published 2026-11-17) | current plugin versions, 4.x plugin lines, retired plugins | plugin version policy, `compiler-for-sources` candidates | authoritative |
| 10 | https://maven.apache.org/ref/3.9.0/maven-embedder/cli.html | Maven 3.9.0 CLI | `maven-config-options` (`-llr` is a working option in 3.9; `-npr/-cpu/-up/-npu` are "Ineffective") | authoritative |
| 11 | https://maven.apache.org/wrapper/ (version 3.3.4) | Maven Wrapper usage, `distributionSha256Sum`, `MVNW_*` | `maven-wrapper` | authoritative |
| 12 | https://github.com/apache/maven-wrapper/releases | wrapper 3.3.0-3.3.4 release notes (only-script default, SHA-256 on Windows, MAVEN_USER_HOME fixes) | `Target.WRAPPER_VERSION` | authoritative |

## 3. Maven source code at tag `maven-4.0.0-rc-7` (authoritative for the target version)

Base: `https://github.com/apache/maven/blob/maven-4.0.0-rc-7/` (file list obtained from the GitHub tree API for the tag).

| # | Path | Informed |
|---|------|----------|
| 13 | `impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/*.java` (all 30 files: `AbstractUpgradeGoal`, `StrategyOrchestrator`, `ModelUpgradeStrategy`, `InferenceStrategy`, `CompatibilityFixStrategy`, `DuplicateElementStrategy`, `DeduplicateDependenciesStrategy`, `EnforcerVersionRangeStrategy`, `ModuleNameFixStrategy`, `NashornCompatibilityStrategy`, `PluginUpgradeStrategy`, `PluginUpgrade`, `PluginMigration`, `RepositoryHttpsUpgradeStrategy`, `ResourceFilteringStrategy`, `SourceStrategy`, `ToolchainPluginStrategy`, `ModelVersionUtils`, `DomUtils`, ...) and `CommonsCliUpgradeOptions.java` | the whole mvnup analysis (REPORT.md section 3), `Knowledge.PLUGIN_MINIMUMS`, and the rules `http-repositories`, `model-version-4.1.0`, `modules-to-subprojects`, `phase-aliases`, `parent-inference`, `reactor-dependency-versions`, `reactor-managed-dependencies`, `subproject-discovery`, `model-version-inference`, `invalid-combine-attributes`, `duplicate-elements`, `duplicate-declarations`, `deprecated-expressions`, `parent-relative-path`, `enforcer-require-maven`, `build-sources`, `known-plugin-minimums`, `inherited-plugin-minimums`, `os-detector-to-nisse`, `extension-version-search`, `filtered-binary-resources`, `automatic-module-name`, `antrun-nashorn` |
| 14 | `api/maven-api-model/src/main/mdo/maven.mdo` | every model-4.1.0 element (root, preserveModelVersion, subprojects, sources/source, activation packaging/condition, extension configuration); 4.2.0 does not exist in rc-7 |
| 15 | `impl/maven-core/src/main/java/org/apache/maven/project/DefaultProjectBuilder.java` | how `<sources>` maps to source roots, legacy-directory conflicts, resource sync (`build-sources`) |
| 16 | `impl/maven-impl/src/main/resources/org/apache/maven/model/pom-4.0.0.xml` and `pom-4.1.0.xml` | super POM defaults: UTF-8 encodings, `project.build.outputTimestamp`, `resources-filtered` (`default-encoding-properties`); both declare no `<repositories>`/`<pluginRepositories>` (rechecked 2026-11-19), so `--verify` treats the missing `central` as expected |
| 17 | `impl/maven-core/pom.xml`, `impl/maven-core/src/main/resources/org/apache/maven/lifecycle/plugin-versions.properties` | default lifecycle plugin versions (`Knowledge.LIFECYCLE_DEFAULTS`, `default-binding-versions`) |
| 18 | `impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/CommonsCliOptions.java`, `.../mvn/CommonsCliMavenOptions.java`, `.../mvn/MavenParser.java` | Maven 4 options, deprecated `-gs/-gt`, `maven.config` parsing as UTF-8 (`maven-config-options`) |
| 19 | `apache-maven/src/assembly/maven/bin/mvn`, `bin/JvmConfigParser.java` | `--debug` = JDWP script option, `jvm.config` parsing (`maven-config-options`, `jvm-config-syntax`, `ci-build-environment`) |
| 20 | `apache-maven/src/assembly/maven/conf/maven-user.properties`, `maven-system.properties` | `.mvn/maven-user.properties`, project `settings.xml`, `aether.conflictResolver.impl=path` (coverage matrix) |
| 21 | `impl/maven-impl/src/main/java/org/apache/maven/impl/JdkSourceLevelSupport.java` | `Knowledge.lowestSourceLevel`, `compiler-target-floor` |
| 49 | `impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/LookupInvoker.java` (accessed 2026-11-19), lines 406-411 | without raw streams Maven 4 replaces `System.out`/`System.err` and logs each line as `[INFO] [stdout] …` / `[WARNING] [stderr] …`; the stderr of surefire's forked test JVM therefore appears as a warning (`LogText.isToolOutput`). Reproduced with a test writing to `System.err`: Maven 4.0.0-rc-7 logs `[WARNING] [stderr] …`, Maven 3.9.16 the plain line |
| 43 | `impl/maven-core/src/main/java/org/apache/maven/plugin/internal/PluginDescriptorRequirementsValidator.java` (accessed 2026-11-19) | Maven 4 reports Plexus Component requirements (`@Component`) of a plugin as an EXTERNAL validation issue "Plugin uses Plexus Component requirements …" (`@since 3.10.0`) |
| 44 | `impl/maven-core/src/main/java/org/apache/maven/plugin/internal/DefaultPluginValidationManager.java` (accessed 2026-11-19) | the default level `INLINE` prints no end-of-build report and no EXTERNAL issues; `VERBOSE` prints the report whose format the log parser reads (`BuildRunner.PLUGIN_VALIDATION`, `LogScan.onValidationReport`) |

## 4. Maven 3 sources used for comparison (authoritative)

| # | URL | Informed |
|---|-----|----------|
| 22 | https://github.com/apache/maven/blob/maven-3.9.16/maven-embedder/src/main/java/org/apache/maven/cli/CLIManager.java (options list) | options removed in Maven 4 (`maven-config-options`) |
| 23 | https://github.com/apache/maven/blob/maven-3.9.6/maven-embedder/src/main/java/org/apache/maven/cli/MavenCli.java | Maven 3 `maven.config` parsing (platform charset) |
| 24 | Maven 3.9.6 distribution `bin/mvn` (local installation) | Maven 3 `jvm.config` handling (`tr` + word splitting) |
| 48 | https://github.com/apache/maven/blob/maven-3.9.16/maven-model-builder/src/main/resources/org/apache/maven/model/pom-4.0.0.xml (accessed 2026-11-19) | the Maven 3 super POM declares the `central` repository and plugin repository, which therefore appear in Maven 3 effective POMs only (`--verify`) |
| 45 | https://github.com/apache/maven/blob/maven-3.9.16/maven-core/src/main/java/org/apache/maven/plugin/internal/DefaultPluginValidationManager.java (accessed 2026-11-19); `PluginDescriptorRequirementsValidator.java` does not exist at this tag | Maven 3.9.16 prints the validation report in the same format (baseline logs are parsed the same way) and does not report `@Component`, so that issue is new with Maven 4 |

## 5. Plugins, wrapper, extensions (authoritative for the artifact concerned)

| # | URL | Informed |
|---|-----|----------|
| 25 | https://github.com/apache/maven-deploy-plugin/blob/maven-deploy-plugin-3.1.4/... `DeployMojo.java` (and tags 3.2.0, 4.0.0-beta-3) | `deployAtEnd` defaults to `true` only from 4.0.0-beta-3 (not removed as "unnecessary") |
| 26 | https://github.com/apache/maven-install-plugin/blob/maven-install-plugin-3.1.4/... `InstallMojo.java` (and 3.2.0, 4.0.0-beta-3) | same for `installAtEnd` |
| 27 | `META-INF/maven/plugin.xml` of maven-checkstyle-plugin 3.6.0, maven-surefire-plugin 3.5.2, maven-compiler-plugin 4.0.0-beta-3, maven-enforcer-plugin 3.5.0, maven-jar-plugin 3.4.1 (from Maven Central) | `requiredJavaVersion` is the source of plugin Java requirements (section 3 of the specification) |
| 28 | https://repo.maven.apache.org/maven2/org/apache/maven/plugins/maven-compiler-plugin/maven-metadata.xml | 4.x pre-release line (beta-1..beta-5) for `compiler-for-sources` |
| 29 | https://repo.maven.apache.org/maven2/org/apache/maven/wrapper/maven-wrapper-distribution/3.3.4/maven-wrapper-distribution-3.3.4-only-script.zip | wrapper scripts installed by `maven-wrapper`; header format `Apache Maven Wrapper startup batch script, version X` |
| 30 | https://github.com/maveniverse/nisse (README) and https://repo.maven.apache.org/maven2/eu/maveniverse/maven/nisse/extension/maven-metadata.xml | Nisse is a drop-in os-maven-plugin replacement with `-Dnisse.compat.osDetector` (`os-detector-to-nisse`); authoritative for Nisse, secondary with respect to Maven |
| 31 | https://hub.docker.com/_/maven (supported tags) | `maven:4.0.0-rc-7-eclipse-temurin-{17,21,25}` images (`ci-build-environment`) |
| 32 | https://docs.develocity.ai/maven-extension/ (redirect from docs.gradle.com) and https://docs.gradle.com/develocity/legacy/maven-extension/legacy/ | Develocity extension documentation; no Maven 4 support statement found (`extension-version-search`) |
| 33 | https://openjdk.org/jeps/182 | javac retirement policy for old `-source/-target` (`compiler-target-floor`) |
| 46 | https://github.com/spring-io/nohttp/blob/0.0.11/nohttp-checkstyle/src/main/java/io/spring/nohttp/checkstyle/check/NoHttpCheck.java, https://github.com/spring-io/nohttp/blob/0.0.11/nohttp/src/main/resources/io/spring/nohttp/allowlist.txt, https://repo.maven.apache.org/maven2/io/spring/nohttp/nohttp-checkstyle/maven-metadata.xml (accessed 2026-11-19; 0.0.11 is the latest release and its allowlist matches `main`; the bytecode of the 0.0.11 jar was checked as well) | the built-in allowlist has `^http://maven\.apache\.org/POM/4\.0\.0.*` but no 4.1.0 entry; `finishLocalSetup` adds the patterns of the `allowlist` property (one regex per line) to the built-in list (`nohttp-model-namespace`) |
| 47 | `META-INF/maven/plugin.xml` from Maven Central (accessed 2026-11-19): maven-enforcer-plugin 3.6.3 (3 `<requirement>`s) / 3.7.0 (none); maven-compiler-plugin 3.15.0 (8) / 3.16.0 (none); cyclonedx-maven-plugin 2.9.1, 2.9.2 (11) / 2.9.3 (none); maven-surefire-plugin 3.5.6 (4) / 3.6.0, 3.6.1 (none); maven-checkstyle-plugin 3.6.0 (13, latest release); git-commit-id-maven-plugin 9.2.0, 10.0.0, 10.0.1 (1 each, 10.0.1 latest) | which releases still use Plexus Component requirements; confirms the versions `plugin-version-search` selects from the validation report, and that checkstyle and git-commit-id have no release without them |
| 42 | https://maven.apache.org/docs/3.8.1/release-notes.html (accessed 2026-11-19) | Maven 3.8.1 blocks external HTTP repositories by default through the `maven-default-http-blocker` mirror (MNG-7118, CVE-2021-26291), so HTTPS is not a Maven 4 change (`http-repositories`) |

## 6. Secondary sources

| # | URL | Describes | Informed | Kind |
|---|-----|-----------|----------|------|
| 34 | https://issues.apache.org/jira/browse/MWRAPPER-45 (seen via web search result) | request to align wrapper scripts with Maven 4 | motivated the empirical wrapper test; no claim relies on it | secondary |
| 35 | https://github.com/apache/maven/issues/12530, #12455, #12984, #12988, #12432, #12434, #12435 | Maven 4 issues cited in rc-7 mvnup source comments (not read directly) | rationale texts of `duplicate-elements`, `filtered-binary-resources`, `automatic-module-name`, `antrun-nashorn`, coverage matrix | secondary (cited through the authoritative mvnup source) |
| 36 | https://issues.apache.org/jira/browse/MSHARED-773 (cited in mvnup source) | maven-archiver validates Automatic-Module-Name | `automatic-module-name` | secondary (cited) |
| 37 | https://cwiki.apache.org/confluence/display/MAVEN/Maven+4.0.0 | 2015 planning page | nothing (outdated; read and discarded) | secondary |

## 7. Own experiments (verification, not a literature source)

All experiments were run on 2026-11-18/19 on Windows 11 with Maven 3.9.6, Maven 4.0.0-rc-7 (from source 5), JDK 17.0.2,
21.0.1 and 25. They are described in [REPORT.md, "Verified by experiment"](REPORT.md#verified-by-experiment).

## 8. Development tooling (not part of the delivered script)

| # | URL | Version |
|---|-----|---------|
| 38 | https://errorprone.info/ (com.google.errorprone:error_prone_core) | 2.53.0 |
| 39 | https://checkstyle.org/ (com.puppycrawl.tools:checkstyle via maven-checkstyle-plugin 3.6.0) | 14.4.0 |
| 40 | https://pmd.github.io/ (maven-pmd-plugin 3.28.0) | PMD 7.29.0 |
| 41 | https://github.com/google/google-java-format | 2.0.0 (AOSP style) |

## Flagged claims

Claims that could not be verified against an authoritative source, or that an authoritative source states but the
target version contradicts. The script follows the **verified** behaviour.

| Claim | Where it comes from | Status | What the script does |
|-------|---------------------|--------|----------------------|
| Maven 4 sets `installAtEnd`/`deployAtEnd` to `true` by default | migration guide (source 7) | **Contradicted for rc-7**: rc-7 binds install/deploy plugin 3.2.0, whose default is `false`; `true` is the default only in the 4.x plugins (sources 17, 25, 26) | explicit `installAtEnd`/`deployAtEnd` settings are kept |
| maven-checkstyle-plugin 3.6.0 requires JDK 21 | rc-7 mvnup `PluginUpgradeStrategy` (`minJdk` 21) | **Contradicted**: its plugin descriptor declares `requiredJavaVersion` 1.8 (source 27) | Java requirements are read from plugin descriptors |
| Maven 3 accepted duplicate scalar POM elements (last wins) | rc-7 mvnup `DuplicateElementStrategy` | **Not true for Maven 3.9.6** in a root POM (`Duplicated tag: 'name'`, own experiment) | the rule is kept (it is harmless and required for Maven 4) |
| `combine.children="override"` is changed to `merge` | mvnup documentation (source 8) | **Contradicted by mvnup code**, which removes invalid values | invalid values are removed (Maven 3 ignored them) |
| mvnup adds `root="true"` with `--all` | mvnup Javadoc in `AbstractUpgradeGoal` | **Not observed**: `mvnup apply --all` on a sample did not add it (own experiment) | `root-attribute` adds it |
| os-maven-plugin is incompatible with Maven 4 | implied by mvnup's replacement | **Not documented** by os-maven-plugin; **verified by experiment**: rc-7 prints "Failed to inject repository session properties." | replaced by Nisse |
| Develocity / Gradle Enterprise extension does not work with Maven 4 | mvnup removes it (SimpleLogger) | **Not verified** in vendor documentation; experiment: 1.21.6-2.3.4 report internal errors under rc-7, 2.4.2 works except for introspecting maven-compiler-plugin 4 | lowest working version is searched, removal only as last resort |
| The consumer POM table on whatsnewinmaven4.html says consumer POMs contain no properties/plugin configuration | source 6 | **Inconsistent** with the rc-7 paragraph on the same page ("keeps `<parent>`, `<properties>` and `<build>`") | no rule depends on it |
| Profile-level `<subprojects>` are part of model 4.1.0 | maven.mdo (source 14) | **Partly unsupported in rc-7**: a consumer POM with them "cannot be downgraded to model version 4.0.0" (own experiment) | profile `<modules>` are kept |
| `pre-*`/`post-*` phases: "removed" (migration guide) vs "deprecated aliases" (what's new) | sources 6 and 7 | the two pages disagree | treated as deprecated aliases and replaced by the equivalent `before:`/`after:` phases |
| Maven 4 GA "in the coming weeks" | rc-7 release notes (source 3) | not a fact yet | the target is the RC; regenerate the script for GA |
