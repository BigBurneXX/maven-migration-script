# Sources

Every source used to design, implement and validate the migration scripts. All sources were accessed on
**2026-10-22**. "Authoritative" means published or maintained by the Apache Maven project or the OpenJDK project
(official documentation, release notes, the Maven source code at the release tag, the issue tracker of
`apache/maven`). "Secondary" covers everything else, including my own experiments.

The IDs (S1, S2, ...) are used in the code next to every rule (`source` field of each rule and comments) and in
`--format json` output.

## Version and release information

| ID | Source | Version described | Type | Used for |
|----|--------|-------------------|------|----------|
| S1 | Maven release history, <https://maven.apache.org/docs/history.html> | all 3.x / 4.x releases | authoritative | Determining the latest Maven 4 release: **4.0.0-rc-7 (2026-09-24 on the history page)**; there is **no GA 4.0.0 yet**. Java 17 requirement of every 4.0.0 RC. Default of `--maven-version`. |
| S2 | Maven Central metadata, <https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/maven-metadata.xml> | `<latest>`/`<release>` = 4.0.0-rc-7 | authoritative | Cross-check of S1 (no newer 4.x artifact exists). |
| S3 | Maven 4.0.0-rc-7 release notes, <https://maven.apache.org/docs/4.0.0-rc-7/release-notes.html> | 4.0.0-rc-7 | authoritative | Upgrade procedure (`mvnup`), rc-7 fixes relevant to rules (parent inference MNG-8708, relativePath mismatch MNG-5146, BOM import fixes, mvnup fixes #12989/#12985/#13013/#12991/#12685, `-Dmaven.maven3Personality` hint, "last RC before GA"). Note: the page states its publication date as 2026-10-21 while S1 lists 2026-09-24 for the release. |

## Official Maven 4 documentation

| ID | Source | Version described | Type | Used for |
|----|--------|-------------------|------|----------|
| S4 | What's new in Maven 4, <https://maven.apache.org/whatsnewinmaven4.html> | Maven 4.0.0 (page states content as of Oct 2025+) | authoritative | Feature inventory evaluated in the report: model 4.1.0, consumer vs build POM, `maven.consumer.pom.flatten`, `root` attribute, `${project.rootDirectory}`/`${session.*Directory}`, `<sources>`, parent/version inference, subproject discovery, CI-friendly versions, `bom` packaging, `before:`/`after:`/`all`/`each` phases, deprecation of `pre-*`/`post-*`, condition-based profile activation, optional profiles `-P?`, `--fail-on-severity`, removal of `${pom.*}`, Java 17 requirement, mvnenc, Maven Resolver 2, `-b concurrent`, mvnup, mvnsh, "always lock plugin versions". Rules: model-version, legacy-expressions, phase-aliases, subprojects, subproject-discovery, parent-inference, dependency-inference, flatten-plugin, bom-packaging, root-marker, lock-plugin-versions. |
| S5 | Migrate to Maven 4 guide, <https://maven.apache.org/guides/mini/guide-migration-to-mvn4.html> | Maven 4.0.0 | authoritative | Required changes: duplicate plugin declarations, removed `executionRootDirectory` / `multiModuleProjectDirectory` properties, pre/post phases, root directory warning and the two ways to fix it, `<subprojects>`, inference, CI-friendly without flatten plugin, `bom` packaging, changed `installAtEnd`/`deployAtEnd` defaults, wrapper/enforcer/CI updates. Rules: duplicate-declarations, legacy-expressions, phase-aliases, root-marker, enforcer-ranges, maven-wrapper, flatten-plugin, bom-packaging. |
| S6 | Maven Upgrade Tool (mvnup), <https://maven.apache.org/tools/mvnup.html> | Maven 4.0.0-rc-4+ | authoritative | Overall strategy list (model upgrade, inference, compatibility fixes, plugin upgrades); `mvnup` is recommended as a complement in the README. Rules: model-version, inherited-coordinates. |
| S7 | Password Encryption (Maven 4), <https://maven.apache.org/guides/mini/guide-encryption-4.html> | Maven 4.0.0 | authoritative | `settings-security4.xml`, legacy dispatcher, `mvnenc init/encrypt/diag`; encryption is user-level only (nothing to migrate inside a project). Check: encrypted passwords in project settings files; maven-config rule (`-ep`/`-emp`). |
| S8 | Maven Wrapper, <https://maven.apache.org/tools/wrapper/> | Wrapper 3.3.4 | authoritative | `distributionUrl`, `distributionSha256Sum` semantics; maven-wrapper rule. The wrapper scripts (3.3.x, `only-script`) read `$scriptDir/.mvn/wrapper/maven-wrapper.properties`, i.e. the properties next to the `mvnw` that is run, so a subproject with its own wrapper uses its own Maven version (read in `mvnw`/`mvnw.cmd` of wrapper 3.3.4, accessed 2026-11-02; found on quarkus-super-heroes, whose CI runs `./mvnw` in each subproject). |
| S14 | Lifecycle reference, <https://maven.apache.org/ref/4.0.0-rc-7/maven-impl-modules/maven-core/lifecycles.html> | 4.0.0-rc-7 | authoritative | **Not reachable (HTTP 404)**; replaced by the source of `DefaultLifecycleRegistry` (S11f). |

## Apache Maven issues

| ID | Source | Version | Type | Used for |
|----|--------|---------|------|----------|
| S9 | apache/maven#12435 "CI-friendly + versionless dependencies", <https://github.com/apache/maven/issues/12435> | fixed before rc-7 | authoritative | Decided **not** to warn about CI-friendly parents with versionless dependencies (fixed in core). |
| S10 | apache/maven#12434 "property-interpolated module paths", <https://github.com/apache/maven/issues/12434> | fixed (rc-7 also lists #12924) | authoritative | Only an info note for `${...}` in module paths (the script cannot follow them). |

## Maven source code (release tag `maven-4.0.0-rc-7`, commit `6d8f301b38af7399b36b862969d520974944f0b9`)

Repository: <https://github.com/apache/maven> (shallow clone of the tag). All entries are authoritative because they
are the implementation of the target version. Paths are relative to the repository root.

| ID | File(s) | Used for |
|----|---------|----------|
| S11a | `impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/mvnup/goals/*Strategy.java` (ModelUpgrade, Inference, CompatibilityFix, DuplicateElement, DeduplicateDependencies, PluginUpgrade, PluginUpgrade/PluginMigration records, ModuleNameFix, NashornCompatibility, EnforcerVersionRange, RepositoryHttpsUpgrade, ResourceFiltering, Source, ToolchainPlugin) | The source of `mvnup`. Plugin minimum versions and reasons (plugin-upgrades), phase mapping (phase-aliases), `combine.*` valid values, `${version}`/`${basedir}` replacements, relativePath fix, HTTPS mappings, Automatic-Module-Name fix, Nashorn 15.7, enforcer range widening, duplicate element/declaration handling. Also showed where mvnup is **too aggressive** (removes profile/plugin dependency versions that core does not infer, removes reactor `dependencyManagement` entries, removes `modelVersion`) - see the report. |
| S11b | `impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelBuilder.java` | Exact inference semantics: `transformFileToRaw`/`inferParentVersion`/`inferDependencyVersion` (only top-level `dependencies` and `dependencyManagement`, not profiles or plugin dependencies), parent GAV inference via relativePath (default `..`, also for `${...}` parent versions), subproject discovery (only `pom` packaging, model > 4.0.0, no explicit list), `mismatchRelativePathAndGA` (explicit wrong relativePath = FATAL, default probe = WARNING suggesting `<relativePath/>`), `wrongParentRelativePath` (FATAL), modelVersion inference from namespace. Rules: parent-relative-path, parent-inference, dependency-inference, subproject-discovery, discovery of migrated projects. |
| S11c | `impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelValidator.java` | Duplicate dependency/plugin/execution = error; "only specify relativePath or groupId/artifactId in modelVersion 4.1.0" warning; `<modules>` deprecated / both modules+subprojects error; missing plugin version = warning; expressions in 4.1.0 coordinates. Rules: duplicate-declarations, parent-inference, subprojects. |
| S11d | `impl/maven-impl/src/main/resources/org/apache/maven/model/pom-4.1.0.xml` (super POM) | `project.build.sourceEncoding` and `project.reporting.outputEncoding` default to UTF-8, `project.build.outputTimestamp` default, `resources-filtered`. Rule: encoding-properties; check: filtered binary resources. |
| S11e | `impl/maven-core/pom.xml` (`lifecycle.*` properties), `impl/maven-core/src/main/java/org/apache/maven/lifecycle/PluginVersions.java` | Default plugin versions bound by 4.0.0-rc-7: clean 3.5.0, compiler 3.16.0, deploy 3.2.0, ear 3.4.0, ejb 3.3.0, install 3.2.0, jar 3.5.1, plugin 3.16.0, rar 3.1.0, resources 3.5.0, site 3.22.0, surefire 3.6.0, war 3.5.1. Rules: plugin-upgrades, lock-plugin-versions. |
| S11f | `impl/maven-core/src/main/java/org/apache/maven/internal/impl/DefaultLifecycleRegistry.java` | Maven 4 phase tree and aliases (`pre-clean`->`before:clean`, ..., `generate-sources`->`sources`, ...). Rule: phase-aliases (only the deprecated pre/post aliases are rewritten). |
| S11g | `impl/maven-impl/src/main/java/org/apache/maven/impl/model/DefaultModelInterpolator.java` | `pom.` prefix not accepted for `BUILD_PROJECT` requests; un-prefixed `${version}`/`${basedir}` still resolved; `${project.rootDirectory}` uses `findMandatoryRoot` (fails without a root). The whole model, including plugin `<configuration>`, is interpolated with the project's properties, so an enforcer `<version>${java.version}</version>` is evaluated with the property's value (use for enforcer-ranges added 2026-10-30; confirmed by the spring-petclinic Maven 3 and 4 builds, where `requireJavaVersion ${java.version}` is enforced with the property's value). Rules: legacy-expressions, root-marker, enforcer-ranges (property-based versions). |
| S11h | `api/maven-api-model/src/main/mdo/maven.mdo` | Fields new in 4.1.0 (`root`, `preserve.model.version`, `subprojects`, `sources`, activation `packaging`/`condition`), fields deprecated or 4.0.0-only (`modules`, project/profile `reports`, plugin `goals`, notifier `address`, `sourceDirectory` & co.). Rule: deprecated-elements; feature evaluation. |
| S11i | `impl/maven-core/src/main/java/org/apache/maven/internal/transformation/impl/DefaultConsumerPomBuilder.java` | Consumer POM: strips `root`, `modules`, `subprojects`, `relativePath`; fails install/deploy of a `pom` project whose consumer POM cannot be downgraded to 4.0.0 unless flattening or `preserve.model.version`; BOMs always self-contained. Rules: flatten-plugin, bom-packaging; safety argument for subprojects/root. |
| S11j | `impl/maven-core/src/main/java/org/apache/maven/project/DefaultProjectBuilder.java` | `<sources>` handling: legacy directories that differ from the default fail the build when `<sources>` is used. Reason for **not** migrating `sourceDirectory` to `<sources>`. |
| S11k | `impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/CommonsCliOptions.java`, `.../mvn/CommonsCliMavenOptions.java`, `.../mvn/MavenParser.java` | Full Maven 4 option set; `-gs`/`-gt` deprecated for removal (use `-is`/`-it`); `.mvn/maven.config` = one argument per line, `#` comments. Rule: maven-config. |
| S11l | `apache-maven/src/assembly/maven/conf/maven-user.properties`, `maven-system.properties` | `.mvn/maven-user.properties` (and the deprecated `.mvn/maven.properties`) are user properties; project `.mvn/settings.xml`/`extensions.xml`. Rule: flatten-plugin (`maven.consumer.pom.flatten`); user-property resolution. |
| S11m | `impl/maven-core/src/main/java/org/apache/maven/execution/MavenSession.java` | `getExecutionRootDirectory()` deprecated in favour of `getTopDirectory()`. Rule: legacy-expressions. |
| S11n | `impl/maven-impl/src/main/java/org/apache/maven/impl/model/profile/*.java`, `DefaultProfileActivationContext.java` | Profile activation in Maven 4: property activation still uses only user/system properties (plus a `packaging` pseudo property), file activation supports `${basedir}`, `${project.basedir}`, `${project.rootDirectory}`; JDK activation semantics. Check: profiles that can never activate on Java 17+. |
| S11o | `src/mdo/model-version.vm` | Which model fields force a model version (phases are plain strings and do not). Safety argument for consumer POM downgrade. |
| S11p | `impl/maven-core/src/main/java/org/apache/maven/lifecycle/providers/packaging/BomLifecycleMappingProvider.java`, `impl/maven-core/src/main/java/org/apache/maven/graph/DefaultGraphBuilder.java` | `bom` packaging lifecycle (install/deploy) and its conversion to `pom`. Rule: bom-packaging. |
| S11q | `apache-maven/src/assembly/maven/bin/mvn` | Launcher still sets `-Dmaven.multiModuleProjectDirectory` (so the replacement is a modernization, not a fix). Rule: legacy-expressions. |
| S11r | `impl/maven-core/src/main/java/org/apache/maven/lifecycle/internal/builder/BuilderCommon.java`, `impl/maven-core/src/main/java/org/apache/maven/lifecycle/providers/packaging/*LifecycleMappingProvider.java` | The "Version not locked for default bindings plugins" warning and the plugins bound per packaging. Rule: lock-plugin-versions. |
| S11s | `impl/maven-core/src/main/java/org/apache/maven/project/collector/MultiModuleCollectionStrategy.java`, `impl/maven-impl/src/main/java/org/apache/maven/impl/model/rootlocator/DefaultRootLocator.java` | Root directory detection (`.mvn` or `root="true"`). Rule: root-marker. |
| S11t | `impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/BaseParser.java` | `.mvn/maven.properties` (and `~/.m2/maven.properties`) are **deprecated**: "Please rename to 'maven-user.properties'. Support for 'maven.properties' will be removed in Maven 4.1.0." Found because a migrated fixture produced this warning with 4.0.0-rc-7. Rules: maven-properties-file, flatten-plugin (writes `.mvn/maven-user.properties`). |

## OpenJDK

| ID | Source | Version | Type | Used for |
|----|--------|---------|------|----------|
| S15 | JEP 330 Launch Single-File Source-Code Programs, <https://openjdk.org/jeps/330> | JDK 11 | authoritative | Language decision: `java migrate_v1.java` works on every JDK >= 11 (in-memory compilation, needs `jdk.compiler`). |
| S16 | JEP 458 Launch Multi-File Source-Code Programs, <https://openjdk.org/jeps/458> | JDK 22 | authoritative | Language decision: multi-file launch is not available on Java 17, therefore `migrate_v2.java` compiles `v2/src/main/java` in memory itself via `javax.tools`. |

| S17 | JEP 400 UTF-8 by Default, <https://openjdk.org/jeps/400> (accessed 2026-10-29) | JDK 18 | authoritative | Why all shipped sources are pure ASCII: before JDK 18, javac (and the source launcher) read sources in the platform charset. Found as a real failure on Temurin 17 (S12). |

## Development tooling and real-world POMs (secondary)

| ID | Source | Used for |
|----|--------|----------|
| S18 | Maven Central `maven-metadata.xml` of `org.junit:junit-bom` (6.1.3), `com.google.errorprone:error_prone_core` (2.51.0), `com.uber.nullaway:nullaway` (0.14.2), `com.puppycrawl.tools:checkstyle` (14.3.0), `maven-checkstyle-plugin` (3.6.0), `com.diffplug.spotless:spotless-maven-plugin` (3.10.4), `com.palantir.javaformat:palantir-java-format` (2.102.0), accessed 2026-10-22 | Versions in `v2/pom.xml` (development build only). |
| S19 | Eclipse Temurin JDK 17.0.20.1 via <https://api.adoptium.net/v3/binary/latest/17/ga/windows/x64/jdk/hotspot/normal/eclipse>, accessed 2026-10-22 | Running both versions and the fixture runner on Java 17 (validation of the Java 17 baseline). |
| S20 | `org.apache:apache:33` and `org.springframework.boot:spring-boot-starter-parent:3.3.5` POMs (Maven Central, read from the local repository after the fixture builds), accessed 2026-10-22 | Real-world external parents in the `external-parents` fixture; showed that Apache parent 33 sets `maven.compiler.target=7` and maps `maven.compiler.release` from it in a JDK 9+ profile (fixture adapted, and the "external parent may configure the compiler differently" note). Spring Boot's parent defines `<java.version>17</java.version>` and `<maven.compiler.release>${java.version}</maven.compiler.release>` (verified in the 3.3.5 POM), which is why the java-release rule raises or adds `java.version` in Spring Boot families. |
| S21 | spring-io/nohttp: built-in allowlist `nohttp/src/main/resources/io/spring/nohttp/allowlist.txt` (<https://github.com/spring-io/nohttp>, `main` and the 0.0.11 jar from Maven Central; contains `^http://maven\.apache\.org/POM/4\.0\.0.*`, no 4.1.0 entry), `NoHttpCheck.java` (`allowlist`/`allowlistFileName` properties are **added** to the default allowlist via `RegexHttpMatcher.addHttpAllow`), Maven Central `io/spring/nohttp/nohttp-checkstyle/maven-metadata.xml` (latest = release = 0.0.11, lastUpdated 2023-01-10); maven-checkstyle-plugin `check` goal, `configLocation` ("Potential values are a filesystem path, a URL, or a classpath resource. [...] resolved as resource, URL, then file", default `sun_checks.xml`), <https://maven.apache.org/plugins/maven-checkstyle-plugin/check-mojo.html>; that a relative file path is found relative to the project directory is not stated there and was observed in the spring-petclinic build (`src/checkstyle/nohttp-checkstyle.xml`); accessed 2026-10-30 | Rule nohttp-allowlist. Found by migrating spring-petclinic: Maven 4.0.0-rc-7 `verify` failed with `NoHttp: http:// URLs are not allowed but got 'http://maven.apache.org/POM/4.1.0'`. |

## Experiments and validation (secondary, reproducible)

| ID | What | Used for |
|----|------|----------|
| S12 | Apache Maven **3.9.16** and **4.0.0-rc-7** binary distributions from Maven Central (`apache-maven-<v>-bin.zip`), run on OpenJDK 25 / Windows 11 | (a) `.mvn/maven.config` is one argument per line in both versions; (b) `-cpu`, `-npu`, `-npr`, `-emp`, `-ep` are accepted by 3.9.16 and rejected by 4.0.0-rc-7, `-gs`/`-gt` are deprecated, `-llr` is already rejected by 3.9.1+; (c) Maven 3.9.16 already rejects duplicated scalar POM tags and maven-jar-plugin >= 3.1.x already rejects invalid `Automatic-Module-Name`s; (d) every buildable fixture builds with 3.9.16 before and with 4.0.0-rc-7 after migration (see `tests/`); (e) Maven 3.9.16 refuses a migrated POM: `[FATAL] 'modelVersion' of '4.1.0' is newer than the versions supported by this version of Maven: [4.0.0]` (2026-11-02, `subproject-wrappers` fixture), so every wrapper that builds a migrated POM must point at Maven 4 (maven-wrapper rule). |
| S13 | Round-trip of a POM through the JDK DOM + `Transformer` and through Python's `xml.etree.ElementTree` (scratch experiment, reproduced in the report) | Language decision: both rewrite or drop formatting/comments, so a custom lossless tokenizer is used. mvnup itself uses the third-party lossless library DomTrip (`eu.maveniverse.maven.domtrip`, seen in `impl/maven-cli/pom.xml`, S11a). |

## Claims that could not be verified against an authoritative source

* **`installAtEnd`/`deployAtEnd` now default to `true`** (S5). No such default exists in Maven core at rc-7 (S11
  searched); it is presumably a default of the Maven 4 versions of the install/deploy plugins. The script therefore
  does **not** remove explicit `installAtEnd`/`deployAtEnd` settings.
* **Maven 3 used last-wins for duplicate dependencies.** Stated by mvnup's `DeduplicateDependenciesStrategy` javadoc
  (S11a), which itself says the resolver uses first-wins for same-depth conflicts. The script follows mvnup (keeps
  the last declaration) and always emits a warning when the duplicates differ.
* **Maven 4 decodes filtered resources strictly as UTF-8** (mvnup `ResourceFilteringStrategy` javadoc, S11a). Not
  verified in core; the script only warns (with the concrete non-UTF-8 files it found).
* **Old plugin versions fail with Maven 4** (minimum versions table). Taken from mvnup (S11a); each version was not
  re-tested individually. The fixtures exercise compiler, surefire, jar, enforcer, antrun, install, deploy, clean,
  resources and flatten with Maven 4.0.0-rc-7.
* **`maven-checkstyle-plugin` 3.6.0 needs Java 21** (mvnup `minJdk`, S11a); not verified.
