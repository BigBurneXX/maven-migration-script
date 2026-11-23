# Sources

Every source used to design and verify `migrate.java`. All were consulted between 2026-11-18 and 2026-11-20.
Rule comments in `migrate.java` and the *Source* column of `REPORT.md` refer to these entries.

## Official Maven documentation

| # | Source | Used for |
|---|---|---|
| D1 | What's new in Maven 4 — https://maven.apache.org/whatsnewinmaven4.html | Model 4.1.0, subprojects, new artifact types (`processor`), `bom` packaging, root directory and `${project.rootDirectory}`/`${session.*}`, `<sources>`, parent/version inference, subproject discovery, CI-friendly versions without flatten plugin, consumer POM and `maven.consumer.pom.flatten`, `.mvn/maven-user.properties`, removal of `${pom.*}`, Super POM plugin version warning, before/after phases, compiler 4.0.0-beta-3+ for new types |
| D2 | Starting with Maven 4 (migration guide) — https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html | Wrapper and enforcer as places to configure Maven 4, duplicate plugin declarations, removed directory properties (`executionRootDirectory`, `multiModuleProjectDirectory`), `pre-`/`post-` phases, install/deploy at end, root directory definition, `<subprojects>`, automatic versioning, CI-friendly without flatten, `bom` packaging, `<sources>` |
| D3 | Maven Upgrade Tool (mvnup) — https://maven.apache.org/tools/mvnup.html | Feature list of the official upgrade tool (compatibility fixes, inference, plugin upgrades) |
| D4 | Maven 4.0.0-rc-7 release notes — https://maven.apache.org/docs/4.0.0-rc-7/release-notes.html | rc-7 as last release candidate; mvnup fixes (war/ear plugins, Nashorn, toolchains, module names); FATAL error for wrong parent `relativePath` (#13191, MNG-5146); default lifecycle plugin versions externalized (#13137) |
| D5 | Release history — https://maven.apache.org/docs/history.html | Confirmation that no Maven 4.0.0 GA exists |
| D6 | Maven Central metadata — https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/maven-metadata.xml and `.../org/apache/maven/plugins/<plugin>/maven-metadata.xml` | Latest Maven version (4.0.0-rc-7); available Maven 4 plugin versions (compiler 4.0.0-beta-5, install/deploy/clean 4.0.0-beta-3, resources/jar 4.0.0-beta-2, source 4.0.0-beta-1) |
| D7 | POM reference for model 4.1.0 — https://maven.apache.org/ref/4.0.0-rc-7/api/maven-api-model/maven.html and XSD https://maven.apache.org/xsd/maven-4.1.0.xsd | Elements/attributes of 4.1.0 (`root`, `preserve.model.version`, `subprojects`, `sources`/`source`, `activation/packaging`, `condition`), deprecations, element order |
| D8 | Introduction to profiles — https://maven.apache.org/guides/introduction/introduction-to-profiles.html | `packaging` property activation (3.9.0) vs. `<packaging>` activation; property/file/jdk/os activation semantics; `condition` |
| D9 | Configuring Apache Maven — https://maven.apache.org/configure.html | `.mvn/maven.config`, `.mvn/jvm.config`, `MAVEN_ARGS` |
| D10 | Maven Wrapper — https://maven.apache.org/tools/wrapper/ | `distributionUrl`, `distributionSha256Sum`, `distributionType` |
| D11 | Guide to Working with Multiple Subprojects in Maven 4 — https://maven.apache.org/guides/mini/guide-multiple-modules-4.html | Reactor collection and ordering ("the order declared in the `<subprojects>` element (if no other rule applies)") |
| D12 | Maven Compiler Plugin 4.x — https://maven.apache.org/plugins/maven-compiler-plugin-4.x/ and the plugin descriptor (`META-INF/maven/plugin.xml`) of maven-compiler-plugin 4.0.0-beta-5 and 3.16.0 | `<sources>` support, deprecated/removed parameters (`annotationProcessorPaths`, `compilerArgument`, `compilerArguments`, `compilerVersion`, `forceJavacCompilerUse`, `forceLegacyJavacApi`, `useIncrementalCompilation` → `incrementalCompilation` mapping), removed `source`/`target` default (4.0.0-beta-2), 3.x defaults (1.8 since 3.11.0) |
| D13 | ASF distribution checksums — https://archive.apache.org/dist/maven/maven-4/4.0.0-rc-7/binaries/apache-maven-4.0.0-rc-7-bin.zip.sha512 | Verifying the SHA-256 written into `maven-wrapper.properties` (computed from the archive, matched against the official SHA-512) |
| D14 | JEP 182: Policy for Retiring javac -source and -target Options — https://openjdk.org/jeps/182 | Retired Java levels → toolchains |
| D15 | Maven Model Builder 4.0.0-rc-7, "Model Interpolation" — https://maven.apache.org/ref/4.0.0-rc-7/compat/maven-model-builder/ | `project.basedir`; `pom.basedir` and `basedir` marked "(deprecated)"; `${basedir}` in file-based profile activation "is not deprecated in this context" (rule `legacy-expressions`) |

## Maven 4.0.0-rc-7 source code

Tag `maven-4.0.0-rc-7` of https://github.com/apache/maven (source archive
https://archive.apache.org/dist/maven/maven-4/4.0.0-rc-7/source/apache-maven-4.0.0-rc-7-src.zip).

| # | File | Used for |
|---|---|---|
| C1 | `impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/*Strategy.java` (ModelUpgrade, CompatibilityFix, Inference, PluginUpgrade, DuplicateElement, DeduplicateDependencies, EnforcerVersionRange, ModuleNameFix, NashornCompatibility, RepositoryHttpsUpgrade, ResourceFiltering, Source, ToolchainPlugin), `AbstractUpgradeGoal.java`, `PluginUpgrade.java` | The official migration rules: phase map, combine attributes, deprecated expressions, relativePath fix, inference rules, plugin minimum versions/migrations/plugin dependency upgrades, duplicate handling, enforcer widening, module name fix, Nashorn version, https mapping, binary extension list, source migration, toolchains, `.mvn/extensions.xml` fixes |
| C2 | `impl/maven-impl/src/main/java/org/apache/maven/impl/JdkSourceLevelSupport.java` | Which Java levels need which JDK |
| C3 | `api/maven-api-model/src/main/mdo/maven.mdo` | Model 4.1.0 fields, deprecations (`reports`, plugin `goals`, notifier `address`, `sourceDirectory`, `scriptSourceDirectory`, `testSourceDirectory`, `resources`), Source defaults |
| C4 | `impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelInterpolator.java` | `pom.` prefix only for non-build requests; unprefixed model reflection |
| C5 | `impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelValidator.java` | "only specify relativePath or groupId/artifactId in modelVersion 4.1.0", duplicate checks, system scope, LATEST/RELEASE |
| C6 | `impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelBuilder.java` | Subproject discovery (only without `<subprojects>`/`<modules>` in the file model, `Files.list` order) |
| C7 | `impl/maven-core/src/main/java/org/apache/maven/internal/transformation/impl/DefaultConsumerPomBuilder.java` | Consumer POM downgrade failure for `pom` packaging, `preserve.model.version`, `bom` transformation |
| C8 | `impl/maven-impl/src/main/java/org/apache/maven/impl/model/profile/ConditionParser.java`, `ConditionFunctions.java`, `ConditionProfileActivator.java` | Condition syntax and property lookup (also model properties) |
| C9 | `impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/CommonsCliOptions.java`, `mvn/MavenParser.java`, `BaseParser.java`, `LookupInvoker.java` | CLI options (`--debug` = JDWP, `-X/--verbose`, deprecated `-gs/-gt`), `maven.config` parsing, deprecated `maven.properties`, user properties precedence |
| C10 | `impl/maven-core/pom.xml` (`lifecycle.*` properties) and `impl/maven-core/src/main/java/org/apache/maven/lifecycle/providers/packaging/*LifecycleMappingProvider.java` | rc-7 default lifecycle plugin versions and plugins bound per packaging |
| C11 | `apache-maven/src/assembly/maven/conf/maven-user.properties`, `maven-system.properties` (binary distribution `conf/`) | Loading of `${session.rootDirectory}/.mvn/maven-user.properties` |

## Other artifacts inspected

| # | Source | Used for |
|---|---|---|
| A1 | `org.apache:apache:33` parent POM (Maven Central) | Real-world external parent defining `maven.compiler.source/target/release` (experiment X13) |
| A2 | Apache Maven 3.9.6 and 4.0.0-rc-7 binary distributions (`mvn -h`) | Comparing CLI options; building fixtures before/after migration |
| A3 | nohttp-checkstyle README — https://github.com/spring-io/nohttp/blob/main/nohttp-checkstyle/README.adoc; `io.spring.nohttp:nohttp:0.0.11` (latest release, Jan 2023): `io/spring/nohttp/allowlist.txt` and `NoHttpCheck.class` (`javap`) | NoHttpCheck's `allowlist` property (regexes separated by `&#10;`) is added to the built-in allowlist; the built-in list contains `^http://maven\.apache\.org/POM/4\.0\.0.*` but no 4.1.0 entry (rule `nohttp-pom-namespace`) |

## Experiments

Run with Maven 4.0.0-rc-7 on OpenJDK 17.0.2 (fixtures also built with Maven 3.9.6 before migration). Rules
marked "verified" in `migrate.java` rely on these results.

| # | Finding |
|---|---|
| X1 | maven-compiler-plugin 3.16.0 ignores `<build><sources><source><targetVersion>` (compiles with its default); 4.0.0-beta-5 honours it. `<sources>` are inherited by child projects. |
| X2 | A child's `<sources>` are merged with the inherited ones. A child declaring the same main Java source again triggers "Duplicate enabled source detected … First enabled source wins" (the child's) → overridden Java levels are routed through the `maven.compiler.release` property. |
| X3 | Declaring any resources `<source>` replaces the default `src/main/resources` (as `<resources>` did) → all resource entries are migrated, including default ones. `<source>` resources work with maven-resources-plugin 3.x. |
| X4 | With rc-7: resources 4.0.0-beta-2, install/deploy/clean 4.0.0-beta-3 work; only install/deploy 4.x defer to the end of the build; jar 4.0.0-beta-2 installs/deploys the main jar twice; source 4.0.0-beta-1 fails (`NoSuchMethodError ProjectManager.getCompileSourceRoots`). |
| X5 | maven-enforcer-plugin 3.5.0 in the same build makes maven-install-plugin 4.0.0-beta-3 fail ("MavenProject cannot be cast to org.apache.maven.api.Project"); 3.6.0, 3.6.1, 3.6.2 and 3.7.0 work. |
| X6 | rc-7 leaves `${pom.version}`, `${session.executionRootDirectory}` and `${executionRootDirectory}` uninterpolated; `${maven.multiModuleProjectDirectory}` and `${version}` still resolve; `pre-clean` still works as alias; `after:clean` runs with `mvn clean`. |
| X7 | `<parent/>`, dependencies on subprojects without `<groupId>`/`<version>`, and 4.1.0-namespace POMs without `<modelVersion>` build. |
| X8 | `<type>processor</type>` works for Lombok (scope `provided` keeps it out of consumers' compile scope); for AutoService the transitive dependencies are put on `--class-path`, not `--processor-path`, and compilation fails. `annotationProcessorPaths` still works with compiler 4.0.0-beta-5. |
| X9 | `<packaging>bom</packaging>` publishes a flattened 4.0.0 consumer POM with packaging `pom`. |
| X10 | `<activation><packaging>` works; a `pom`-packaged POM using it fails at install ("cannot be downgraded to model version 4.0.0 … set preserve.model.version=true" or flattening). |
| X11 | External parent with a different POM at `../pom.xml`: rc-7 warns and suggests `<relativePath/>`. |
| X12 | `-cpu` or `-npu` in `.mvn/maven.config` aborts rc-7 ("Error parsing program arguments"); `--debug` is accepted but no longer means verbose. |
| X13 | With the external parent `org.apache:apache:33` (defines `maven.compiler.source/target`) and a release declared via `<targetVersion>`, compiler 4.0.0-beta-5 passes `--source` and `--release` and javac fails; empty `maven.compiler.source/target` overrides fix it. |
| X14 | Without any declared Java level, compiler 4.x warns "No explicit value set for --release or --target" and targets the running JDK (3.11+ defaulted to 1.8). |
| X15 | Maven 3.9.6: a child's `maven.compiler.source/target` 1.8 is ignored when the parent sets `maven.compiler.release` 11 (class file version 55). |
| X16 | `<condition>` has no `null` literal ("Unknown variable: null") and no method calls; conditions also read POM properties. |
| X17 | End-to-end: six fixture projects (multi-module with BOM/profiles/Lombok, CI-friendly with flatten plugin, external parent with custom directories, Java level overrides, plain single module, CRLF/tab/ISO-8859-1 "kitchen sink") build with Maven 3.9.6, migrate, re-run unchanged (idempotent), are untouched by `--dry-run`, and build with rc-7 (`clean install`) without Maven warnings. |
| X18 | spring-petclinic (Spring Boot 4.1.0 parent, `maven-checkstyle-plugin` 3.6.0 with nohttp-checkstyle 0.0.11 scanning `${basedir}/**/*`, Maven 4.0.0-rc-7 on OpenJDK 25): after the switch to the 4.1.0 namespace the nohttp check fails on `pom.xml` (`xmlns` and `xsi:schemaLocation`) and on the `REPORT.md` written into the project. With the `allowlist` pattern `^http://maven\.apache\.org/POM/4\.1\.0.*` on the NoHttpCheck module and `http&#58;//` in the report, `mvn clean verify` succeeds (61 tests, as with Maven 3.9.16). |
| X19 | quarkus-super-heroes (aggregator without inheritance; every subproject has its own `.mvn/wrapper`, and CI builds each one with `cd <module> && ./mvnw verify`; OpenJDK 25): with only the root wrapper on rc-7, a subproject wrapper still on Maven 3.9.15 fails on the migrated POM ("Unrecognised tag: 'sources'", "'modelVersion' is missing"). With every subproject wrapper on rc-7, each subproject builds on its own with Maven 4.0.0-rc-7 (430 tests, the same as the root reactor build). |
