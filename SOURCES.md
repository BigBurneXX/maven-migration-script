# Sources

Every source used to build `migrate.java`. All were accessed on **2026-11-13** unless noted otherwise.

- **Type**: *A* = authoritative (Apache Maven project, OpenJDK, plugin descriptors published by the plugin authors, Maven source code). *S* = secondary.
- **Read** = fetched and read in this work. **Cited** = referenced through another source (e.g. linked from mvnup's source) without reading it directly.
- ⚠ marks a claim that could not be verified against an authoritative source, or that an authoritative source contradicts.

Rule ids refer to `RuleInfo.id` in `migrate.java`; each rule's own `sources` list repeats the references next to the code.

## 1. Maven release, documentation and announcements

| # | Source (URL) | Version described | Type | Used for |
|---|---|---|---|---|
| 1 | https://maven.apache.org/docs/history.html (Read) | all releases; 4.0.0-rc-7 dated 2026-09-24, "Maven 4.0+ (not yet GA)", Java 17 | A | Target version (`Target.MAVEN_VERSION`), Java floor 17 (`Target.MAVEN_MIN_JAVA`), `enforcer-require-java-version`, `removed-jdk-apis` |
| 2 | https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/maven-metadata.xml (Read) | lists up to 4.0.0-rc-7 (`<release>4.0.0-rc-7`), 3.9.16, 3.10.0 | A | Confirming that no 4.0.0 GA exists |
| 3 | https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/4.0.0-rc-7/ (Read; `apache-maven-4.0.0-rc-7-bin.zip` and `.sha512`) | 4.0.0-rc-7 | A | `Target.MAVEN_DISTRIBUTION_SHA256` (SHA-256 computed locally; the file's SHA-512 matched Central's `.sha512`), rule `maven-wrapper` |
| 4 | https://maven.apache.org/docs/4.0.0-rc-7/release-notes.html (Read) | 4.0.0-rc-7 | A | Target version; mvnup recommendation; #12922 (source-level error → `compiler-level-floor`); #13202/MNG-5146 (relativePath → `parent-relative-path`); #12685 war/ear in mvnup list; MNG-8450 (BOM import warnings → `pom-review`); #2520/#12889 (wrapper) |
| 5 | https://maven.apache.org/whatsnewinmaven4.html (Read) | Maven 4 (text mentions 4.0.0-rc-7) | A | Model 4.1.0, subprojects, parent inference, reactor dependency inference, subproject discovery, root attribute and directory properties, BOM packaging, `<sources>`, condition-based activation, before:/after:/all/each phases, `--fail-on-severity`, consumer POM and flattening, removal of `${pom.*}`, encryption, resolver, mvnsh, mvnup. Rules: `model-version-4.1.0`, `modules-to-subprojects`, `parent-inference`, `reactor-dependency-versions`, `managed-reactor-dependencies`, `subproject-discovery`, `deprecated-pom-expressions`, `removed-directory-properties`, `root-directory`, `lifecycle-phase-aliases`, `flatten-ci-friendly`. ⚠ It states Maven 4 defaults `installAtEnd`/`deployAtEnd` to true; the plugin descriptors (#37) show this holds only for the 4.x plugins, not for the 3.2.0 versions rc-7 binds by default, so explicit `true` is **not** removed. |
| 6 | https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html (Read) | Maven 4 RCs | A | Three-step migration; Java 17; wrapper/enforcer/CI places to update; duplicate plugin declarations fail; removed directory properties; pre-/post- phases; model 4.1.0 features; CI-friendly without flatten; BOM packaging; `<sources>`. Rules: `duplicate-declarations`, `removed-directory-properties`, `lifecycle-phase-aliases`, `root-directory`, `maven-wrapper`, `enforcer-require-maven-version`, `ci-java-version`, `ci-environment-review`, `flatten-ci-friendly`, `plugin-minimum-versions` |
| 7 | https://maven.apache.org/tools/mvnup.html (Read) | mvnup, Maven ≥ 4.0.0-rc-4 | A | List of mvnup features, `check`/`apply`, options; mvnup decision (REPORT.md §3) |
| 8 | https://maven.apache.org/tools/wrapper/index.html (Read) | Maven Wrapper 3.3.x | A | Wrapper types (`only-script` default), `distributionUrl`, `distributionSha256Sum`, "works with Maven 3.x or later"; rule `maven-wrapper` |
| 9 | https://api.github.com/repos/apache/maven/releases (Read) | GitHub releases of apache/maven | A | Cross-check of the release list |
| 10 | https://github.com/apache/maven/issues/2520 and PR https://github.com/apache/maven/pull/12889 (Read via GitHub API) | 4.0.0-beta-5 … rc-6, fixed in rc-7 | A | Jar-based Maven Wrapper broke with Maven 4 (`maven.mainClass`); justification for replacing jar-based launchers in `maven-wrapper` |
| 11 | WebSearch "Apache Maven 4.0 release announcement 2026" (results: release-catalog.apache.org pages for rc-4/rc-5/rc-6, cwiki "Maven 4.0.0 GA checklist", speakerdeck talks, besthub.dev articles) | various | S | Only to confirm that no GA announcement exists; superseded by #1 and #2 |

## 2. Maven source code at tag `maven-4.0.0-rc-7`

Downloaded as https://codeload.github.com/apache/maven/zip/refs/tags/maven-4.0.0-rc-7 (Read). All entries are *A*, version 4.0.0-rc-7.

| # | File | Used for (rules / decisions) |
|---|---|---|
| 12 | `impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/ModelUpgradeStrategy.java`, `ModelVersionUtils.java` | `model-version-4.1.0` (namespace, schema location `http://maven.apache.org/POM/4.1.0 https://maven.apache.org/xsd/maven-4.1.0.xsd`), `modules-to-subprojects`, `lifecycle-phase-aliases` (the six phase mappings), `model-version-element` |
| 13 | `…/mvnup/goals/InferenceStrategy.java` | `redundant-child-coordinates`, `parent-inference`, `reactor-dependency-versions`, `managed-reactor-dependencies`, `subproject-discovery`, `model-version-element` (and the deviations listed in REPORT.md §3) |
| 14 | `…/mvnup/goals/CompatibilityFixStrategy.java` | `invalid-combine-attributes`, `deprecated-pom-expressions`, `parent-relative-path`, `pom-review` (module paths with expressions); repository-expression and undefined-property handling evaluated (REPORT.md §3) |
| 15 | `…/mvnup/goals/DeduplicateDependenciesStrategy.java`, `DuplicateElementStrategy.java` | `duplicate-declarations`, `duplicate-pom-elements` (list-container set; ⚠ that Maven 4's parser *rejects* duplicated scalar elements is mvnup's statement and was not reproduced with a real Maven run) |
| 16 | `…/mvnup/goals/EnforcerVersionRangeStrategy.java` | `enforcer-require-maven-version` |
| 17 | `…/mvnup/goals/PluginUpgradeStrategy.java`, `PluginUpgrade.java`, `PluginMigration.java` | `PluginCatalog.UPGRADES` and `DEPENDENCY_UPGRADES`, `plugin-minimum-versions`, `plugin-dependency-versions`, `scala-plugin-migration`, shade custom-transformer and Quarkus checks. ⚠ The per-plugin reasons are mvnup's statements (many only say "Maven 4 compatibility"); they were not reproduced plugin by plugin. ⚠ mvnup records `minJdk 21` for maven-checkstyle-plugin 3.6.0, but the plugin's own descriptor says Java 1.8 (#36); the descriptor is used. |
| 18 | `…/mvnup/goals/ModuleNameFixStrategy.java` | `automatic-module-name` (cites MSHARED-773, Cited) |
| 19 | `…/mvnup/goals/NashornCompatibilityStrategy.java` | `antrun-nashorn` (nashorn-core 15.7; cites apache/maven#12988, Cited) |
| 20 | `…/mvnup/goals/ResourceFilteringStrategy.java` | `filtered-binary-resources` (binary extension list; cites apache/maven#12455, Cited. ⚠ The claim that Maven 4 decodes filtered resources strictly was not reproduced) |
| 21 | `…/mvnup/goals/RepositoryHttpsUpgradeStrategy.java` | `https-repositories` (well-known URL mapping) |
| 22 | `…/mvnup/goals/SourceStrategy.java`, `ToolchainPluginStrategy.java`, `StrategyOrchestrator.java`, `AbstractUpgradeStrategy.java`; `api/maven-api-cli/.../mvnup/UpgradeOptions.java` | mvnup comparison; why `<sources>` and the toolchain strategy are not used (REPORT.md §3, §8) |
| 23 | `impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelBuilder.java` | parent resolution and the FATAL/WARNING for a mismatched relativePath (`parent-relative-path`); `transformFileToRaw`/`inferDependencies`/`inferParentVersion` (`reactor-dependency-versions`, `parent-inference`; inference only for project-level dependencies and dependencyManagement); subproject discovery conditions (`subproject-discovery`, `PomIndex.discoveredSubprojects`); `getEnhancedProperties` (`basedir` available in repository URLs) |
| 24 | `impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelValidator.java` | duplicate plugins/executions, `deprecated modules element` warning (project level only), "only specify relativePath or groupId/artifactId in modelVersion 4.1.0" warning (`parent-inference`), combine.* validation (`invalid-combine-attributes`), system-scope deprecation (`pom-review`), plugin version missing warning (`super-pom-plugin-versions`) |
| 25 | `impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelInterpolator.java` | `pom.` prefix not supported at validation level 4.0 (`deprecated-pom-expressions`) |
| 26 | `impl/maven-impl/src/main/java/org/apache/maven/impl/JdkSourceLevelSupport.java` | Minimum `--source` per JDK (`JavaVersions.minimumSourceLevel`, `compiler-level-floor`) |
| 27 | `impl/maven-core/src/main/java/org/apache/maven/lifecycle/PluginVersions.java`, `impl/maven-core/pom.xml` (`lifecycle.*` properties) | `PluginCatalog.MAVEN4_DEFAULT_VERSIONS` (`lifecycle-plugin-versions`, `--verify` classification) |
| 28 | `impl/maven-core/src/main/java/org/apache/maven/lifecycle/providers/packaging/*LifecycleMappingProvider.java`, `internal/impl/DefaultLifecycleRegistry.java` | `PluginCatalog.lifecyclePlugins` (bindings per packaging, clean and site lifecycles) |
| 29 | `impl/maven-core/src/main/java/org/apache/maven/lifecycle/internal/builder/BuilderCommon.java` (and its IT `its/core-it-suite/.../MavenITmng6562WarnDefaultBindings.java`, seen in a search) | New Maven 4 warning "Version not locked for default bindings plugins" (MNG-6562) → `lifecycle-plugin-versions`. Confirms the what's-new statement that Maven 4 warns about relying on default plugin versions. |
| 30 | `impl/maven-core/src/main/java/org/apache/maven/internal/transformation/impl/DefaultConsumerPomBuilder.java`; `src/mdo/model-version.vm`; `api/maven-api-model/src/main/mdo/maven.mdo` | Consumer POMs of pom-packaged projects fail when a 4.1.0-only element remains; `transformPom` removes model-level but not profile-level `<subprojects>` → `modules-to-subprojects` keeps profile `<modules>`. The `.mdo` lists the 4.1.0-only elements and the deprecated `reports`/`Plugin.goals` (`ignored-elements`). |
| 31 | `impl/maven-impl/src/main/resources/org/apache/maven/model/pom-4.0.0.xml`, `pom-4.1.0.xml` (super POMs) | `SuperPom.MAVEN4_PROPERTIES` (UTF-8 encodings, fixed `outputTimestamp`), no plugin management, no `release-profile`, `resources-filtered` dirs → `redundant-default-properties`, `super-pom-plugin-versions`, `super-pom-review`, `--verify` classification |
| 32 | `impl/maven-core/src/main/java/org/apache/maven/DefaultMaven.java` (`validatePrerequisitesForNonMavenPluginProjects`) | `prerequisites` |
| 33 | `impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/CommonsCliOptions.java`, `mvn/CommonsCliMavenOptions.java`, `mvn/MavenParser.java` | Removed/deprecated options and one-argument-per-line parsing of `.mvn/maven.config` → `maven-config-options`, `MavenConfig` |
| 34 | `impl/maven-cli/.../invoker/BaseParser.java`, `LookupContext.java`, `impl/maven-impl/.../rootlocator/DefaultRootLocator.java` | `session.rootDirectory`/`session.topDirectory` are user properties; `maven.multiModuleProjectDirectory` handling → `removed-directory-properties` |
| 35 | `apache-maven/src/assembly/maven/bin/mvn` | Launcher error "Apache Maven 4.x requires Java 17 or newer to run." → `ci-java-version` (`preventedError`) |

## 3. Artifacts on Maven Central (descriptors, distributions)

| # | Artifact (all from https://repo.maven.apache.org/maven2/) | Type | Used for |
|---|---|---|---|
| 36 | Plugin JARs, `META-INF/maven/plugin.xml` (`requiredJavaVersion`/`requiredMavenVersion`) and class-file major version: maven-compiler-plugin 3.11.0 and 4.0.0-beta-4; exec-maven-plugin 3.5.0; maven-enforcer-plugin 3.5.0; flatten-maven-plugin 1.2.7; maven-shade-plugin 3.5.0; maven-remote-resources-plugin 3.0.0; maven-surefire/failsafe/surefire-report-plugin 3.5.2; scala-maven-plugin 4.9.5; maven-resources-plugin 3.3.1; maven-jar-plugin 3.4.1; maven-install/deploy-plugin 3.1.4; maven-clean-plugin 3.5.0; jaxb2-maven-plugin 3.2.0; quarkus-maven-plugin 3.26.0; gmavenplus-plugin 4.2.0; maven-war-plugin 3.4.0; maven-ear-plugin 3.4.0; maven-bundle-plugin 5.1.1; bnd-maven-plugin 5.1.0; maven-checkstyle-plugin 3.6.0; maven-toolchains-plugin 3.2.0; maven-antrun-plugin 3.1.0; spring-boot-maven-plugin 3.0.0 | A | Java requirement of every chosen version (all ≤ 17), `PluginCatalog.JAVA_REQUIREMENTS` |
| 37 | maven-install-plugin 3.2.0, maven-deploy-plugin 3.2.0 (plugin.xml) | A | `installAtEnd`/`deployAtEnd` default `false` (contradicts #5, see ⚠ there) |
| 38 | maven-release-plugin 3.0.1 (plugin.xml) | A | `useReleaseProfile` default `false` (`super-pom-review`) |
| 39 | `org/apache/maven/plugins/maven-help-plugin/maven-metadata.xml` (release 3.5.2) | A | `Verifier.EFFECTIVE_POM_GOAL` |
| 40 | `org/apache/maven/wrapper/maven-wrapper-distribution/3.3.4/maven-wrapper-distribution-3.3.4-only-script.zip`; `maven-wrapper-distribution/maven-metadata.xml` (release 3.3.4) | A | Embedded `mvnw`/`mvnw.cmd` (section 11, SHA-256 recorded), `Target.WRAPPER_VERSION` |
| 41 | `apache-maven-3.9.11-bin.zip` (`lib/maven-model-builder-3.9.11.jar!/org/apache/maven/model/pom-4.0.0.xml`); `maven-model-builder-3.9.16.jar`; `maven-model-builder-3.10.0.jar` | A | Maven 3.9 super POM: managed antrun 3.1.0, assembly 3.7.1, dependency 3.7.0, release 3.0.1 and the `release-profile` (identical in 3.9.11 and 3.9.16) → `super-pom-plugin-versions`, `super-pom-review`, `--verify` classification. Maven 3.9.11 was also used for `--verify` tests. |
| 42 | `org/apache/maven/apache-maven/4.0.0-rc-7/apache-maven-4.0.0-rc-7-bin.zip` | A | Maven 4 used for `--verify` tests and full builds of migrated fixtures |

## 4. Other references cited by rules

| # | Source | Type | Status | Used for |
|---|---|---|---|---|
| 43 | https://openjdk.org/jeps/182 (retiring javac -source/-target) | A | Cited, ⚠ not fetched; the same schedule is encoded in #26 | `compiler-level-floor` |
| 44 | https://openjdk.org/jeps/320 (remove Java EE and CORBA modules, JDK 11) | A | Cited, ⚠ not fetched | `removed-jdk-apis` |
| 45 | https://openjdk.org/jeps/372 (remove Nashorn, JDK 15) | A | Cited, ⚠ not fetched; mvnup #19 states the same | `antrun-nashorn` |
| 46 | https://openjdk.org/jeps/330 (single-file source launcher), https://openjdk.org/jeps/458 (multi-file launcher, JDK 22) | A | Cited, ⚠ not fetched (JEP 458 is given in the task statement) | Language decision |
| 47 | https://github.com/apache/maven/issues/12988 | A | Cited via #19 | `antrun-nashorn` |
| 48 | https://github.com/apache/maven/issues/12455 | A | Cited via #20 | `filtered-binary-resources` |
| 49 | https://issues.apache.org/jira/browse/MSHARED-773 | A | Cited via #18 | `automatic-module-name` |
| 50 | https://maven.apache.org/docs/3.8.1/release-notes.html (http blocker) | A | Cited, ⚠ not fetched | `https-repositories` |
| 51 | https://maven.apache.org/enforcer/enforcer-rules/requireMavenVersion.html, …/requireJavaVersion.html | A | Cited, ⚠ not fetched ("a plain version means at least" is standard Maven range semantics; also used by mvnup #16) | `enforcer-require-maven-version`, `enforcer-require-java-version` |
| 52 | https://maven.apache.org/plugins/maven-resources-plugin/examples/binaries-filtering.html | A | Cited, ⚠ not fetched (default non-filtered extensions jpg, jpeg, gif, bmp, png taken from knowledge of maven-filtering) | `filtered-binary-resources` |
| 53 | https://www.mojohaus.org/flatten-maven-plugin/flatten-mojo.html#flattenMode | A | Cited, ⚠ not fetched | `flatten-ci-friendly` |
| 54 | https://maven.apache.org/pom.html#Inheritance | A | Cited, ⚠ not fetched | `redundant-child-coordinates` |
| 55 | https://maven.apache.org/guides/mini/guide-encryption-4.html | A | Cited (linked from #5), ⚠ not fetched | `maven-config-options` (mvnenc) |
| 56 | https://github.com/actions/setup-java#usage | A | Cited, ⚠ not fetched | `ci-java-version` (`java-version` key) |

## 5. Code, repositories and test material examined

| # | What | Type | Used for |
|---|---|---|---|
| 57 | Maven 4.0.0-rc-7 source tree (#12–#35) | A | Rule semantics, as listed |
| 58 | Own fixture projects (not shipped): single-module with CRLF/BOM/tabs and many legacy constructs; multi-module with profiles, `${revision}`, property-managed plugin versions, jar-based wrapper 3.1.0, `.mvn/maven.config`, core extension `maven-build-cache-extension:1.0.1`; project with an external parent chain in a fake local repository; ISO-8859-1 encoded POM | — | Phase 1/2 tests, `--verify` runs (0 unexpected differences), full `./mvnw install` with Maven 4.0.0-rc-7 |
| 59 | Temurin JDK 17.0.21 (https://api.adoptium.net/v3/binary/latest/17/ga/windows/x64/jdk/hotspot/normal/eclipse) | — | Running `java migrate.java` on a real JDK 17 |
| 60 | Development tools (not shipped): Error Prone 2.52.0 + dataflow-errorprone 3.41.0-eisop1, google-java-format 2.0.0, Checkstyle 14.4.0, PMD 7.29.0 (Central, GitHub releases) | — | Quality gates (AGENTS.md) |

Maven's own integration tests (`its/core-it-suite`) were not run; only the name of `MavenITmng6562WarnDefaultBindings` was seen while searching the source.

## Claims that could not be verified or that conflict

1. ⚠ Maven 4 default `installAtEnd`/`deployAtEnd = true` (#5) is contradicted by the default plugin versions' descriptors (#37). Treated as false; nothing is removed.
2. ⚠ mvnup's `minJdk 21` for maven-checkstyle-plugin 3.6.0 (#17) is contradicted by its descriptor (`requiredJavaVersion 1.8`, #36).
3. ⚠ The per-plugin failure reasons in mvnup's upgrade table (#17) are mvnup's statements; the script trusts them as the Maven project's curated list but did not reproduce each failure.
4. ⚠ "Maven 4 rejects duplicated scalar POM elements" (#15) and "Maven 4 decodes filtered resources strictly" (#20) come from mvnup's source and were not reproduced.
5. ⚠ JEP and plugin documentation pages in §4 were not fetched; their content is standard and partly mirrored in the Maven source (#26).
6. The what's-new statement "Maven 4 will issue a warning if you rely on default versions defined in Maven's Super POM" (#5) **was verified**: the warning is MNG-6562 in `BuilderCommon` (#29), and it appeared in a real rc-7 build of a test fixture before `lifecycle-plugin-versions` was added.
