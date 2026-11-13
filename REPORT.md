# Migration report — Maven 3 → Maven 4 (`migrate.java`)

**Language decision:** see [README.md § Language decision](README.md#language-decision). In short: Java, one source file, run with the JDK 17 source launcher, because a JDK 17 is the only runtime that may be assumed.

Contents: [1 Target version](#1-target-maven-version) · [2 Java version per project](#2-how-the-java-version-is-determined-per-project) · [3 mvnup](#3-mvnup-decision-and-rule-comparison) · [4 Changes performed](#4-changes-the-script-performs) · [5 Coverage matrix](#5-coverage-matrix) · [6 Plugin versions](#6-plugin-version-choices) · [7 Limitations](#7-cases-the-script-cannot-handle) · [8 Features not used](#8-maven-4-features-evaluated-and-deliberately-not-used) · [9 Quality tooling](#9-quality-tooling) · [10 Assumptions](#10-assumptions) · [11 Test evidence](#11-test-evidence) · [Appendix: rule catalogue](#appendix-rule-catalogue-generated-from-the-code)

## 1. Target Maven version

**4.0.0-rc-7**, defined once as `Target.MAVEN_VERSION` and printed by every run.

The task asks for "the latest stable Maven 4.x release". This was checked online on 2026-11-13:

- The official release history ([SOURCES #1](SOURCES.md)) lists "Maven 4.0+ (not yet GA)" and 4.0.0-rc-7 (2026-09-24, Java 17) as the newest 4.x release.
- Maven Central's metadata ([#2](SOURCES.md)) lists `<release>4.0.0-rc-7</release>`; there is no 4.0.0.
- The rc-7 release notes ([#4](SOURCES.md)) say it "is expected to be the last before the Maven 4.0.0 GA release".

**There is no stable Maven 4 release.** The script therefore targets the latest Maven 4 release, the release candidate 4.0.0-rc-7. When 4.0.0 GA is published, update `Target` (version, distribution SHA-256) and re-check the version-specific data listed in [docs/ARCHITECTURE.md § Supporting a new Maven release](docs/ARCHITECTURE.md#supporting-a-new-maven-release). Note a version-ordering subtlety: `4.0.0-rc-7` sorts *below* `4.0.0`, which matters for Enforcer ranges (see `enforcer-require-maven-version`).

## 2. How the Java version is determined (per project)

`JavaRequirement.analyze` computes the **minimum JDK that can run the migrated build** as the maximum of:

| Factor | Value | Source |
|---|---|---|
| Maven 4.0.0-rc-7 itself | 17 | history page; `bin/mvn` refuses older JDKs ("Apache Maven 4.x requires Java 17 or newer to run.") |
| Anything else rc-7 requires | nothing beyond Java 17 (release notes checked) | #4 |
| Compile level of every module (`maven.compiler.release`/`source`/`target`, `testRelease`…, compiler-plugin `<release>`/`<source>`/`<target>`, properties resolved through the parent chain) | the declared feature version | a JDK cannot compile for a newer release than itself |
| Every plugin version used after migration | from the plugin descriptor (`requiredJavaVersion`) or class-file version; table `PluginCatalog.JAVA_REQUIREMENTS` (e.g. quarkus-maven-plugin 3.x → 17, spring-boot-maven-plugin 3.x → 17, maven-compiler-plugin 4.x → 17, jaxb2-maven-plugin 3.2.0 → 11) | #36 |

If `maven-toolchains-plugin` selects the compiler JDK, compile levels do not bind the build JDK and are not checked.

**Compilation target.** It is kept as it is. It is changed only when the required build JDK can no longer compile for it. JDK 9–11 accept `--source` ≥ 6, JDK 12–20 accept ≥ 7, JDK 21+ accept ≥ 8 (JEP 182; mirrored from Maven's `JdkSourceLevelSupport`). In that case the level is raised to the lowest accepted one (`1.6` → `1.7`, `6` → `7`, in the original notation) where it is defined (property or plugin configuration), and the change is reported (`compiler-level-floor`). The plugins the script may upgrade all run on Java 8+ (#36), so their requirement never exceeds Maven's 17.

**Where it is written.**
- Into an existing Enforcer `requireJavaVersion` rule, if that rule's lower bound is lower (`1.8` → `17`, `[1.8,)` → `[17,)`); ranges with an upper bound below the requirement are reported (`enforcer-require-java-version`).
- Into GitHub Actions `java-version` entries of workflows that run Maven (`ci-java-version`).
- Always in the summary ("Minimum JDK to run the build", with every contributing reason) and in JSON (`java.minimumBuildJdk`, `java.reasons`).

## 3. mvnup decision and rule comparison

**Decision: (b) reimplement mvnup's rules**, extended and in places corrected, rather than delegating to mvnup or running it first.

Reasons:
1. **Zero install.** mvnup ships only with Maven 4 (≥ rc-4). Delegating or complementing would require Maven 4 to be installed (or downloaded at run time) before the migration. The task assumes only a JDK 17; the migrated project gets Maven 4 through the wrapper the script adds.
2. **mvnup needs remote resolution.** Its plugin and undefined-property strategies build effective models through the Maven API, i.e. download parents and plugins. The script works offline (it reads external parents from the local repository, read-only).
3. **One-pass idempotence.** mvnup's inference removes a child's groupId in one run and the parent's groupId only in the next run (`trimParentElementFull` reads the child's groupId before trimming), so a second `mvnup apply` changes files again. The script's fixpoint engine converges in one run.
4. **Correctness differences** (each verified against the Maven source; see the table): mvnup removes versions of dependencies inside profiles and plugin dependencies, which Maven does not infer; it renames profile `<modules>`, which breaks `install` of pom-packaged parents in rc-7; its `SourceStrategy` moves `maven.compiler.release` into `<source><targetVersion>`, which maven-compiler-plugin 3.x ignores (the compile target would silently change); it treats any `pom` with dependencyManagement on reactor artifacts as removable, including BOMs.
5. **Uniform guarantees.** Byte-preserving span edits, one change log with rationale and sources, JSON output, `--dry-run` diff and transactional writing for all rules, including those mvnup does not have.

Cost of this decision: rules must be kept in sync with mvnup by hand when Maven evolves (the catalog data is isolated in `PluginCatalog`).

### Every mvnup rule (tag maven-4.0.0-rc-7) and how the script covers it

| mvnup strategy / rule | What mvnup does | How migrate.java covers it |
|---|---|---|
| ModelUpgradeStrategy: modelVersion | set `<modelVersion>4.1.0` (or add it) | `model-version-4.1.0` (sets it if present), then `model-version-element` removes it, as mvnup's inference does |
| ModelUpgradeStrategy: namespace / schemaLocation | `xmlns` and `xsi:schemaLocation` to 4.1.0 | `model-version-4.1.0` (same values) |
| ModelUpgradeStrategy: modules → subprojects | project **and profiles** | `modules-to-subprojects`, **project level only**; profile `<modules>` kept, because rc-7 cannot downgrade a consumer POM with profile `<subprojects>` (verified: `install` failed) |
| ModelUpgradeStrategy: deprecated phases | pre-/post- clean, integration-test, site → before:/after: | `lifecycle-phase-aliases` (same six mappings) |
| InferenceStrategy: limited parent inference | remove child groupId/version equal to the parent's | `redundant-child-coordinates` |
| InferenceStrategy: full parent inference | remove parent groupId/version/artifactId when the parent is in the reactor | `parent-inference`: removes all three **only if `relativePath` really resolves to that POM** with a matching version; also removes a default `relativePath` (→ `<parent/>`), and replaces a useless explicit `relativePath` of an external parent by `<relativePath/>` (avoids the 4.1.0 warning "only specify relativePath or groupId/artifactId") |
| InferenceStrategy: dependency inference (managed) | remove dependencyManagement entries for project artifacts | `managed-reactor-dependencies`: only plain GA(V) pins with the project's version, not in BOM-like POMs, and not when a profile or plugin dependency relies on them |
| InferenceStrategy: dependency inference redundancy | remove groupId and version of dependencies on reactor projects (incl. profiles and plugin dependencies) | `reactor-dependency-versions`: removes the **version only**, in project-level `<dependencies>`/`<dependencyManagement>` (where `DefaultModelBuilder.inferDependencies` applies); groupId kept as in the official example |
| InferenceStrategy: subprojects inference | remove `<subprojects>` equal to direct child dirs (project and profiles) | `subproject-discovery`: project level only, packaging pom, no profile modules, not disabled via `maven.project.discoverSubprojects=false`, entries normalised |
| InferenceStrategy: model version inference | remove `<modelVersion>` | `model-version-element` |
| CompatibilityFixStrategy: combine.children / combine.self | remove invalid values | `invalid-combine-attributes` |
| CompatibilityFixStrategy: repository expressions | `${basedir}`/`${pom.basedir}` → `${project.basedir}` in repository URLs | covered by `deprecated-pom-expressions` for `${pom.*}`; `${basedir}` is still defined for repository URLs in rc-7 (`getEnhancedProperties`), so it is left |
| CompatibilityFixStrategy: deprecated expressions | `${version}`, `${groupId}`, `${artifactId}` → `${project.*}` | `deprecated-pom-expressions`, **plus `${pom.*}`** (no longer resolved in rc-7); skipped when a property of the same name would shadow it |
| CompatibilityFixStrategy: incorrect parent relativePath | set the path to the parent POM in the project | `parent-relative-path`: same, plus `<relativePath/>` when the declared parent is not in the project (what Maven 3 did); only when the path points at a POM with other coordinates (the FATAL/WARNING case of rc-7) |
| CompatibilityFixStrategy: undefined properties in dependencies/repositories | comment out dependencies/repositories with undefined properties (needs remote effective models) | **not implemented**: commenting out dependencies changes the artifact; an undefined property fails in Maven 3 too, so a project that built with Maven 3 does not have one |
| CompatibilityFixStrategy: warnings (incompatible plugins (empty map in rc-7), module paths with expressions, CI-friendly parent with versionless deps) | warnings | module paths: `pom-review` finding. Incompatible-plugin map is empty in rc-7. CI-friendly warning: not reproduced (fixed by rc-7 #12660; the multi-module fixture with `${revision}` builds) |
| CompatibilityFixStrategy (docs): create `.mvn` for root detection | create `.mvn` | `maven-wrapper` creates `.mvn/wrapper/…`; with `--no-wrapper`, `root-directory` sets `root="true"` |
| DeduplicateDependenciesStrategy | remove duplicate dependencies/plugins, last wins | `duplicate-declarations` (same, last wins; the log says when the duplicates differ) |
| DuplicateElementStrategy | remove duplicated scalar elements, last wins | `duplicate-pom-elements` (same list containers plus `reportSets` and `sources`) |
| EnforcerVersionRangeStrategy | widen `[x,4)` / upper bound < 4 to `[x,5)` | `enforcer-require-maven-version`: replaces any range that excludes 4.0.0-rc-7 **or 4.0.0** by `4.0.0-rc-7` (minimum) |
| PluginUpgradeStrategy: version table (25 plugins) | raise to minimum; pre-releases handled | `plugin-minimum-versions` with the identical table (`PluginCatalog.UPGRADES`) except maven-toolchains-plugin (only needed by mvnup's toolchain strategy, not used) |
| PluginUpgradeStrategy: property-based versions | update the property in the POM or an ancestor | same (`ValueSite`) |
| PluginUpgradeStrategy: inherited plugins (effective model) | add pluginManagement / build plugin overrides in the last local parent | same, without Maven: external parents are read from the local repository; overrides go to the topmost project POM (pluginManagement, or build/plugins when the parent declares the plugin there) |
| PluginUpgradeStrategy: shade custom transformers, Quarkus 2 | skip with warning | same (finding) |
| PluginUpgradeStrategy: Quarkus property shared with BOM | decouple into a new property | generalised: for **any** plugin whose version property also versions a dependency (e.g. a Quarkus platform BOM), the plugin gets a literal version and the property, and with it the dependencies, stays unchanged |
| PluginUpgradeStrategy: JDK compatibility skip | skip when project targets a lower JDK than the plugin needs | not needed: build JDK ≥ 17 and all chosen versions need ≤ 17; the compile target is irrelevant to the plugin's runtime JDK |
| PluginUpgradeStrategy: plugin dependency extra-enforcer-rules ≥ 1.4 | raise | `plugin-dependency-versions` |
| PluginUpgradeStrategy: migration org.scala-tools:maven-scala-plugin | replace by net.alchim31.maven:scala-maven-plugin 4.9.5 | `scala-plugin-migration` |
| ModuleNameFixStrategy | invalid Automatic-Module-Name → dashes to dots | `automatic-module-name` |
| NashornCompatibilityStrategy | add nashorn-core 15.7 to antrun with JavaScript | `antrun-nashorn` (also `scriptdef`, `js`, `ecmascript`) |
| RepositoryHttpsUpgradeStrategy | well-known http URLs → canonical https; others → https | `https-repositories`: well-known URLs only; other http URLs reported (their https endpoint is unknown) |
| ResourceFilteringStrategy | add a fixed binary-extension list when any resource is filtered | `filtered-binary-resources`: adds only extensions actually present in filtered directories |
| SourceStrategy | move compiler release/source/target and directories into `<sources>` | **not used** (see §8: compiler-plugin 3.x ignores `<source><targetVersion>`) |
| ToolchainPluginStrategy | add maven-toolchains-plugin `select-jdk-toolchain` for retired source levels | **not used**: the task requires raising the compile target instead (`compiler-level-floor`) |

Rules the script has that mvnup does not: `removed-directory-properties`, `prerequisites`, `flatten-ci-friendly`, `super-pom-plugin-versions`, `lifecycle-plugin-versions` (new MNG-6562 warning), `redundant-default-properties`, `ignored-elements`, `compiler-level-floor`, `enforcer-require-java-version`, `maven-config-options`, `maven-wrapper`, `root-directory`, `ci-java-version`, and all detection rules.

## 4. Changes the script performs

All 40 rules with what they do, why they are safe and their sources are listed in the [appendix](#appendix-rule-catalogue-generated-from-the-code), generated from the code. Grouped by category:

**Required migrations** (Maven 4 fails or warns without them): `duplicate-pom-elements`, `duplicate-declarations`, `invalid-combine-attributes`, `deprecated-pom-expressions`, `removed-directory-properties`, `parent-relative-path`, `https-repositories`, `prerequisites`, `lifecycle-phase-aliases`, `scala-plugin-migration`, `plugin-minimum-versions`, `plugin-dependency-versions`, `antrun-nashorn`, `automatic-module-name`, `filtered-binary-resources`, `super-pom-plugin-versions`, `lifecycle-plugin-versions`, `compiler-level-floor`, `enforcer-require-maven-version`, `maven-config-options`, `maven-wrapper`, `root-directory`.

**Maven 4 modernizations** (optional features applied because they simplify the POM): `model-version-4.1.0`, `modules-to-subprojects`, `parent-inference`, `reactor-dependency-versions`, `subproject-discovery`, `enforcer-require-java-version`.

**Removals of what Maven 4 makes unnecessary**: `redundant-child-coordinates`, `managed-reactor-dependencies`, `model-version-element`, `ignored-elements`, `flatten-ci-friendly`, `redundant-default-properties`.

**Fixes for Maven 4 errors outside the POM/.mvn scope**: `ci-java-version` (GitHub Actions `java-version` below the required build JDK in workflows that run Maven; prevents "Apache Maven 4.x requires Java 17 or newer to run.").

**Detection only** (reported, never changed): `core-extensions-review`, `ci-environment-review`, `removed-jdk-apis`, `pom-review`, `super-pom-review`, plus findings from other rules (e.g. upgrades that could not be made, missing external parents, non-standard wrapper URLs, http repositories, version ranges excluding the required JDK).

Why other files (Checkstyle/PMD/SpotBugs configurations, Dockerfiles, sources) are not edited:
- The only plugin of those three the script may upgrade is maven-checkstyle-plugin (to 3.6.0, which brings a newer default Checkstyle). Whether an old configuration breaks depends on its content. The fix (adapting the configuration or pinning the old Checkstyle as a plugin dependency) is a judgement call, so it is left to the user.
- Docker images and other CI systems have no safe automatic mapping, so they are reported.
- Source changes for removed JDK APIs would change the artifact, so they are reported.

## 5. Coverage matrix

Every documented Maven 4 breaking change and new feature (what's new [#5], migration guide [#6], release notes [#4], mvnup docs [#7]), plus the breaking changes found in the rc-7 source and in test builds.

| # | Maven 4 change / feature | Kind | Handling | Reason / source |
|---|---|---|---|---|
| 1 | Java 17 required to run Maven | breaking | rule `ci-java-version` + summary + `enforcer-require-java-version`; other CI files: detected (`ci-environment-review`) | #1, #6 |
| 2 | Maven 4 must be installed / used | breaking | rule `maven-wrapper` (adds or updates the wrapper); `mvn` calls in CI: detected | #6 |
| 3 | Enforcer `requireMavenVersion` excluding 4 | breaking | rule `enforcer-require-maven-version` | #6, mvnup |
| 4 | Duplicate plugin declaration fails | breaking | rule `duplicate-declarations` | #6, validator |
| 5 | Duplicate dependency declaration fails | breaking | rule `duplicate-declarations` | validator, mvnup |
| 6 | Duplicate scalar elements rejected | breaking | rule `duplicate-pom-elements` | mvnup (⚠ not reproduced) |
| 7 | Invalid `combine.children`/`combine.self` fail | breaking | rule `invalid-combine-attributes` | validator |
| 8 | `${pom.*}` no longer resolved; unprefixed model expressions deprecated | breaking | rule `deprecated-pom-expressions` | #5, interpolator |
| 9 | `multiModuleProjectDirectory`, `executionRootDirectory` removed/deprecated | breaking | rule `removed-directory-properties` | #6 |
| 10 | pre-/post- phases removed in favour of before:/after: | breaking | rule `lifecycle-phase-aliases` (behaviour note: after:clean now always runs with `clean`) | #5, #6 |
| 11 | Wrong parent `relativePath`: explicit = FATAL, default = WARNING | breaking | rule `parent-relative-path` | DefaultModelBuilder, #4 |
| 12 | Plugins using removed Maven 2/3 APIs / Plexus DI | breaking | rule `plugin-minimum-versions` (curated list), `plugin-dependency-versions`, `scala-plugin-migration`; inherited versions from external parents overridden; unknown plugins: detected only through `--verify` | #5, mvnup |
| 13 | Nashorn missing on Java 17 (antrun JavaScript) | breaking (via Java 17) | rule `antrun-nashorn` | mvnup, JEP 372 |
| 14 | Invalid Automatic-Module-Name rejected by newer archiver | breaking (via plugin versions) | rule `automatic-module-name` | mvnup |
| 15 | Binary files in filtered resources | breaking | rule `filtered-binary-resources` | mvnup (#12455) |
| 16 | Removed CLI options (`-npr`, `-cpu`, `-up`, `-npu`, `-llr`), deprecated `-gs`/`-gt`, encryption options moved to `mvnenc` | breaking | rule `maven-config-options` (`.mvn/maven.config`); `-emp`/`-ep`: detected | rc-7 CLI source |
| 17 | `.mvn/maven.config` one argument per line | behaviour | rule `maven-config-options` edits line by line; `MavenConfig` parses lines | MavenParser |
| 18 | `<prerequisites>` in non-plugin projects warns | warning | rule `prerequisites` | DefaultMaven |
| 19 | Unlocked default lifecycle plugin versions warn (MNG-6562) | warning | rule `lifecycle-plugin-versions` | BuilderCommon |
| 20 | Super POM no longer manages antrun/assembly/dependency/release versions | warning + behaviour | rule `super-pom-plugin-versions` | super POMs 3.9 vs 4 |
| 21 | Super POM `release-profile` (`-DperformRelease`) removed | behaviour | detected (`super-pom-review`) | super POMs |
| 22 | Super POM defaults: UTF-8 encodings, fixed `outputTimestamp` | behaviour | UTF-8 duplicates removed (`redundant-default-properties`); timestamp: reported by `--verify` as expected baseline | super POM |
| 23 | 4.1.0 super POM adds `src/*/resources-filtered` | behaviour | detected when such a directory exists (`super-pom-review`) | super POM 4.1.0 |
| 24 | New default plugin versions (e.g. compiler 3.16.0) | behaviour | locked by `lifecycle-plugin-versions`; `--verify` explains them | impl/maven-core pom |
| 25 | `installAtEnd`/`deployAtEnd` default true | behaviour (doc claim) | not applied: false with the default 3.2.0 plugins (⚠ doc conflict) | #5 vs #37 |
| 26 | System scope deprecated | warning | detected (`pom-review`) | validator |
| 27 | BOM imported from the same reactor warns | warning | detected (`pom-review`) | #5, MNG-8450 |
| 28 | Module/subproject paths with expressions | breaking (edge) | detected (`pom-review`) | mvnup |
| 29 | Root directory must be identified (warning otherwise) | warning | rules `maven-wrapper` (.mvn) / `root-directory` (`root="true"`) | #6 |
| 30 | http repositories blocked | breaking (since 3.8.1) | rule `https-repositories` (well-known) + detection | mvnup, #50 |
| 31 | Jar-based Maven Wrapper launch broken with Maven 4 betas/RCs | breaking | rule `maven-wrapper` (only-script 3.3.4) | #10 |
| 32 | Core extensions may be incompatible | breaking (per extension) | detected (`core-extensions-review`) | #4 |
| 33 | Java EE/CORBA APIs gone from the JDK 17 build | breaking (via Java 17) | detected (`removed-jdk-apis`) | JEP 320 |
| 34 | Compile levels below 7 (JDK 17–20) / 8 (JDK 21+) rejected | breaking (via Java 17) | rule `compiler-level-floor` | JEP 182, #26, #4 (#12922) |
| 35 | Consumer POM of pom-packaged projects must be downgradable to 4.0.0 | breaking (for 4.1.0 features) | `modules-to-subprojects` keeps profile `<modules>`; no other 4.1.0-only element is introduced | ConsumerPomBuilder |
| 36 | Model version 4.1.0 | feature | rule `model-version-4.1.0` | #5, #6 |
| 37 | `<subprojects>` replaces `<modules>` | feature | rule `modules-to-subprojects` (project level) | #5, #6 |
| 38 | `root="true"` attribute | feature | rule `root-directory` (only without `.mvn`) | #5, #6 |
| 39 | `${project.rootDirectory}`, `${session.rootDirectory}`, `${session.topDirectory}` | feature | used by `removed-directory-properties`; `directory-maven-plugin` hacks: suggested (`pom-review` INFO) | #5 |
| 40 | Parent inference (`<parent/>`) | feature | rule `parent-inference` | #5, #6 |
| 41 | Reactor dependency version inference | feature | rule `reactor-dependency-versions`, `managed-reactor-dependencies` | #5, #6 |
| 42 | Subproject discovery | feature | rule `subproject-discovery` | #5 |
| 43 | `<modelVersion>` implied by namespace | feature | rule `model-version-element` | mvnup |
| 44 | CI-friendly versions without flatten-maven-plugin | feature | rule `flatten-ci-friendly` (only CI-only configurations) | #5, #6 |
| 45 | `bom` packaging | feature | not used; suggested for BOM-like POMs (`pom-review` INFO) | §8 |
| 46 | `<sources>` element | feature | not used | §8 |
| 47 | New artifact types (`classpath-jar`, `modular-jar`, `processor`, …) | feature | not used | §8 |
| 48 | Classifier on BOM import | feature | not applicable (no Maven 3 equivalent to migrate) | #5 |
| 49 | Exclusions on BOM-managed dependencies | feature | not applicable | #5 |
| 50 | Condition-based profile activation (`<condition>`), packaging activation | feature | not used | §8 |
| 51 | Optional profiles `-P?name` | feature (CLI) | not applicable (no POM change) | #5 |
| 52 | `before:`/`after:` on all phases, `[priority]` ordering | feature | `before:`/`after:` used for the former pre-/post- phases; ordering not used | §8 |
| 53 | `all`/`each` phases | feature | not used | §8 |
| 54 | Concurrent builder (`-b concurrent`), tree lifecycle | feature | not used | §8 |
| 55 | `--fail-on-severity` | feature (CLI) | not used | §8 |
| 56 | `-r`/`--resume`, improved `-rf`/`-am` | feature (CLI) | not applicable | #5 |
| 57 | Consumer POM flattening (`maven.consumer.pom.flatten`), `.mvn/maven-user.properties` | feature | not used | §8 |
| 58 | `preserve.model.version` | feature | not used | §8 |
| 59 | Alternate POM syntaxes (ModelParser SPI, e.g. HOCON) | feature | not used | §8 |
| 60 | New password encryption (`mvnenc`) | feature | not applicable to the project (settings.xml is out of scope); `-ep`/`-emp` in maven.config detected | #5 |
| 61 | Resolver 2, Maven shell (`mvnsh`), mvnup | feature | not applicable (tools) | #5 |
| 62 | Consistent SNAPSHOT timestamps, deploy only on full success | behaviour | not applicable (no configuration needed) | #5 |

## 6. Plugin version choices

**Policy.** A plugin version is changed only if Maven 4 needs it: the current version fails, warns, or uses Maven 3 APIs that Maven 4 removed. The new version is the lowest that works with Maven 4.

Evidence: mvnup's curated table for rc-7 (the Maven project's own list of minimum versions), with the Java requirement of each chosen version read from its plugin descriptor (all need Java ≤ 11, so none raises the build JDK above Maven's 17). The latest version is never chosen automatically.

| Plugin | Chosen version | 4.x pre-release kept at | Reason (from mvnup rc-7) | Java (descriptor) |
|---|---|---|---|---|
| `org.apache.maven.plugins:maven-compiler-plugin` | 3.11.0 | 4.0.0-beta-4 | versions before 3.11 cannot find the Error Prone plug-in under Maven 4 class loading | 8 |
| `org.codehaus.mojo:exec-maven-plugin` | 3.5.0 | - | fails with Maven 4 (listed in mvnup PluginUpgradeStrategy, Maven 4.0.0-rc-7) | 8 |
| `org.apache.maven.plugins:maven-enforcer-plugin` | 3.5.0 | - | fails with Maven 4 (listed in mvnup PluginUpgradeStrategy, Maven 4.0.0-rc-7) | 8 |
| `org.codehaus.mojo:flatten-maven-plugin` | 1.2.7 | - | fails with Maven 4 (listed in mvnup PluginUpgradeStrategy, Maven 4.0.0-rc-7) | 7 (class files) |
| `org.apache.maven.plugins:maven-shade-plugin` | 3.5.0 | - | fails with Maven 4 (listed in mvnup PluginUpgradeStrategy, Maven 4.0.0-rc-7) | 8 |
| `org.apache.maven.plugins:maven-remote-resources-plugin` | 3.0.0 | - | fails with Maven 4 (listed in mvnup PluginUpgradeStrategy, Maven 4.0.0-rc-7) | 7 (class files) |
| `org.apache.maven.plugins:maven-surefire-plugin` | 3.5.2 | - | fails with Maven 4 (listed in mvnup PluginUpgradeStrategy, Maven 4.0.0-rc-7) | 8 |
| `org.apache.maven.plugins:maven-failsafe-plugin` | 3.5.2 | - | fails with Maven 4 (listed in mvnup PluginUpgradeStrategy, Maven 4.0.0-rc-7) | 8 |
| `org.apache.maven.plugins:maven-surefire-report-plugin` | 3.5.2 | - | fails with Maven 4 (listed in mvnup PluginUpgradeStrategy, Maven 4.0.0-rc-7) | 8 |
| `net.alchim31.maven:scala-maven-plugin` | 4.9.5 | - | versions before 4.9.5 call add() on immutable lists returned by the Maven 4 API | 8 |
| `org.apache.maven.plugins:maven-resources-plugin` | 3.3.1 | - | 4.0.0-beta-1 fails at runtime (NoSuchMethodError: ProjectManager.getResources); 3.3.1 is the stable minimum | 8 |
| `org.apache.maven.plugins:maven-jar-plugin` | 3.4.1 | 4.0.0-beta-1 | older versions fail with Maven 4 and 4.0.0 pre-releases use outdated Maven 4 API signatures; 3.4.2+ has SOURCE_DATE_EPOCH and module-name regressions, so 3.4.1 is chosen | 8 |
| `org.apache.maven.plugins:maven-install-plugin` | 3.1.4 | 4.0.0-beta-2 | older versions fail with Maven 4 and 4.0.0 pre-releases use outdated Maven 4 API signatures | 8 |
| `org.apache.maven.plugins:maven-deploy-plugin` | 3.1.4 | 4.0.0-beta-2 | older versions fail with Maven 4 and 4.0.0 pre-releases use outdated Maven 4 API signatures | 8 |
| `org.apache.maven.plugins:maven-clean-plugin` | 3.5.0 | 4.0.0-beta-2 | older versions fail with Maven 4 and 4.0.0 pre-releases use outdated Maven 4 API signatures | 8 |
| `org.codehaus.mojo:jaxb2-maven-plugin` | 3.2.0 | - | versions before 3.2.0 depend on jaxb-parent:3.0.0, whose invalid XML Maven 4 rejects | 11 |
| `io.quarkus:quarkus-maven-plugin` | 3.26.0 | - | Maven 4 compatibility (Aether API changes) | 17 |
| `io.quarkus.platform:quarkus-maven-plugin` | 3.26.0 | - | Maven 4 compatibility (Aether API changes) | 17 |
| `org.codehaus.gmavenplus:gmavenplus-plugin` | 4.2.0 | - | versions before 4.2.0 mutate immutable lists returned by the Maven 4 API | 8 |
| `org.apache.maven.plugins:maven-war-plugin` | 3.4.0 | - | older versions use XStream reflection on Properties.defaults, blocked on JDK 17+ | 8 |
| `org.apache.maven.plugins:maven-ear-plugin` | 3.4.0 | - | older versions use plexus-archiver reflection blocked on JDK 17+ | 8 |
| `org.apache.felix:maven-bundle-plugin` | 5.1.1 | - | versions before 5.1.1 use bndlib < 5.1.0 (FELIX-6259), ConcurrentModificationException on JDK 17+ | 8 |
| `biz.aQute.bnd:bnd-maven-plugin` | 5.1.0 | - | versions before 5.1.0 have the FELIX-6259 collection mutation bug on JDK 17+ | 8 |
| `org.apache.maven.plugins:maven-checkstyle-plugin` | 3.6.0 | - | fails with Maven 4 (listed in mvnup PluginUpgradeStrategy, Maven 4.0.0-rc-7) | 8 |

Further version decisions:

| Plugin / artifact | Version | Why | Source |
|---|---|---|---|
| net.alchim31.maven:scala-maven-plugin (replacing org.scala-tools:maven-scala-plugin) | 4.9.5 | old plugin unmaintained since 2011, mutates immutable Maven 4 lists | mvnup PLUGIN_MIGRATIONS |
| org.codehaus.mojo:extra-enforcer-rules (dependency of the enforcer) | 1.4 | older versions use a removed DependencyGraphBuilder API | mvnup PLUGIN_DEPENDENCY_UPGRADES |
| org.openjdk.nashorn:nashorn-core (dependency of maven-antrun-plugin) | 15.7 | restores `<script language="javascript">` on Java 17 | mvnup NashornCompatibilityStrategy |
| maven-antrun 3.1.0, assembly 3.7.1, dependency 3.7.0, release 3.0.1 | as listed | exactly the versions the Maven 3.9 super POM supplied (behaviour unchanged); only when no POM or parent sets a version | Maven 3.9.11/3.9.16 super POM |
| Default lifecycle plugins without a version (clean 3.5.0, compiler 3.16.0, deploy 3.2.0, ear 3.4.0, ejb 3.3.0, install 3.2.0, jar 3.5.1, plugin 3.16.0, rar 3.1.0, resources 3.5.0, site 3.22.0, surefire 3.6.0, war 3.5.1) | Maven 4.0.0-rc-7 defaults | Maven 4 warns that they are unlocked (MNG-6562). Pinning exactly the versions rc-7 would use anyway removes the warning without changing the build. This locks Maven's choice; it is not an upgrade by the script. | rc-7 `impl/maven-core/pom.xml`, `BuilderCommon` |
| Maven Wrapper | 3.3.4 (only-script) | jar-based launchers broke with Maven 4 RCs (#2520); 3.3.4 is the current wrapper and runs the distribution's own `bin/mvn` | #8, #10, #40 |

Patch releases: for maven-jar-plugin, mvnup deliberately stays on 3.4.1 because 3.4.2+ has regressions (SOURCE_DATE_EPOCH, module names). No later patch release in the table is known to fix a Maven-4-relevant bug that the chosen version has, so the chosen versions are the minimums.

## 7. Cases the script cannot handle

| Case | What happens |
|---|---|
| Stable Maven 4 does not exist yet | targets 4.0.0-rc-7 (§1) |
| External parent POM not in the local repository | inherited plugin versions are not checked; WARNING finding; use `--verify` or build once with Maven 3 first |
| Plugins not in mvnup's table that still break on Maven 4 (unknown third-party plugins) | not detected statically; `--verify` / a Maven 4 build shows them |
| Core extensions (`.mvn/extensions.xml`) | reported; compatibility must be checked with the extension's documentation |
| Dockerfiles, Jenkinsfile, GitLab/Travis/Azure/Bitbucket pipelines, SDKMAN/asdf pins, `mvn` instead of `./mvnw` in CI | reported, not changed |
| GitHub Actions Java version matrices | reported, not changed (only literal `java-version:` is raised) |
| Sources using JAXB, `javax.annotation`, CORBA, `sun.misc.BASE64*` | reported; fixing changes the artifact |
| maven-checkstyle-plugin upgraded to 3.6.0 with a configuration written for an older Checkstyle | not detected; check the configuration or pin Checkstyle |
| Plugin versions given by complex expressions (`${a}.${b}`) or properties defined only on the command line | not upgraded; WARNING finding |
| maven-shade-plugin with custom resource transformers; Quarkus platform < 3 or unknown | not upgraded; WARNING finding |
| `requireJavaVersion` ranges with an upper bound below the required JDK | reported |
| `<modules>` and `<subprojects>` both present | left for a manual merge (logged) |
| Namespace-prefixed POM elements (`<pom:project>`) | the run fails with a clear message, nothing is written |
| POMs not reachable from the root POM (e.g. `src/it/**` integration-test projects) | deliberately untouched |
| Parent POMs outside the project directory | never written (read only) |
| Non-standard wrapper `distributionUrl` (not `…/org/apache/maven/apache-maven/<v>/apache-maven-<v>-bin.zip`) | reported, not changed |
| Behaviour change of `post-clean` → `after:clean` (now always runs with `clean`) | documented in the rule; not detectable |
| Release-profile reliance via CI flags outside the project | only detected when `performRelease` or `useReleaseProfile=true` appears in project files |

## 8. Maven 4 features evaluated and deliberately not used

| Feature | Decision and reason |
|---|---|
| `<packaging>bom</packaging>` | Not applied. It changes the published consumer POM (flattened, parent and properties removed), so it is not a pure simplification and needs a decision. Suggested as INFO for BOM-like POMs. |
| `<sources>` / `<source>` (incl. `targetVersion`) | Not used. It makes the POM longer, not simpler. It is aimed at maven-compiler-plugin 4.x (beta, requires the Maven 4 API), and moving `maven.compiler.release` into `<targetVersion>` (mvnup's SourceStrategy) is ignored by compiler-plugin 3.x, which would silently change the compile target. |
| New artifact types (`classpath-jar`, `modular-jar`, `processor`, …) | Not used: only maven-compiler-plugin ≥ 4.0.0-beta-3 understands them (#5), and choosing them changes class/module path placement. |
| Condition-based and packaging-based profile activation | Not used: existing activations already work, and a rewrite is not simpler. Condition-based profiles can force a 4.1.0 consumer POM (#5). |
| `before:`/`after:` for other phases, `[priority]` execution ordering, `all`/`each` phases | Not used: they would change when executions run. `before:`/`after:` is used only as the direct replacement of pre-/post-. |
| Concurrent builder (`-b concurrent` in `.mvn/maven.config`) | Not used: it changes build scheduling and can expose thread-safety issues in plugins. |
| `--fail-on-severity WARN` in `.mvn/maven.config` | Not used: it would turn existing harmless warnings into failures. |
| Consumer POM flattening (`maven.consumer.pom.flatten=true`), `.mvn/maven-user.properties` | Not used: it changes the published POM (drops provided/test dependencies, inlines parents). |
| `preserve.model.version` | Not used: it would make consumer POMs unreadable for Maven 3 and Gradle users. |
| Alternate POM syntaxes (HOCON extension) | Not used: needs an extension; not a simplification for XML POMs. |
| Removing explicit `installAtEnd`/`deployAtEnd = true` | Not done: the default plugins of rc-7 still default to false (§5 #25). |
| Removing a now-unneeded explicit `relativePath` default in external-parent POMs or explicit Maven Central repositories | Not done: unrelated to Maven 4 (always redundant) and outside "unnecessary in Maven 4". |
| Dependency `groupId` inference for reactor dependencies | Not used: possible in rc-7, but the official example keeps the groupId, and an artifactId lookup is ambiguous across groups. |
| maven-toolchains-plugin `select-jdk-toolchain` for retired source levels (mvnup) | Not used: the task asks to raise the compile target instead. |
| Maven compiler/jar/install/deploy/clean/resources 4.0.0-beta plugins | Not used: they are pre-releases requiring Maven 4 APIs; existing 4.0.0-beta versions are moved to the pre-release mvnup recommends or to the stable minimum. |

## 9. Quality tooling

The final `migrate.java` is clean (**0 findings**) under:

| Tool | Configuration |
|---|---|
| `javac --release 17 -Xlint:all -Werror` | strict compile against the Java 17 API (JDK 25 used for tooling; the script itself was run on Temurin 17.0.21) |
| google-java-format 2.0.0 (`--aosp`) | file is formatter-clean |
| Error Prone 2.52.0 (+ dataflow-errorprone 3.41.0-eisop1) | all suggestions as warnings plus about 30 extra checks, `-Werror`; disabled with reasons: ClassName/DefaultPackage/PackageLocation (single file), YodaCondition (conflicts with the literal-first equals required by Checkstyle and PMD), ReturnMissingNullable (no nulls), Var/Varifier (style) |
| Checkstyle 14.4.0 | strict custom configuration: Javadoc on every non-private type and method, naming, imports, methods ≤ 60 lines, cyclomatic ≤ 12, nesting limits, lambda length ≤ 15, coding rules; embedded wrapper scripts excluded |
| PMD 7.29.0 | all Java categories with justified exclusions; cognitive complexity ≤ 15, cyclomatic ≤ 12 per method |

Setup and exact configurations: [AGENTS.md § Quality tooling](AGENTS.md#quality-tooling-development-only--the-shipped-script-needs-none-of-it).

## 10. Assumptions

1. "Latest stable Maven 4" is read as "latest Maven 4 release" because no stable one exists (§1).
2. The projects to migrate build successfully with a recent Maven 3.9 (the migration guide's prerequisite). Constructs that already fail with Maven 3 are not repaired.
3. Maven 3 effective behaviour for duplicate declarations is "last wins" (model merging), as mvnup assumes; `--verify` confirmed it for the fixtures (0 unexpected differences).
4. mvnup's minimum versions are the Maven project's authoritative statement of which plugin versions work with Maven 4.
5. External parent POMs present in the local repository are the ones the build uses (same coordinates ⇒ same content).
6. The project is built through the Maven Wrapper after migration (added unless `--no-wrapper`); CI that calls a system `mvn` must be switched (reported).
7. GitHub Actions is the only CI whose Java version is edited automatically, because its `java-version` key has unambiguous semantics.
8. Projects do not rely on `-DperformRelease=true` from outside the project files (otherwise detected).
9. POM text is decodable in its declared encoding; other text files are UTF-8.

## 11. Test evidence

Phase 1 and Phase 2 used the same tests (not shipped; see AGENTS.md for how to recreate them):

- **Unit tests** (in memory): XML reader and editor (comments, CDATA, DOCTYPE, entities, self-closing expansion, CRLF+tab insertion, malformed input), version ordering and ranges (`4.0.0-rc-7` < `4.0.0`), unified diff, Java version parsing, path handling, write-scope enforcement, convergence and idempotence of the full rule set, Java requirement with `release 21` and with toolchains, compile floor, Enforcer rules, duplicate handling, profile `<modules>`, parent inference.
- **Fixtures** (single module with BOM/CRLF/tabs; multi-module with profiles, `${revision}`, property-managed plugins, jar-based wrapper, `maven.config`, core extension; external parent chain in a fake local repository; ISO-8859-1 POM): every fixture migrates, a second run reports `Changes (0 in 0 files)` and leaves all files byte-identical, and BOM, CRLF, tabs and encoding are preserved. Golden outputs were used as a regression check through every Phase 2 refactoring.
- **Real Maven**, run with `java migrate.java --verify` on Temurin 17.0.21 against Maven 3.9.11 (before) and 4.0.0-rc-7 (after): all three fixtures validate with Maven 4, with **0 unexpected** effective-POM differences (30, 100 and 45 expected ones, each explained by a rule or by Maven 4's baseline).
- **Full Maven 4 builds**: `./mvnw install` (the generated wrapper downloads 4.0.0-rc-7) succeeds for the migrated multi-module and external-parent fixtures. The multi-module build has no Maven warnings, and its consumer POMs are model 4.0.0 with parent coordinates and inferred versions filled in. Two real Maven 4 problems were found this way and fixed by rules: the consumer-POM failure caused by profile `<subprojects>`, and the MNG-6562 warning.

## Appendix: rule catalogue (generated from the code)

Generated from `Registry.RULES` (`RuleInfo` of each rule), in execution order. Categories: REQUIRED = required migration, MODERNIZATION = Maven 4 feature, CLEANUP = removal of what Maven 4 makes unnecessary, ERROR_FIX = fix for a Maven 4 error outside the POM/.mvn scope, DETECTION = reports only. Source references use the short names expanded in SOURCES.md.

### 1. `duplicate-pom-elements` (REQUIRED)
**Remove duplicated POM elements (the last occurrence wins, as in Maven 3)**

Maven 3 accepted a repeated scalar element (e.g. two &lt;version&gt; in one &lt;dependency&gt;) and used the last one; Maven 4's POM parser rejects it. Keeping the last occurrence reproduces Maven 3's effective model. Free-form plugin &lt;configuration&gt; and list containers are never touched.

Sources: mvnup source, tag maven-4.0.0-rc-7: impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/DuplicateElementStrategy.java

### 2. `duplicate-declarations` (REQUIRED)
**Remove duplicate dependency and plugin declarations (the last declaration wins)**

Maven 3 only warned about a dependency (groupId:artifactId:type:classifier) or plugin (groupId:artifactId) declared twice in the same section; Maven 4 fails ('must be unique but found duplicate declaration'). Maven 3's model merging kept the last declaration, so the earlier one is removed. If the two declarations differ, the change log says so; --verify compares the effective POMs.

Sources: mvnup source, tag maven-4.0.0-rc-7: impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/DeduplicateDependenciesStrategy.java; Maven 4.0.0-rc-7 source: impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelValidator.java; https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html#Duplicate_plugin_declaration

### 3. `invalid-combine-attributes` (REQUIRED)
**Remove invalid combine.children / combine.self attribute values**

Maven 4 validates plugin configuration merge attributes and fails on unsupported values (combine.children: append|merge; combine.self: override|merge|remove). Maven 3 ignored invalid values and used the default (merge), so removing the attribute keeps the behaviour.

Sources: Maven 4.0.0-rc-7 source: impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelValidator.java (validateXmlNode); mvnup source, tag maven-4.0.0-rc-7: impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/CompatibilityFixStrategy.java

### 4. `deprecated-pom-expressions` (REQUIRED)
**Replace ${pom.*} and unprefixed ${version}/${groupId}/${artifactId} with ${project.*}**

Maven 4 only accepts the 'project.' prefix for model expressions (DefaultModelInterpolator uses PROJECT_PREFIXES_4_0 = [project.]); ${pom.*} is no longer resolved and the unprefixed forms are deprecated. The values are identical, so the effective POM does not change. Skipped when a POM defines a property with the same name (it would shadow the model value).

Sources: Maven 4.0.0-rc-7 source: impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelInterpolator.java; https://maven.apache.org/whatsnewinmaven4.html#Application_maintenance; mvnup source, tag maven-4.0.0-rc-7: impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/CompatibilityFixStrategy.java

### 5. `removed-directory-properties` (REQUIRED)
**Replace removed directory properties with ${session.rootDirectory} / ${session.topDirectory}**

The migration guide lists multiModuleProjectDirectory and executionRootDirectory as deprecated or removed in Maven 4 and names ${session.rootDirectory} (directory with .mvn or root="true") and ${session.topDirectory} (directory Maven was started in) as replacements. The script also makes sure the root directory is marked (.mvn or root="true"), so ${session.rootDirectory} is defined.

Sources: https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html#Replace_removed_directory_properties; https://maven.apache.org/whatsnewinmaven4.html#Declaring_the_root_directory_and_directory_properties

### 6. `parent-relative-path` (REQUIRED)
**Fix &lt;relativePath&gt; values that point at a POM other than the declared parent**

Maven 4 checks the POM found at the parent's relativePath: an explicit relativePath pointing at a POM with other coordinates is FATAL, the default '../pom.xml' pointing at another POM is a WARNING. Maven 3 silently fell back to the repository. The relativePath is corrected when the declared parent exists elsewhere in the project, otherwise set to &lt;relativePath/&gt; (resolve from the repository), which is exactly what Maven 3 did.

Sources: Maven 4.0.0-rc-7 source: impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelBuilder.java (mismatchRelativePathAndGA); mvnup source, tag maven-4.0.0-rc-7: impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/CompatibilityFixStrategy.java; https://maven.apache.org/docs/4.0.0-rc-7/release-notes.html (#13202, MNG-5146)

### 7. `https-repositories` (REQUIRED)
**Use https:// for well-known public repositories**

Since Maven 3.8.1 (and in Maven 4) http:// repositories are blocked by the default http blocker mirror. URLs of Maven Central and the Apache repository are rewritten to their canonical https URL; other http:// repositories are reported, because their https endpoint is unknown.

Sources: mvnup source, tag maven-4.0.0-rc-7: impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/RepositoryHttpsUpgradeStrategy.java; https://maven.apache.org/docs/3.8.1/release-notes.html

### 8. `prerequisites` (REQUIRED)
**Remove &lt;prerequisites&gt; from projects that are not Maven plugins**

Maven 4 warns 'The project ... uses prerequisites which is only intended for maven-plugin projects'; for other packagings the element has no effect. The required Maven version is enforced by the Maven Wrapper / Enforcer instead.

Sources: Maven 4.0.0-rc-7 source: impl/maven-core/src/main/java/org/apache/maven/DefaultMaven.java (validatePrerequisitesForNonMavenPluginProjects)

### 9. `lifecycle-phase-aliases` (REQUIRED)
**Bind executions to before:/after: phases instead of pre-/post- phases**

Maven 4 replaces the pre-* and post-* phases by before:&lt;phase&gt; and after:&lt;phase&gt;; the old names are only deprecated aliases. Note the documented behaviour change that also applies to the aliases: Maven 4 always runs after:clean when 'clean' is requested (Maven 3 ran post-clean only on request).

Sources: https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html#Replace_plugin_bindings_to_pre-_and_post-_lifecycle_phase; https://maven.apache.org/whatsnewinmaven4.html#Before-_and_after-phases.2C_ordering_of_executions; mvnup source, tag maven-4.0.0-rc-7: impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/ModelUpgradeStrategy.java

### 10. `model-version-4.1.0` (MODERNIZATION)
**Upgrade POMs to model version 4.1.0**

Model 4.1.0 is required for the Maven 4 features applied below (subprojects, parent and dependency inference, subproject discovery, the root attribute). Maven 4 still publishes a 4.0.0 consumer POM, so consumers of the artifacts are unaffected; only building from source needs Maven 4.

Sources: https://maven.apache.org/whatsnewinmaven4.html#Model_version_4.1.0; https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html#Use_POM_model_version_4.1.0; mvnup source, tag maven-4.0.0-rc-7: impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/ModelUpgradeStrategy.java

### 11. `modules-to-subprojects` (MODERNIZATION)
**Rename &lt;modules&gt;/&lt;module&gt; to &lt;subprojects&gt;/&lt;subproject&gt;**

&lt;modules&gt; is deprecated in model 4.1.0 (Maven 4 warns 'deprecated modules element, use subprojects instead' for the project-level element); &lt;subprojects&gt; has the same meaning. &lt;modules&gt; inside profiles is deliberately kept: Maven 4.0.0-rc-7 removes only project-level subprojects from the consumer POM, so a profile-level &lt;subprojects&gt; (a 4.1.0-only element) makes the consumer POM of a pom-packaged parent un-downgradable and install/deploy fail (verified with 4.0.0-rc-7).

Sources: https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html#Use_.3Csubprojects.3E_instead_of_.3Cmodules.3E; Maven 4.0.0-rc-7 source: impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelValidator.java; mvnup source, tag maven-4.0.0-rc-7: impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/ModelUpgradeStrategy.java; Maven 4.0.0-rc-7 source: impl/maven-core/src/main/java/org/apache/maven/internal/transformation/impl/DefaultConsumerPomBuilder.java (transformPom)

### 12. `redundant-child-coordinates` (CLEANUP)
**Remove a POM's own groupId/version when they equal the parent's**

groupId and version are inherited from &lt;parent&gt;; repeating identical values is redundant in every model version. Only exact textual matches are removed, so the effective coordinates stay the same.

Sources: mvnup source, tag maven-4.0.0-rc-7: impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/InferenceStrategy.java (trimParentElementLimited); https://maven.apache.org/pom.html#Inheritance

### 13. `parent-inference` (MODERNIZATION)
**Reference local parents without coordinates (&lt;parent/&gt;)**

With model 4.1.0 Maven infers groupId, artifactId and version of a parent found via relativePath ('&lt;parent/&gt;' defaults to '..'). Applied only when the relativePath really resolves to that project POM and its version matches. For parents outside the project an explicit, non-empty relativePath together with coordinates triggers the 4.1.0 warning 'only specify relativePath or groupId/artifactId'; it is replaced by &lt;relativePath/&gt; when it does not point at a project POM.

Sources: https://maven.apache.org/whatsnewinmaven4.html#Parent_inference; https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html#Automatic_versioning_in_multi_subprojects_setups; Maven 4.0.0-rc-7 source: impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelValidator.java; mvnup source, tag maven-4.0.0-rc-7: impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/InferenceStrategy.java

### 14. `managed-reactor-dependencies` (CLEANUP)
**Remove dependencyManagement entries that only pin versions of the build's own projects**

With model 4.1.0 a dependency on a reactor project gets its version inferred, so a management entry that contains nothing but groupId/artifactId/version (equal to the project's version) is redundant. Kept for BOM-like POMs (packaging bom, imported POMs, or pom-packaged POMs that are neither parent nor aggregator) and when any project declares that dependency without version inside a profile or as a plugin dependency, where Maven does not infer versions.

Sources: mvnup source, tag maven-4.0.0-rc-7: impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/InferenceStrategy.java (applyDependencyInference); Maven 4.0.0-rc-7 source: impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelBuilder.java (inferDependencies); https://maven.apache.org/whatsnewinmaven4.html#Automatic_versioning_.28POM_inference.29

### 15. `reactor-dependency-versions` (MODERNIZATION)
**Omit the version of dependencies on projects of the same build**

With model 4.1.0 Maven infers the version of a dependency on another project of the reactor (DefaultModelBuilder.inferDependencies) and writes it into the consumer POM. Applied to the project's &lt;dependencies&gt; and &lt;dependencyManagement&gt; only, because Maven does not infer versions inside profiles or plugin dependencies; only when the declared version equals the target project's version. The groupId is kept, as in the official example.

Sources: https://maven.apache.org/whatsnewinmaven4.html#Automatic_versioning_.28POM_inference.29; https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html#Automatic_versioning_in_multi_subprojects_setups; Maven 4.0.0-rc-7 source: impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelBuilder.java (transformFileToRaw, inferDependencies)

### 16. `subproject-discovery` (MODERNIZATION)
**Remove &lt;subprojects&gt; lists that equal the automatically discovered subprojects**

Maven 4 (model 4.1.0, packaging pom) discovers every direct subdirectory containing a pom.xml when no &lt;subprojects&gt;/&lt;modules&gt; are declared. The list is removed only when it names exactly those directories, no profile declares subprojects, and discovery is not disabled in .mvn/maven.config. The reactor order is still computed from the dependencies.

Sources: https://maven.apache.org/whatsnewinmaven4.html#Subprojects_discovery; Maven 4.0.0-rc-7 source: impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelBuilder.java (subprojects discovery); mvnup source, tag maven-4.0.0-rc-7: impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/InferenceStrategy.java (applySubprojectsInference)

### 17. `model-version-element` (CLEANUP)
**Remove &lt;modelVersion&gt; when the 4.1.0 namespace defines it**

Maven 4 derives the model version from the POM namespace (http://maven.apache.org/POM/4.1.0), so the element is redundant.

Sources: mvnup source, tag maven-4.0.0-rc-7: impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/InferenceStrategy.java (applyModelVersionInference); mvnup source, tag maven-4.0.0-rc-7: impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/ModelVersionUtils.java

### 18. `ignored-elements` (CLEANUP)
**Remove ignored elements: model-level &lt;reports&gt; and plugin-level &lt;goals&gt;**

The 4.1.0 model marks &lt;reports&gt; (directly under &lt;project&gt;/&lt;profile&gt;) as 'Now ignored by Maven' and &lt;plugin&gt;&lt;goals&gt; as 'Unused by Maven'. Removing them changes nothing at build time.

Sources: Maven 4.0.0-rc-7 source: api/maven-api-model/src/main/mdo/maven.mdo (reports, Plugin.goals)

### 19. `scala-plugin-migration` (REQUIRED)
**Replace org.scala-tools:maven-scala-plugin by net.alchim31.maven:scala-maven-plugin 4.9.5**

The old plugin (unmaintained since 2011) calls add() on immutable lists returned by the Maven 4 API. scala-maven-plugin is its maintained successor with the same goals; 4.9.5 is the first version that works with Maven 4.

Sources: mvnup source, tag maven-4.0.0-rc-7: impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/PluginUpgradeStrategy.java (PLUGIN_MIGRATIONS)

### 20. `plugin-minimum-versions` (REQUIRED)
**Upgrade plugins whose version fails with Maven 4 to the lowest working version**

Only plugins known to fail, warn or depend on removed Maven 3 APIs under Maven 4 are changed, and only to the lowest version that works (mvnup's curated minimum for 4.0.0-rc-7; see PluginCatalog.UPGRADES). Property-based versions are updated where the property is defined. Versions inherited from an external parent are overridden in the topmost project POM. maven-shade-plugin with custom resource transformers and quarkus-maven-plugin with a Quarkus 2 platform are reported instead.

Sources: mvnup source, tag maven-4.0.0-rc-7: impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/PluginUpgradeStrategy.java; https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html#Update_few_necessary_plugins_to_Maven_4_version

### 21. `plugin-dependency-versions` (REQUIRED)
**Upgrade plugin dependencies that fail with Maven 4 (extra-enforcer-rules &gt;= 1.4)**

extra-enforcer-rules before 1.4 use a DependencyGraphBuilder API that Maven 4 no longer provides.

Sources: mvnup source, tag maven-4.0.0-rc-7: impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/PluginUpgradeStrategy.java (PLUGIN_DEPENDENCY_UPGRADES)

### 22. `flatten-ci-friendly` (CLEANUP)
**Remove flatten-maven-plugin when it only resolves CI-friendly versions**

Maven 4 fully supports CI-friendly versions (${revision}, ${sha1}, ${changelist}): the consumer POM it installs and deploys has them resolved, so a flatten-maven-plugin configured with flattenMode=resolveCiFriendliesOnly (and optionally updatePomFile) is unnecessary. Any other flatten configuration changes the published POM in other ways and is kept. A property used only for the plugin's version is removed with it.

Sources: https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html#CI-friendly_variables_without_flatten-maven-plugin; https://maven.apache.org/whatsnewinmaven4.html#Full_support_of_CI-friendly_variables; https://www.mojohaus.org/flatten-maven-plugin/flatten-mojo.html#flattenMode

### 23. `antrun-nashorn` (REQUIRED)
**Add org.openjdk.nashorn:nashorn-core 15.7 to maven-antrun-plugin executions that run JavaScript**

Maven 4 needs Java 17, which no longer ships the Nashorn JavaScript engine (removed in JDK 15), so Ant &lt;script language="javascript"&gt; fails with 'Unable to create javax script engine for javascript'. The standalone OpenJDK Nashorn registers itself through ServiceLoader; adding it as a plugin dependency restores the scripts without changing them.

Sources: mvnup source, tag maven-4.0.0-rc-7: impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/NashornCompatibilityStrategy.java; https://github.com/apache/maven/issues/12988; https://openjdk.org/jeps/372

### 24. `automatic-module-name` (REQUIRED)
**Make invalid Automatic-Module-Name manifest entries valid (dashes become dots)**

maven-archiver 3.3.0+ (used by the plugin versions that work with Maven 4, including Maven 4's default maven-jar-plugin) fails the build on an Automatic-Module-Name that is not a valid Java module name. An invalid name could never be used on the module path, so replacing dashes by dots (the JDK's own convention for automatic module names) does not break any working consumer. Note: the manifest value of the built JAR changes.

Sources: mvnup source, tag maven-4.0.0-rc-7: impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/ModuleNameFixStrategy.java; https://issues.apache.org/jira/browse/MSHARED-773

### 25. `filtered-binary-resources` (REQUIRED)
**Exclude binary files in filtered resource directories from filtering**

Maven 4 decodes filtered resources strictly as text, so binary files (e.g. .xlsx, fonts, keystores) in a directory with &lt;filtering&gt;true&lt;/filtering&gt; fail with MalformedInputException; Maven 3 copied them with silent corruption. Only extensions actually present in such directories are added to maven-resources-plugin's &lt;nonFilteredFileExtensions&gt; (merged with any existing list).

Sources: mvnup source, tag maven-4.0.0-rc-7: impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/ResourceFilteringStrategy.java; https://github.com/apache/maven/issues/12455; https://maven.apache.org/plugins/maven-resources-plugin/examples/binaries-filtering.html

### 26. `super-pom-plugin-versions` (REQUIRED)
**Pin plugin versions the Maven 3 super POM used to provide (antrun, assembly, dependency, release)**

Maven 3.9's super POM managed maven-antrun/assembly/dependency/release-plugin versions; Maven 4's super POM manages none, so a declaration without version now triggers the warning "'build.plugins.plugin.version' ... is missing" and resolves whatever version is newest. The version Maven 3.9 used is pinned in pluginManagement of the topmost project POM, which keeps the build exactly as it was. Skipped when a parent (local or external) manages the version.

Sources: Maven 3.9.11 and 3.9.16: maven-model-builder-&lt;version&gt;.jar!/org/apache/maven/model/pom-4.0.0.xml (super POM); Maven 4.0.0-rc-7 source: impl/maven-impl/src/main/resources/org/apache/maven/model/pom-4.1.0.xml (super POM); Maven 4.0.0-rc-7 source: impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelValidator.java (validate20PluginVersion)

### 27. `lifecycle-plugin-versions` (REQUIRED)
**Lock versions of default lifecycle plugins (Maven 4 warns about unlocked ones)**

Maven 4 warns 'Version not locked for default bindings plugins [...], you should define versions in pluginManagement' (MNG-6562) for every lifecycle plugin whose version comes from its built-in defaults; Maven 3 did not. The versions pinned are exactly the defaults Maven 4.0.0-rc-7 uses for an unpinned plugin, so the build behaves exactly as an unpinned Maven 4 build; the pin only locks them. They go into pluginManagement of the topmost project POM. Skipped for plugins whose version a POM or parent already sets, and when an external parent cannot be read.

Sources: Maven 4.0.0-rc-7 source: impl/maven-core/src/main/java/org/apache/maven/lifecycle/internal/builder/BuilderCommon.java (MNG-6562); Maven 4.0.0-rc-7 source: impl/maven-core/pom.xml (lifecycle.* default plugin versions); Maven 4.0.0-rc-7 source: impl/maven-core/src/main/java/org/apache/maven/lifecycle/providers/packaging/

### 28. `redundant-default-properties` (CLEANUP)
**Remove project.build.sourceEncoding / project.reporting.outputEncoding = UTF-8 (Maven 4 default)**

Maven 4's super POM defines both properties as UTF-8. A project-level definition with the same value is redundant, provided no parent (local or external) defines another value that the property would otherwise override. Expressions such as ${project.build.sourceEncoding} keep resolving to UTF-8.

Sources: Maven 4.0.0-rc-7 source: impl/maven-impl/src/main/resources/org/apache/maven/model/pom-4.1.0.xml (super POM)

### 29. `compiler-level-floor` (REQUIRED)
**Raise --source/--target/--release values the required build JDK no longer supports**

Maven 4 runs on Java 17+, whose javac rejects source/target levels below 7 (JEP 182 retirement; JDK 21+ rejects below 8). Maven 4.0.0-rc-7 itself reports a clear error for such levels. The level is raised to the lowest value the required build JDK accepts, nothing else is changed. Skipped when maven-toolchains-plugin selects a separate compiler JDK.

Sources: https://openjdk.org/jeps/182; Maven 4.0.0-rc-7 source: impl/maven-impl/src/main/java/org/apache/maven/impl/JdkSourceLevelSupport.java; https://maven.apache.org/docs/4.0.0-rc-7/release-notes.html (#12922)

### 30. `enforcer-require-maven-version` (REQUIRED)
**Update Enforcer requireMavenVersion ranges that exclude Maven 4.0.0-rc-7**

A range such as [3.8.8,4) makes the Enforcer fail the build on Maven 4. Ranges that exclude the target version are replaced by the target version itself (Enforcer semantics: 'at least'), which also documents that the migrated build needs Maven 4. Note that 4.0.0-rc-7 is lower than 4.0.0, so a range starting at 4.0.0 also excludes it.

Sources: mvnup source, tag maven-4.0.0-rc-7: impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/EnforcerVersionRangeStrategy.java; https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html#Install_and_use_Maven_4; https://maven.apache.org/enforcer/enforcer-rules/requireMavenVersion.html

### 31. `enforcer-require-java-version` (MODERNIZATION)
**Raise existing Enforcer requireJavaVersion rules to the required build JDK**

The minimum JDK that can run the migrated build (Maven 4 needs 17; plugins and the compile release may need more, see the Java section of the report) is recorded where the project already declares a minimum. Values that are already high enough are kept; ranges with an upper bound below the requirement are reported instead.

Sources: https://maven.apache.org/docs/history.html; https://maven.apache.org/enforcer/enforcer-rules/requireJavaVersion.html

### 32. `maven-config-options` (REQUIRED)
**Remove or rename .mvn/maven.config options that Maven 4 dropped**

Maven 4's command line no longer knows the no-op options -npr, -cpu, -up, -npu and -llr (deprecated no-ops in Maven 3; '-up' now even starts mvnup), so they fail with 'Unrecognized option'; removing them keeps the behaviour. -gs/-gt are deprecated in favour of -is/-it (same meaning). Password encryption options moved to the separate mvnenc tool and are reported. Each line of maven.config is one argument, so the file is edited line by line.

Sources: Maven 4.0.0-rc-7 source: impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/CommonsCliOptions.java and mvn/CommonsCliMavenOptions.java; Maven 4.0.0-rc-7 source: impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvn/MavenParser.java (parseMavenConfigOptions); https://maven.apache.org/guides/mini/guide-encryption-4.html

### 33. `maven-wrapper` (REQUIRED)
**Make the Maven Wrapper run Maven 4.0.0-rc-7 (only-script launcher 3.3.4)**

The migrated POMs (model 4.1.0) can only be built by Maven 4, so the wrapper's distributionUrl (and distributionSha256Sum, if present) must point at 4.0.0-rc-7. Jar-based wrapper launchers start Maven through its class-world configuration instead of bin/mvn and broke with Maven 4 betas and RCs (apache/maven#2520); they are replaced by the official 3.3.4 only-script launchers, which run the distribution's own bin/mvn. A project without a wrapper gets one (unless --no-wrapper), so every build uses Maven 4 and .mvn marks the root directory.

Sources: https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html#Install_and_use_Maven_4; https://maven.apache.org/tools/wrapper/; https://github.com/apache/maven/issues/2520; https://repo.maven.apache.org/maven2/org/apache/maven/wrapper/maven-wrapper-distribution/3.3.4/

### 34. `root-directory` (REQUIRED)
**Mark the project root (root="true") when there is no .mvn directory**

Without a .mvn directory or root="true" Maven 4 warns 'Unable to find the root directory' and ${project.rootDirectory}/${session.rootDirectory} are undefined. The Maven Wrapper (added unless --no-wrapper) creates .mvn; otherwise the 4.1.0 root attribute is set on the root POM.

Sources: https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html#Define_project.27s_root_directory; https://maven.apache.org/whatsnewinmaven4.html#Declaring_the_root_directory_and_directory_properties

### 35. `ci-java-version` (ERROR_FIX)
**Raise java-version in GitHub Actions workflows that run Maven to the required build JDK**

Maven 4 refuses to start on Java &lt; 17 ('Error: Apache Maven 4.x requires Java 17 or newer to run.'), and plugins or the compile release may need more. A literal java-version below the requirement in a workflow that invokes mvn/mvnw is raised to the required build JDK; the compile target of the project is unaffected. Matrix definitions are reported, not changed.

Sources: Maven 4.0.0-rc-7 source: apache-maven/src/assembly/maven/bin/mvn (Java check); https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html#Upgrade_build_environment_to_support_Java_17; https://github.com/actions/setup-java#usage

### 36. `core-extensions-review` (DETECTION)
**Report core extensions (.mvn/extensions.xml) for a manual Maven 4 compatibility check**

Core extensions hook into Maven internals that changed in Maven 4; the release notes ask users to check extension compatibility with the extension developers. There is no authoritative compatibility list, so they are reported rather than changed.

Sources: https://maven.apache.org/docs/4.0.0-rc-7/release-notes.html (Upgrading from Maven 3)

### 37. `ci-environment-review` (DETECTION)
**Report CI and environment files that run a system Maven 3 or an old JDK**

Builds started with a plain 'mvn' use whatever Maven the machine has (Maven 3 cannot read model 4.1.0), and container images or SDK pins may provide Java &lt; 17. There is no safe automatic mapping for these files (image tags, tool names), so they are reported. Using ./mvnw makes the Maven version follow the project.

Sources: https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html#Install_and_use_Maven_4; https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html#Upgrade_build_environment_to_support_Java_17

### 38. `removed-jdk-apis` (DETECTION)
**Report sources that use Java EE/CORBA APIs removed from the JDK the build now runs on**

Projects that targeted Java &lt;= 10 were often built on JDK 8, where javax.xml.bind, javax.annotation, CORBA etc. were part of the JDK. Maven 4 forces a JDK &gt;= 17 (JEP 320 removed these modules in JDK 11). Fixing it means adding dependencies, which changes the artifact, so it is reported.

Sources: https://openjdk.org/jeps/320; https://maven.apache.org/docs/history.html

### 39. `pom-review` (DETECTION)
**Report POM constructs Maven 4 warns about that need a manual decision**

System-scoped dependencies are deprecated (warning); importing a BOM built in the same reactor triggers a warning; subproject paths with ${...} are validated before interpolation. Each needs a decision that changes the build (new coordinates, a published BOM, fixed paths).

Sources: Maven 4.0.0-rc-7 source: impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelValidator.java (system scope); https://maven.apache.org/whatsnewinmaven4.html#New_packaging_type.3A_bom; mvnup source, tag maven-4.0.0-rc-7: impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/CompatibilityFixStrategy.java (warnAboutPropertyInterpolatedModulePaths); https://maven.apache.org/docs/4.0.0-rc-7/release-notes.html (MNG-8450)

### 40. `super-pom-review` (DETECTION)
**Report reliance on the removed 'release-profile' and on the new resources-filtered directories**

Maven 3.9's super POM had a 'release-profile' (activated by -DperformRelease=true) that attached source and javadoc JARs; Maven 4's super POM has none. The 4.1.0 super POM adds src/main/resources-filtered and src/test/resources-filtered (filtered) as default resource directories. Both change what a build produces, so they are reported.

Sources: Maven 3.9.11 and 3.9.16: maven-model-builder-&lt;version&gt;.jar!/org/apache/maven/model/pom-4.0.0.xml (super POM); Maven 4.0.0-rc-7 source: impl/maven-impl/src/main/resources/org/apache/maven/model/pom-4.1.0.xml (super POM)
