# Migration log

Every project `migrate.java` has been applied to. New entries are appended; existing entries are not changed.

---

## spring-petclinic

- **Date:** 2026-11-21
- **Project:** spring-petclinic (`org.springframework.samples:spring-petclinic:4.0.0-SNAPSHOT`): a single module
  with the external parent `org.springframework.boot:spring-boot-starter-parent:4.1.0` and the Maven Wrapper
  (3.9.16). It uses Checkstyle with nohttp, spring-javaformat, JaCoCo, git-commit-id and CycloneDX.
- **Target / environment:** Maven 4.0.0-rc-7 (through the wrapper), POM model 4.1.0, OpenJDK 25 (the project
  declares Java 17).
- **Result:** The migrated copy passes `./mvnw clean verify` with BUILD SUCCESS. 61 tests ran: 0 failures, 0 errors,
  2 skipped (the Docker-based MySQL Testcontainers tests; no Docker on this machine). This matches the
  Maven 3.9.16 baseline exactly. Running the script a second time prints "Nothing to migrate" and leaves every file
  byte-identical, and `--dry-run` modifies no file.
- **Changes the script made to the project (10):** the wrapper now downloads 4.0.0-rc-7. `pom.xml` gets the 4.1.0
  namespace and schemaLocation and `root="true"`, and its `<modelVersion>` is removed (inferred from the
  namespace). The pluginManagement pins maven-compiler-plugin 4.0.0-beta-5 and maven-install/deploy-plugin
  4.0.0-beta-3. The NoHttpCheck module in `src/checkstyle/nohttp-checkstyle.xml` gets an `allowlist` entry
  for the 4.1.0 namespace. There is 1 advisory: lifecycle plugins that the external parent does not manage are
  not version-locked. No such warning appeared.
- **Script changed:** Yes. Run 1 (the unchanged script) failed in `validate` with 5 nohttp Checkstyle violations:
  1. **New rule `nohttp-pom-namespace` (`NoHttpPomNamespaceRule`).** nohttp's built-in allowlist accepts
     `http://maven.apache.org/POM/4.0.0` but not `.../POM/4.1.0`, and nohttp 0.0.11 is the latest release. After
     the namespace switch, every project that runs nohttp over its POMs fails (here: `xmlns` and
     `xsi:schemaLocation` in `pom.xml`). The rule finds `maven-checkstyle-plugin` configurations in plugins,
     pluginManagement and profiles, in their plugin-level and execution configurations. It locates Checkstyle
     configs that are files inside the project (`configLocation`, including `${basedir}`/`${project.basedir}`/
     `${project.rootDirectory}` prefixes) or inline `<checkstyleRules>`. It then adds
     `^http://maven\.apache\.org/POM/4\.1\.0.*` to each `NoHttpCheck` module's `allowlist` property: it creates the
     property, or appends to an existing one with `&#10;`. The pattern is built from `Target.NAMESPACE` and
     mirrors nohttp's own 4.0.0 entry. The rule is idempotent: it skips modules whose allowlist already matches
     the namespace. A config on the class path or at a URL, or one that cannot be round-tripped, produces an
     advisory instead of a change. The rule runs right after `ModelVersionRule`, and only when a POM uses the
     4.1.0 namespace.
  2. **`REPORT.md` no longer contains literal `http://`.** The report the script writes into the project quoted
     the old and new namespace values, and the project's nohttp check scans all files (`${basedir}`, `**/*`).
     `Report.cell` now writes `http://` as `http&#58;//`, which renders identically in Markdown. This keeps the
     report from breaking URL-scanning builds.
  3. **`XElement.setAttr` writes line breaks and tabs as `&#10;`/`&#13;`/`&#9;`.** This is a general correctness
     fix needed for item 1: XML attribute-value normalization would turn a literal newline into a space, and
     that would merge two allowlist patterns into one.
  - Docs updated: README (rule count 41 → 42, *What it changes*, *Output*, *Known limitations*), SOURCES.md (A3
    nohttp sources, X18 experiment), docs/ARCHITECTURE.md (ordering, helper notes). `javac --release 17
    -Xlint:all -Werror` is clean. A synthetic fixture exercised the paths petclinic does not hit: appending to
    an inline allowlist, a CRLF/4-space config with an already-covered module, and a class-path config
    (advisory). The fixture was also idempotent.
- **Attempts:** 2 (run 1 failed with the nohttp violations; run 2 succeeded on a fresh copy after the fix).
- **Unresolved problems:** None. One note: Maven 4 logs a single new warning, `Could not transfer metadata
  /.meta/prefixes.txt from/to jvnet-nexus-releases (https://maven.java.net/...): certificate_expired`. It comes
  from a repository that a third-party dependency POM declares, not from the project, and it is triggered by
  Maven 4's remote-repository prefix discovery. It does not affect the build, and the script cannot fix it.

---

## spring-petclinic (re-run after script change)

- **Date:** 2026-11-22
- **Project:** spring-petclinic. Same project as the previous entry, migrated again from its committed state
  (`git HEAD` on branch `migration/ai`).
- **Target / environment:** Maven 4.0.0-rc-7 (through the wrapper), POM model 4.1.0, OpenJDK 25.
- **Result:** `./mvnw clean verify` ends with BUILD SUCCESS: 61 tests, 0 failures, 0 errors, 2 skipped (the
  Docker-based MySQL Testcontainers tests). This is unchanged from the previous run. The script made 14 changes
  in 3 files, the previous 10 plus 4 `${basedir}` rewrites. `--dry-run` modified no file, and a second run
  prints "Nothing to migrate". `./mvnw -Pcss generate-resources` also succeeds with the rewritten libsass paths.
- **Script changed:** Yes.
  - **`legacy-expressions` now rewrites `${basedir}` to `${project.basedir}` in all POM values.** Before, it
    rewrote it only in repository URLs. Reason: the Maven Model Builder 4.0.0-rc-7 documentation ("Model
    Interpolation") lists `project.basedir` and marks `pom.basedir` and `basedir` "(deprecated)". The previous
    run left PetClinic's four `${basedir}` uses (Checkstyle `sourceDirectories`/`propertyExpansion`, and libsass
    `inputPath`/`outputPath` in the `css` profile) unchanged, because Maven 4 rc-7 still resolves them without a
    warning. The user pointed out the deprecation. Exceptions: values inside `<activation><file>`, where the same
    page says `${basedir}` "is not deprecated in this context", and builds that define a property named
    `basedir`, which would take precedence. A fixture confirmed both the activation exception and idempotency.
  - Docs updated: README (*What it changes*) and SOURCES.md (new source D15).
- **Attempts:** 1 (first run after the change succeeded).
- **Unresolved problems:** None.


---

## quarkus-super-heroes

- **Date:** 2026-11-23
- **Project:** quarkus-super-heroes (`io.quarkus.sample:super-heroes:1.0`), branch `migration/ai`. It is a `pom`
  aggregator with 9 subprojects that have no parent: 7 Quarkus 3.36.3 services (Java and Kotlin, REST, gRPC,
  Kafka/Avro, Hibernate Reactive/ORM, Quinoa/React UI), a Roq docs site and a JMeter load-test module. Every
  subproject has its own `.mvn/wrapper` (Maven 3.9.15, or 3.9.6 for jmeter); the root wrapper uses 3.9.9. The CI
  required check (`simple-build-test.yml`) builds each service with `cd <module> && ./mvnw clean verify`.
- **Target / environment:** Maven 4.0.0-rc-7 (through the wrappers), POM model 4.1.0, OpenJDK 25 (the project
  declares `maven.compiler.release` 25), Docker Desktop for the Quarkus Dev Services/Testcontainers.
- **Result:** The script made 137 changes in 20 files, with 4 advisories (mapstruct processor transitive
  dependencies; mapstruct-processor has none, and every module compiles). The changes: model 4.1.0 namespace and
  inferred `modelVersion`, `root="true"` and `<subprojects>` on the aggregator, maven-compiler-plugin 4.0.0-beta-5
  through the `compiler-plugin.version` property, install/deploy-plugin 4.0.0-beta-3, locked lifecycle plugins,
  `<sources><source><targetVersion>`, Kotlin source directories moved to `<sources>`, mapstruct
  `annotationProcessorPaths` → `processor` dependencies, `post-integration-test` → `after:integration-test`, and
  all 10 wrappers set to rc-7.
  - Root reactor `./mvnw clean verify`: 9 of 10 projects succeed, 430 tests, 0 failures, 0 errors, 3 skipped.
  - CI-style `cd <module> && ./mvnw clean verify` for each subproject: all 7 services and the docs site succeed
    with the same 430 tests.
  - `scripts/jmeter` fails in both cases (see *Unresolved problems*).
  - `--dry-run` modified no file, and a second run prints "Nothing to migrate". The files written into the
    project are byte-identical to the validated copy.
- **Script changed:** Yes.
  - **`wrapper-distribution` also migrates subproject wrappers.** Before, the rule read only
    `.mvn/wrapper/maven-wrapper.properties` in the project root. Run 1 left the 9 subproject wrappers on Maven 3.9.x.
    The root reactor build was fine, but `cd rest-heroes && ./mvnw verify`, the command CI runs, failed on the
    migrated POM with Maven 3.9.15 ("Malformed POM … Unrecognised tag: 'sources'", "'modelVersion' is missing").
    The rule now also handles `<dir>/.mvn/wrapper/maven-wrapper.properties` for the directory of every POM in the
    build, with the same URL/checksum logic, and it stays idempotent. It finds the directories from the discovered
    POMs and does not scan the file system. The engine is unchanged.
  - Docs updated: README (*What it changes*; new *Known limitations* entry saying a subproject's own
    `.mvn/maven.config`/`maven.properties`/`extensions.xml` are not rewritten), SOURCES.md (experiment X19), and
    the rule's `// Source:` comment and sources (`Src.EXPERIMENT`). The rule count stays 42. `javac --release 17
    -Xlint:all -Werror` is clean.
- **Attempts:** 2 (run 1: the root build passed but the subproject wrappers were not migrated; run 2 on a fresh
  copy after the fix: all subproject builds pass).
- **Unresolved problems:** None caused by the migration. One note: `scripts/jmeter` (jmeter-maven-plugin 3.8.0)
  fails `verify` with "Failed requests: 240" (100 %). Its test plan sends HTTP requests to a running rest-fights on
  `localhost:8082`, and nothing is listening there during a plain build. The unmigrated project fails the same way
  with its own Maven 3.9.6 wrapper, and CI does not build this module. It needs the application running, so the
  script cannot fix it. Maven 4 also logs "problems were encountered while building the effective model" warnings
  for third-party dependency POMs (e.g. `io.smallrye.config:smallrye-config-common:3.17.2`); they do not come from
  the project's POMs.
