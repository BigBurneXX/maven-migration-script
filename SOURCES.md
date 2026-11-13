# Sources

Every source used to build `migrate.java`, without exception. All were accessed on **2026-11-13**.

Columns: **Type** is *authoritative* (published by the Apache Maven project or the vendor of the
thing described, or the released artifact itself) or *secondary*. **Informed** names the rule ids
(see `java migrate.java --list-rules`) or the part of the script.

Three kinds of evidence appear:

- **Read**: I opened and read the page or file.
- **Experiment**: I ran the released software and observed the result.
- **Cited, not opened**: an identifier (issue number, JEP) that an authoritative source I read
  refers to. I did not open the page itself; the claim rests on the source that cites it. These
  are marked, and section 7 lists every claim that could not be verified against an authoritative
  source.

## 1. Which Maven version to target

| # | Source | Type | Describes | Evidence | Informed |
|---|---|---|---|---|---|
| 1.1 | https://maven.apache.org/download.cgi | authoritative | Current downloads: 3.10.0, 3.9.16, "Preview Maven 4.0.0-rc-7 ... NOT safe for production use" | Read | Target version; statement that no stable Maven 4 exists |
| 1.2 | https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/maven-metadata.xml | authoritative | All released versions; latest 4.x is 4.0.0-rc-7 | Read | Target version |
| 1.3 | https://api.github.com/repos/apache/maven/releases | authoritative | `maven-4.0.0-rc-7` published 2026-09-24, flagged prerelease | Read | Target version |
| 1.4 | https://maven.apache.org/docs/history.html | authoritative | "Maven 4.0+ (not yet GA)"; 4.0.0-rc-7 released 2026-09-24, requires Java 17 | Read | `TARGET_MAVEN_VERSION`, `MAVEN_MIN_JAVA` |

## 2. Official documentation

| # | Source | Type | Describes | Evidence | Informed |
|---|---|---|---|---|---|
| 2.1 | https://maven.apache.org/whatsnewinmaven4.html (source: `apache/maven-site`, `content/markdown/whatsnewinmaven4.md`, branch master) | authoritative | Maven 4 up to rc-7 | Read in full | Coverage matrix; `model-version`, `root-attribute`, `subprojects`, `lifecycle-phases`, `source-roots`, `parent-inference`, `dependency-version-inference`, `subprojects-discovery`, `bom-packaging`, `flatten-plugin`, `deprecated-expressions`; Java requirement |
| 2.2 | https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html (source: `apache/maven-site`, `content/markdown/guides/mini/guide-migration-to-mvn4.md`) | authoritative | Migration guide for Maven 4 RCs | Read in full | `duplicate-plugins`, `lifecycle-phases`, `enforcer-maven-version`, `wrapper-distribution`, `root-attribute`, `subprojects`, `bom-packaging`, `flatten-plugin`, `out-of-scope-pins`; "not used" decisions on `installAtEnd`/`deployAtEnd` and removed directory properties |
| 2.3 | https://maven.apache.org/tools/mvnup.html (source: `apache/maven-site`, `content/markdown/tools/mvnup.md`) | authoritative | Maven Upgrade Tool usage | Read in full | `mvnup` decision and comparison |
| 2.4 | https://maven.apache.org/docs/4.0.0-rc-7/release-notes.html | authoritative | 4.0.0-rc-7 | Read | Status of the release; mvnup fixes in rc-7; coverage matrix |
| 2.5 | https://maven.apache.org/docs/4.0.0-rc-6/release-notes.html | authoritative | 4.0.0-rc-6 | Read | Coverage matrix (consumer POM, resolver transport, `jvm.config`, mvnup strategies) |
| 2.6 | https://maven.apache.org/docs/4.0.0-rc-5/release-notes.html | authoritative | 4.0.0-rc-5 | Read | Coverage matrix (consumer POM flattening opt-in, repository URL validation #11140, `targetPath`, config files UTF-8) |
| 2.7 | https://maven.apache.org/docs/4.0.0-rc-4/release-notes.html | authoritative | 4.0.0-rc-4 | Read | Coverage matrix (mvnup introduced, `after:` phases, `jvm.config`, `mergeId`) |
| 2.8 | https://maven.apache.org/docs/4.0.0-rc-3/release-notes.html | authoritative | 4.0.0-rc-3 | Read | `plugin-upgrades`, `core-extensions` (Nisse), `combine-attributes` (MNG-8513), `maven-config-options` (MNG-8503), `source-roots` (MNG-8395), `repository-url-expressions` (MNG-8465) |
| 2.9 | https://maven.apache.org/docs/4.0.0-rc-1/release-notes.html, https://maven.apache.org/docs/4.0.0-beta-5/release-notes.html, https://maven.apache.org/docs/4.0.0-beta-3/release-notes.html | authoritative | Older pre-releases | Read | Java 17 requirement; nothing else usable (the pages are short announcements) |
| 2.10 | Web search for Maven Wrapper and Maven 4 (results from maven.apache.org/wrapper and the wrapper plugin pages) | authoritative pages, seen as search summaries only | Maven Wrapper 3.3.x; "only-script" is the default type since 3.3.0 | Read as summaries | `wrapper-distribution` (background only; the rule rests on experiment 5.6) |

## 3. Maven source code, tag `maven-4.0.0-rc-7`

Downloaded as https://codeload.github.com/apache/maven/tar.gz/refs/tags/maven-4.0.0-rc-7 and read
locally. All authoritative.

| # | File (below the repository root) | Informed |
|---|---|---|
| 3.1 | `impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/package-info.java`, `AbstractUpgradeGoal.java`, `StrategyOrchestrator.java` (priorities), `PomDiscovery.java` | `mvnup` rule list; `core-extensions`; discovery of POMs |
| 3.2 | `.../mvnup/goals/ModelUpgradeStrategy.java` | `model-version`, `subprojects`, `lifecycle-phases` |
| 3.3 | `.../mvnup/goals/CompatibilityFixStrategy.java` | `combine-attributes`, `deprecated-expressions`, `repository-url-expressions`, `parent-relative-path`; advisory checks |
| 3.4 | `.../mvnup/goals/InferenceStrategy.java` | `redundant-child-coordinates`, `parent-inference`, `dependency-version-inference`, `subprojects-discovery`; decision not to remove managed dependencies |
| 3.5 | `.../mvnup/goals/PluginUpgradeStrategy.java`, `PluginUpgrade.java`, `PluginMigration.java` | `plugin-upgrades`: the table, the shade and Quarkus guards, property handling, overrides for inherited versions |
| 3.6 | `.../mvnup/goals/DeduplicateDependenciesStrategy.java`, `DuplicateElementStrategy.java` | `duplicate-dependencies`, `duplicate-plugins` |
| 3.7 | `.../mvnup/goals/EnforcerVersionRangeStrategy.java` | `enforcer-maven-version` |
| 3.8 | `.../mvnup/goals/RepositoryHttpsUpgradeStrategy.java` | `https-repositories` |
| 3.9 | `.../mvnup/goals/ResourceFilteringStrategy.java` | `resource-filtering-binaries` |
| 3.10 | `.../mvnup/goals/NashornCompatibilityStrategy.java` | `antrun-nashorn` |
| 3.11 | `.../mvnup/goals/ModuleNameFixStrategy.java` | `automatic-module-name` |
| 3.12 | `.../mvnup/goals/SourceStrategy.java` | `source-roots`; decision not to use `targetVersion` |
| 3.13 | `.../mvnup/goals/ToolchainPluginStrategy.java`, `impl/maven-impl/src/main/java/org/apache/maven/impl/JdkSourceLevelSupport.java` | `compiler-level` (which JDK supports which source level); decision not to add toolchains |
| 3.14 | `impl/maven-cli/src/test/java/org/apache/maven/cling/invoker/mvnup/goals/AbstractUpgradeGoalTest.java`, `PluginUpgradeJdkCompatibilityTest.java` (searched, not read in full) | Confirmed the extension handling and the JDK guard of mvnup |
| 3.15 | `impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelBuilder.java` | `parent-inference`, `dependency-version-inference`, `subprojects-discovery`, `parent-relative-path`, `repository-url-expressions`, `model-version` (version from namespace) |
| 3.16 | `impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelValidator.java` | `stricter-validation`, `duplicate-dependencies`, `duplicate-plugins`, `subprojects` |
| 3.17 | `impl/maven-core/src/main/java/org/apache/maven/project/DefaultProjectBuilder.java`, `SourceHandlingContext.java` | `source-roots` (how `<sources>` and the legacy elements interact) |
| 3.18 | `api/maven-api-model/src/main/mdo/maven.mdo` | Model 4.1.0 additions and deprecations; coverage matrix |
| 3.19 | `impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/CommonsCliOptions.java` | `maven-config-options` (deprecated `-gs`, `-gt`) |
| 3.20 | `impl/maven-logging/src/main/java/org/apache/maven/slf4j/MavenBaseLogger.java`, `SimpleLoggerConfiguration.java`; `api/maven-api-core/src/main/java/org/apache/maven/api/Constants.java`; location of `Slf4jMavenTransferListener.java` in `impl/maven-cli/.../cling/transfer` and `compat/maven-embedder/.../cli/transfer` | `maven-config-options` (logger property prefix, transfer listener class name) |
| 3.21 | `compat/maven-model-builder/src/main/java/org/apache/maven/model/root/DefaultRootLocator.java` | `root-attribute`; the DOCTYPE limitation |
| 3.22 | `impl/maven-core/src/main/java/org/apache/maven/lifecycle/PluginVersions.java` | Where default plugin versions come from |

## 4. Released artifacts inspected

All authoritative (the artifacts themselves).

| # | Artifact | Inspected | Informed |
|---|---|---|---|
| 4.1 | `apache-maven-4.0.0-rc-7-bin.zip` and `-bin.tar.gz` from Maven Central | SHA-256 computed (the published `.sha512` of the zip was compared and matched) | `TARGET_DISTRIBUTION_SHA256`, `wrapper-distribution` |
| 4.2 | `maven-core-4.0.0-rc-7.jar`, entry `org/apache/maven/lifecycle/plugin-versions.properties` | Read | `MAVEN_DEFAULT_PLUGIN_VERSIONS` |
| 4.3 | `mvn --help` of 3.9.16 and 4.0.0-rc-7 | Option lists compared | `maven-config-options` |
| 4.4 | Plugin jars from Maven Central: maven-compiler-plugin 3.11.0, exec-maven-plugin 3.5.0, maven-enforcer-plugin 3.5.0, flatten-maven-plugin 1.2.7, maven-shade-plugin 3.5.0, maven-remote-resources-plugin 3.0.0, maven-surefire-plugin / maven-failsafe-plugin / maven-surefire-report-plugin 3.5.2, scala-maven-plugin 4.9.5, maven-resources-plugin 3.3.1, maven-jar-plugin 3.4.1, maven-install-plugin 3.1.4, maven-deploy-plugin 3.1.4, maven-clean-plugin 3.5.0, jaxb2-maven-plugin 3.2.0, quarkus-maven-plugin 3.26.0 (both group ids), gmavenplus-plugin 4.2.0, maven-war-plugin 3.4.0, maven-ear-plugin 3.4.0, maven-bundle-plugin 5.1.1, bnd-maven-plugin 5.1.0, maven-checkstyle-plugin 3.6.0, maven-toolchains-plugin 3.2.0, extra-enforcer-rules 1.4, nashorn-core 15.7 | `META-INF/maven/plugin.xml` (`requiredJavaVersion`, `requiredMavenVersion`) and class file version | Java column of `PluginFixes`; `antrun-nashorn` |
| 4.5 | https://repo.maven.apache.org/maven2/org/apache/maven/plugins/maven-wrapper-plugin/maven-metadata.xml and https://api.github.com/repos/apache/maven-wrapper/releases | Version lists | `wrapper-distribution` |

## 5. Experiments

Run on Windows 11 with Apache Maven 3.9.16 and 4.0.0-rc-7 (binary distributions from Maven Central),
OpenJDK 25 and Eclipse Temurin 17.0.21. The projects were written for the purpose; no third-party
project was used. Authoritative in the sense that the released software was observed directly.

| # | Experiment | Result | Informed |
|---|---|---|---|
| 5.1 | One POM with duplicate dependencies, a duplicate plugin, `combine.children="override"`, `combine.self="append"`, repository id `local`; `validate` with both versions | Maven 3: warnings. Maven 4: each is a build error | `duplicate-dependencies`, `duplicate-plugins`, `combine-attributes`, `stricter-validation` |
| 5.2 | `help:effective-pom` of the same POM with `${pom.version}`, `${version}`, `${artifactId}`, `${groupId}`, `${executionRootDirectory}`, `${maven.multiModuleProjectDirectory}` | Maven 4 leaves `${pom.*}` uninterpolated; the bare forms still resolve; `${executionRootDirectory}` resolves in neither version | `deprecated-expressions`; "not applicable" entry for removed directory properties |
| 5.3 | Wrong explicit `relativePath` | Fatal in Maven 4 (and, without the parent in the local repository, in Maven 3) | `parent-relative-path` |
| 5.4 | `mvnup apply --all` (4.0.0-rc-7) on a four-module sample, then `mvn package` with Maven 4 | `maven.compiler.release=11` was moved to `<targetVersion>` in the parent POM and the modules were compiled with `-source 8` (class file version 52); the managed dependencies of the BOM module were removed, leaving it empty; closing tags lost their indentation | `mvnup` decision; "not used": `targetVersion`, removal of managed dependencies |
| 5.5 | Hand-written 4.1.0 project: `root="true"` without `.mvn`, `<parent/>`, dependencies and managed dependencies without version, no `<subprojects>` list, `bom` packaging, `<sources>` in parent and child, `before:integration-test`; `mvn install` and `help:effective-pom` with Maven 4 | No root warning; inference and discovery work (only direct subdirectories are discovered); consumer POMs contain concrete versions; the BOM is installed with packaging `pom` and no parent; `<sources>` of parent and child are merged; a resource in `<sources>` disables the default `src/main/resources`; `--release 11` from `maven.compiler.release` is honoured | `root-attribute`, `parent-inference`, `dependency-version-inference`, `subprojects-discovery`, `bom-packaging`, `source-roots`, `lifecycle-phases` |
| 5.6 | Wrappers generated with io.takari:maven 0.7.7 (wrapper 0.5.6) and maven-wrapper-plugin 3.1.0, 3.2.0 (only-script), 3.3.4 (bin), 3.3.4 (only-script); `distributionUrl` set to 4.0.0-rc-7; `mvnw.cmd -v`, and `validate` with the two oldest | All start Maven 4.0.0-rc-7 | `wrapper-distribution` (scripts are not replaced) |
| 5.7 | Maven 4 `clean install` with pinned clean 2.5 / resources 2.6 / compiler 3.1 / surefire 2.12.4 / jar 2.4 / install 2.4, and two newer generations | BUILD SUCCESS in all three | `FixTrigger.PRE_RELEASE_ONLY` for clean, resources, jar, install, deploy; compiler only with Error Prone |
| 5.8 | Maven 4 `verify` with enforcer 1.4.1 / 3.0.0 / 3.4.1, surefire 2.12.4 / 2.22.2 / 3.2.5 running a JUnit 4 test, shade 2.4.3 / 3.2.4 / 3.4.1 | enforcer 1.4.1 fails ("An API incompatibility was encountered"); the others passed this simple build | Confirms that old enforcer versions fail; shows that mvnup's minimums for surefire and shade are not reproduced by a trivial build (see REPORT.md, plugin choices) |
| 5.9 | Temurin 17.0.21 started with `-XX:MaxPermSize`, `-XX:PermSize`, `-XX:+UseConcMarkSweepGC`, `-XX:+CMSClassUnloadingEnabled`, `-XX:+UseParNewGC`, `-XX:+AggressiveOpts`, `-Djava.endorsed.dirs`, `--illegal-access=permit`, `-Xverify:none`, `-XX:+UseBiasedLocking` | The first seven abort JVM start-up; the last three only warn | `removed-jvm-options` (only the aborting options are removed) |
| 5.10 | `--verify` of the script on its fixtures (Maven 3.9.16 before, 4.0.0-rc-7 after) | No dependency difference after removing duplicate dependencies; Maven 4 itself changes default plugin versions, drops super POM plugin management and the `central` repository from the effective POM, adds three `project.*` properties, and resolves `${basedir}` in an inherited repository URL against the declaring POM | `EffectivePoms.explainedByMaven`; confirmation of `duplicate-dependencies`; coverage matrix |
| 5.11 | JDK 17 DOM parse plus identity transform, and Python 3.14 `xml.etree.ElementTree`, on a POM with ISO-8859-1, CRLF, tabs, single quotes, DOCTYPE, comments, CDATA | Neither reproduces the file | Language decision in README.md |
| 5.12 | Maven 4 `validate` on a POM with `root="true"` and a DOCTYPE | Root directory warning despite the attribute | Known limitation in README.md |
| 5.13 | Maven 4 `validate` on a 4.1.0 POM without namespace | "Invalid namespace '' for model version 4.1.0" | `model-version` (adds the namespace) |

## 6. Identifiers cited by the sources above, not opened

These appear in rule descriptions so that a reader can follow them up. Each claim attached to them
comes from the authoritative source named in the last column, not from the page itself.

| Identifier | Used for | Claim taken from |
|---|---|---|
| MNG-8513 (stricter XML combination modes) | `combine-attributes` | 2.8, 3.3, 5.1 |
| MNG-8465 (`${project.rootDirectory}` in repository URLs), GitHub #11140 | `repository-url-expressions` | 2.8, 2.6, 3.15 |
| MNG-8503 (`maven.logger.*`) | `maven-config-options` | 2.8, 3.20 |
| MNG-8395 (`<source>` element) | `source-roots` | 2.8, 3.17 |
| MNG-624 (automatic parent versioning) | `parent-inference` | 2.1 |
| MNG-5146 (relativePath mismatch check) | `parent-relative-path` | 2.4, 3.15 |
| MSHARED-773, GitHub apache/maven #12984 | `automatic-module-name` | 3.11 |
| GitHub apache/maven #12455 | `resource-filtering-binaries` | 3.9 |
| GitHub apache/maven #12988, JEP 372 (Nashorn removal) | `antrun-nashorn` | 3.10 |
| GitHub apache/maven #12530 | duplicate elements | 3.6 |
| FELIX-6259 | `plugin-upgrades` (bundle and bnd plugins) | 3.5 |
| JEP 182 (retiring javac source and target options) | `compiler-level` | 3.13 |
| Maven 3.8.1 release notes (HTTP blocker) | `https-repositories` | 3.8 |
| https://maven.apache.org/enforcer/enforcer-rules/requireMavenVersion.html and `requireJavaVersion.html` | Enforcer rules | 2.2 (linked there) |
| https://github.com/maveniverse/nisse | `core-extensions` | 2.8, 3.1 |

## 7. Claims that could not be verified against an authoritative source

| Claim | Status |
|---|---|
| Maven 3 keeps the *last* of several duplicate dependencies, at the position of the first (`DefaultModelNormalizer`, maven-3.9.x branch) | From my knowledge of the Maven 3 source; the file was not opened in this session. Supported by experiment 5.10: the effective POM of Maven 3 before and of Maven 4 after the fix show no dependency difference. |
| The Develocity / Gradle Enterprise extension cannot be loaded by Maven 4 | Taken from mvnup's source comment (3.1). Not checked against the vendor's documentation, and not reproduced. The rule follows mvnup; the removal is written to the change log. |
| os-maven-plugin does not work as a Maven 4 core extension and Nisse 0.4.4 with `-Dnisse.compat.osDetector` is a drop-in replacement | From the rc-3 release notes (2.8) and mvnup (3.1). Not reproduced; the Nisse jar could not be inspected for its Java requirement. |
| Maven 4 decodes filtered resources strictly and fails on binary files | From mvnup's source comment (3.9, citing #12455). Not reproduced. |
| Versions below mvnup's minimums of exec, flatten, shade, remote-resources, surefire, failsafe, surefire-report, checkstyle, war, ear, bundle, bnd, scala, gmavenplus, jaxb2 and Quarkus plugins fail with Maven 4 or JDK 17 | From mvnup's table (3.5). Only enforcer was reproduced (5.8). Surefire and shade below the minimum passed a trivial build, so their failure is feature dependent. |
| `flattenMode` `resolveCiFriendliesOnly` of flatten-maven-plugin only resolves CI-friendly versions and keeps the rest of the POM | From my knowledge of the plugin; its documentation was not opened in this session. The rule only acts on exactly this mode. |
| JEP 363 (CMS removal) and JEP 122 (PermGen removal) as the origin of the removed JVM options | JEP numbers from memory. The behaviour itself is verified (5.9). |
| The retirement schedule of javac source levels (5 dropped in JDK 9, 6 in JDK 12, 7 in JDK 20) | Taken from `JdkSourceLevelSupport` in the Maven source (3.13); the JEP itself was not opened. |

## 8. Development tools (not sources of migration rules)

| Tool | Version | From |
|---|---|---|
| Eclipse Temurin JDK | 17.0.21+9 | https://api.adoptium.net/v3/binary/latest/17/ga/windows/x64/jdk/hotspot/normal/eclipse |
| google-java-format | 2.0.0 | https://github.com/google/google-java-format/releases/tag/v2.0.0 |
| Checkstyle and `google_checks.xml` | 14.4.0 | https://github.com/checkstyle/checkstyle/releases/tag/checkstyle-14.4.0 |

## 9. Repositories and example projects

No third-party or real-world project was examined or used for validation. Apart from the Maven
source tree itself (section 3), all test projects were written for this task and are not part of
the deliverables.
