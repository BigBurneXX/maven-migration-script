# Report: Maven 3 → Maven 4 migration script

Sources are cited as S-numbers (see [SOURCES.md](SOURCES.md)). All facts about Maven 4 were taken from the official
documentation and from the Maven source code at the `maven-4.0.0-rc-7` tag, and the important ones were checked
with real Maven 3.9.16 / 4.0.0-rc-7 builds (S12).

## 0. Target versions

* **Maven:** there is **no GA Maven 4 yet** (checked 2026-10-22 and again 2026-10-29). The latest 4.x release is
  **4.0.0-rc-7** (S1, S2), announced as the last RC before GA (S3). It is the default of `--maven-version`.
* **Java:** `--java-version`, default 21. Maven 4 needs Java **17** to run and nothing else (no other runtime
  requirement in S1, S3, S4); older bytecode targets remain possible via `--release`/toolchains.

## 1. Language decision

**Constraint:** the script must run on a machine with only an OS and a JDK.

**Candidates and criteria**

| Criterion | Java (source launch) | POSIX shell | PowerShell | Python 3 | Node / Groovy / Kotlin script / JBang | mvnup / OpenRewrite |
|-----------|---------------------|-------------|------------|----------|---------------------------------------|---------------------|
| Available with OS + JDK (Linux, macOS, Windows, CI) | **Yes everywhere** - the JDK is required for Maven 4 anyway | Not on Windows | Not on Linux/macOS by default | Not on Windows, not guaranteed on CI images | Extra runtime/compiler download | Need Maven 4 / plugin downloads |
| XML that keeps comments and formatting | JDK DOM/Transformer rewrites the declaration, attribute quoting/whitespace, character references (**verified**, S13) → solved with an own offset-preserving tokenizer (~400 lines, no dependencies) | No parser; regex edits are not structure-aware | `[xml]` normalises on save | ElementTree drops comments, XML declaration, CDATA, renames namespaces (**verified**, S13); lxml needs pip | Needs libraries | Lossless (mvnup uses the DomTrip library, S11a) |
| Robustness / error handling | Static typing, exceptions, strict decoding, SAX double check | Weak | Moderate | Good | Good | Good |
| Testability | JUnit, in-memory file system, fixture runner | Poor | Pester | pytest | Good | - |
| Maintainability (humans and AI) | Typed, IDE support, Error Prone/NullAway/Checkstyle | Poor for 2,000+ lines | Moderate | Good | Good | Recipes/strategies are fixed |
| Portability | Identical on all OSes (pure ASCII sources, `java.nio`) | Bash-isms, GNU vs BSD tools | Windows-centric | Good once installed | Good once installed | Good |

**Decision: Java.** Phase 1 is `migrate_v1.java`, a single-file source program (JEP 330, JDK 11+, S15). Phase 2 is a
package in `v2/`; because multi-file source launch needs JDK 22 (JEP 458, S16), `migrate_v2.java` is a small
single-file launcher that compiles the package **in memory** with `javax.tools` and runs it (nothing is written to
disk). **Assumed runtime: a JDK 17 or newer** (`java` on the PATH; a JRE is not enough because the compiler is
needed). Both versions are verified on Temurin 17.0.20 and OpenJDK 25.

**Trade-offs:** more code than a script on top of a lossless XML library would need (the XML layer is our own);
a JDK instead of a JRE; ~1-2 s start-up for in-memory compilation. **What would change the decision:** if Maven 4
(with `mvnup`) were installed everywhere and its rule set sufficed, a thin wrapper around `mvnup apply` would be
less code; if a Python with lxml were guaranteed on all machines, Python would be a reasonable alternative.

## 2. Changes the script performs

Each rule is listed with what it does, why it is safe, and its source. "Required" rules cannot be disabled;
modernizations have opt-out flags. All changes are logged; the order is the execution order.

### 2.1 Required for Maven 4 (or replacing something deprecated for removal)

| Rule | What | Why safe | Source |
|------|------|----------|--------|
| `duplicate-elements` | Removes duplicate single-valued elements, keeps the last. | Maven 4's reader rejects them; last-wins is how lenient readers behaved. Maven 3.9 already rejects them in build POMs, so this rarely triggers. | S11a, S12 |
| `duplicate-declarations` | Removes identical duplicate dependencies/plugins/executions; for conflicting dependencies keeps the last and **warns**; conflicting plugins/executions are only reported. | Duplicates are errors in Maven 4 (S11c). Plugins are never merged automatically (could lose executions). | S5, S11a, S11c |
| `combine-attributes` | Removes `combine.children`/`combine.self` values other than append/merge resp. override/merge/remove. | Maven 3 ignored invalid values (default merge); removing keeps that behaviour. | S11a |
| `model-version` | modelVersion, namespace and the POM entry of `xsi:schemaLocation` → 4.1.0. | Needed for all 4.1.0 features; consumer POMs are still published as 4.0.0 (S11i); none of the features used blocks that downgrade (S11o). | S4, S5, S6, S11a |
| `deprecated-elements` | Removes project/profile `<reports>` and plugin-level `<goals>`, moves notifier `<address>` into `<configuration>`. | Ignored since Maven 3 / not part of model 4.1.0 / deprecated (S11h). | S11h |
| `legacy-expressions` | `${pom.*}` → `${project.*}`; `${version}`, `${groupId}`, `${artifactId}`, `${basedir}` → `${project.*}`; `${session.executionRootDirectory}`/`${executionRootDirectory}` → `${session.topDirectory}`; `${maven.multiModuleProjectDirectory}` → `${project.rootDirectory}` (in text, CDATA and attributes). | `pom.` is not resolved in Maven 4 builds (S11g); the others resolve to the same values. Skipped if the user defines a property with that name. | S4, S5, S11g, S11m, S11q |
| `phase-aliases` | `pre-/post-clean`, `-integration-test`, `-site` → `before:`/`after:`. Note about the behaviour change of former `post-*` executions. | Maven 4 maps them to exactly these phases already (aliases, S11f); the rename removes the dependency on deprecated aliases. | S4, S5, S11f |
| `parent-relative-path` | Fixes an explicit `relativePath` that points nowhere or at another POM (to the in-project parent, or `<relativePath/>` for repository parents); adds `<relativePath/>` where `../pom.xml` is an unrelated POM. | Fatal error / warning in Maven 4 (S11b); the fix points Maven at the parent it was declared to use. | S11a, S11b |
| `plugin-upgrades` | Raises plugin versions (literal or via the defining property) to mvnup's Maven 4 minimum and, unless `--minimal-plugin-upgrades`, lifecycle plugins to Maven 4's own default versions; replaces 4.0.0 pre-releases; replaces `org.scala-tools:maven-scala-plugin`; extra-enforcer-rules ≥ 1.4. Skips (with warning) shade with custom transformers, Quarkus < 3, plugins needing a newer JDK. | Versions are those mvnup requires (S11a) or Maven 4 binds itself (S11e). | S11a, S11e |
| `automatic-module-name` | `-` → `.` in literal `Automatic-Module-Name`. | Upgraded archivers reject invalid module names (S11a); jar plugin ≥ 3.1 already does (S12). | S11a, S12 |
| `antrun-nashorn` | Adds `org.openjdk.nashorn:nashorn-core:15.7` to antrun running JavaScript. | JDK 17+ has no JavaScript engine. | S11a |
| `enforcer-ranges` | Widens `requireMavenVersion` (upper bound → `5)`) and `requireJavaVersion` (upper bound removed) when they exclude the targets; reports what cannot be widened. `${...}` versions are resolved with the project's properties first; only unresolvable ones, or ones that resolve to an excluding range (the property is not edited), are reported. | Otherwise every build fails (S5). | S5, S11a, S11g |
| `maven-properties-file` | Renames `.mvn/maven.properties` → `.mvn/maven-user.properties`. | Deprecated, ignored from Maven 4.1.0 (warning seen in a real 4.0.0-rc-7 build). | S11t, S12 |
| `repository-https` | Maven Central / repository.apache.org HTTP URLs → canonical HTTPS URLs; other HTTP URLs are reported (not blindly rewritten - internal servers may not offer HTTPS). | HTTP repositories are blocked since 3.8.1. | S11a |
| `root-marker` | `root="true"` on the root POM if there is no `.mvn/`. | Removes Maven 4's "Unable to find the root directory" warning and is required for `${project.rootDirectory}` (S11g). Chosen over an empty `.mvn/` because VCS does not keep empty directories. Stripped from consumer POMs (S11i). | S4, S5, S11g |
| `maven-config` | Removes `-cpu/-npu/-npr/-up/-llr` (+ long forms), `-ep/-emp` (with warning: use `mvnenc`), renames `-gs`→`-is`, `-gt`→`-it`. | Verified: accepted no-ops in 3.9.16, unknown in 4.0.0-rc-7 (S12); `-gs/-gt` deprecated for removal (S11k). | S11k, S12 |
| `maven-wrapper` | `distributionUrl` → target version (keeps the mirror base URL) in the project's wrapper and in the wrapper of every reactor subproject that has its own; removes the stale `distributionSha256Sum` (warning); notes old wrapper scripts. | The wrapper decides which Maven runs the build (S5); each `mvnw` reads the properties next to it (S8), and Maven 3 cannot read a 4.1.0 POM (S12). | S5, S8, S12 |
| `nohttp-allowlist` (optional, `--disable nohttp-allowlist`) | For `maven-checkstyle-plugin` with an `io.spring.nohttp:nohttp-checkstyle` dependency and a project-file `configLocation`: adds `<property name="allowlist" value="^http://maven\.apache\.org/POM/4\.1\.0.*"/>` to each NoHttpCheck module without an allowlist. Existing allowlists, classpath/URL/outside configurations and unreadable files are reported. Only when a POM uses model 4.1.0. | nohttp 0.0.11 (latest) only allowlists the 4.0.0 namespace, so the namespace written by `model-version` fails `validate`; the property adds to the built-in list, nothing else changes. Found on spring-petclinic. | S21 |

### 2.2 Modernizations (enabled by default, opt-out)

| Rule (flag) | What | Why safe | Source |
|-------------|------|----------|--------|
| `subprojects` (`--no-subprojects`) | `<modules>` → `<subprojects>` (also in profiles). | Pure rename; `<modules>` is deprecated in 4.1.0; dropped from consumer POMs. | S4, S5, S11c |
| `subproject-discovery` (`--no-subproject-discovery`) | Removes a `<subprojects>` list of a `pom` project if it equals exactly the subdirectories containing a `pom.xml` and no profile declares subprojects. | Maven 4 discovers exactly these (S11b). Only the order of independent subprojects may change (noted). | S4, S11b |
| `inherited-coordinates` (`--no-inherited-coordinates`) | Removes own groupId/version equal to the parent's. | Inherited anyway. | S6, S11a |
| `parent-inference` (`--no-parent-inference`) | `<parent>` of an in-project parent → `<parent/>` (or only `<relativePath>`), when the declared coordinates (and version, also `${revision}`) match the POM at relativePath. | Exactly Maven 4's inference (S11b); 4.1.0 warns when relativePath and coordinates are combined (S11c); consumer POM contains the full parent. | S4, S5, S11b, S11c |
| `dependency-inference` (`--no-dependency-inference`) | Removes the version of a top-level dependency on a reactor project when it resolves to that project's version. | Maven 4 infers it (S11b). Narrower than mvnup on purpose: no profiles/plugin dependencies (not inferred by core), no `dependencyManagement` (published API), different versions are kept. | S4, S5, S11b |
| `java-release` (`--no-java-upgrade`, `--keep-source-target`) | Raises every Java level below `--java-version` (properties, compiler configuration, referenced properties), converts source/target pairs to `release` and re-points references, adds a level to families that compile but configure none (Spring Boot families: `java.version`). No conversion if the compiler uses `--add-exports/--add-reads/--patch-module`. | Requested by the task; `--release` is the javac way since JDK 9. Higher levels are never lowered. | task, S4 |
| `lock-plugin-versions` (`--no-plugin-locking`) | Adds Maven 4's default versions of clean + the plugins bound to each packaging to `pluginManagement` of the family's top POM when not locked in the project. Skipped for families with an external parent. | Removes Maven 4's "Version not locked for default bindings plugins" warning (S11r) without changing the build (same versions, S11e). | S4, S11e, S11r |
| `flatten-plugin` (`--keep-flatten-plugin`) | Removes flatten-maven-plugin used only with standard options, its unused version property and empty containers; for modes other than `resolveCiFriendliesOnly` sets `maven.consumer.pom.flatten=true` in `.mvn/maven-user.properties`. Customised setups are kept and reported. | Maven 4 resolves CI-friendly versions and builds flattened consumer POMs itself (S4, S5, S11i). | S4, S5, S11i |
| `encoding-properties` (`--keep-encoding-properties`) | Removes `project.build.sourceEncoding`/`project.reporting.outputEncoding` = UTF-8 when the whole parent chain is in the project and no ancestor sets another value. | The 4.1.0 super POM sets both to UTF-8 (S11d). | S11d |
| `bom-packaging` (`--no-bom-packaging`) | `pom` → `bom` for POMs that only manage dependencies (no dependencies/build/profiles/subprojects, not a parent) and are recognisably BOMs (artifactId contains "bom" or imported). | 4.1.0 feature; Maven publishes a self-contained 4.0.0 `pom` consumer POM (S11i, S11p). | S4, S5, S11i, S11p |

### 2.3 Checks (report only, can be disabled)

`check-extensions` (S3), `check-encrypted-passwords` (S7), `check-reactor-bom-import` (S4), `check-jdk-profiles`
(S4, S11n), `check-legacy-layout`, `check-filtered-resources` (non-UTF-8 files under filtering, S11d), and
`check-unresolved-parent` (S11b). Discovery reports subproject paths with expressions, outside the project, or
missing.

## 3. Validation

* 14 fixtures (single module, multi-module, CI-friendly + flatten, BOM + flatten `ossrh`, external Spring Boot and
  Apache parents, parent in a sibling directory, profile-only modules, property chains, `--add-exports`, CRLF/tabs/
  BOM/ISO-8859-1, already-Maven-4 project, `.mvn` configuration, a "problems" project with ~40 edge cases, invalid
  XML). For each: golden tree and log, second run changes nothing, `--dry-run` writes nothing, text output.
* All 11 buildable fixtures build with **Maven 3.9.16** before and with **Maven 4.0.0-rc-7** (`mvn verify`, incl.
  tests) after migration without model warnings, "Version not locked", deprecation or root-directory warnings.
* v1 and v2 produce byte-identical trees and identical JSON logs on all fixtures, on JDK 17 and JDK 25.
* v2 development build: 112 tests, Error Prone + NullAway with `-Werror`, `-Xlint:all`, Checkstyle (Javadoc,
  size/complexity limits, ASCII-only sources) and Spotless all pass.

Findings from the real builds fed back into the rules: `.mvn/maven.properties` is deprecated; unlocked default
plugin versions produce warnings; Maven 3.9 already rejects duplicate tags and invalid module names.

## 4. Cases the script cannot handle

* Content of **external parents/BOMs** (repository artifacts) is not resolved: plugin versions or Java levels set
  there are not checked (a note recommends `mvnup check --plugins`); `lock-plugin-versions` and
  `encoding-properties` skip such families.
* **Profile-scoped and external properties** are unknown to property resolution; values depending on them are left
  alone (reported where relevant).
* **Conflicting duplicate plugins/executions** need a manual merge (reported).
* **Plugins without a version** that inherit an old version from an external parent are not upgraded.
* **Custom flatten setups**, shade plugin with custom transformers, Quarkus < 3, checkstyle plugin with
  `--java-version` < 21: reported, not changed.
* **Encrypted passwords** must be re-encrypted by the user with `mvnenc` (user-level secrets).
* Subproject paths with `${...}`, subprojects outside the directory, alternative POM file names, POMs with DTD
  entities, and third-party **extensions/plugins incompatible with Maven 4** for other reasons than those in the
  mvnup table (reported via checks or not detectable statically).
* Comments that described a removed element stay (except inside containers that become empty).

## 5. Maven 4 features evaluated and deliberately not used

| Feature | Decision and reason |
|---------|---------------------|
| `<sources>` instead of `sourceDirectory` etc. | Not migrated. Mixing custom legacy directories with `<sources>` is a build error (S11j), source lists merge across inheritance, `${project.build.sourceDirectory}` consumers (Sonar, checkstyle, ...) would silently change, and only compiler plugin 4.x fully honours `<sources>` (S4). High risk, small gain. |
| Removing `<modelVersion>` (inferred from the namespace) | Not used: Maven accepts it (S11b), but IDEs and other tools read `modelVersion`; one line saved is not worth breaking tooling. |
| Removing `groupId` of dependencies on reactor projects | Not used: possible (S11b) but hurts readability and grep-ability. |
| Removing reactor entries from `dependencyManagement` (mvnup does) | Not used: a parent's/BOM's `dependencyManagement` is published API for consumers. |
| Removing `pluginManagement` entries equal to Maven 4 defaults | Not used; the opposite is done: Maven 4 warns about unlocked versions and recommends locking (S4, S11r). |
| Condition-based profile activation, `packaging` activation, optional profiles `-P?` | Existing activations keep working; property activation semantics are unchanged (S11n). New syntax only helps new logic. |
| `before:`/`after:`/`all`/`each` phases beyond replacing `pre-`/`post-` | Re-binding other executions would change behaviour; only the deprecated aliases are replaced. Other Maven 3 phase names remain documented aliases (S11f). |
| Concurrent builder (`-b concurrent`), parallel builds, build cache | Not enabled: thread-safety of every plugin cannot be checked statically; the build cache is a separate extension, not a core Maven 4 feature. |
| Moving `-D` entries from `.mvn/maven.config` to `.mvn/maven-user.properties` | Not done: precedence between the two is not documented authoritatively and `maven-user.properties` interpolates `${...}`, which could change values. |
| `preserve.model.version`, consumer POM flattening in general | Only enabled where it replaces a removed flatten-maven-plugin; otherwise the default (consumer POM 4.0.0 with parent) is kept. |
| `mvnenc` | User-level (`~/.m2`), nothing to migrate in a project; only detection. |
| `mvnup` as the migration engine | Evaluated in depth (source read, S11a). Its tables were reused; it was not used as the engine because some inferences are unsafe (see above), it lacks several rules (Java release, plugin locking, flatten removal, wrapper, maven.config) and it needs Maven 4 installed. Recommended as a second opinion (`mvnup check`). |
| New dependency types (`classpath-jar`, `modular-jar`, ...) | Not used: only compiler plugin 4.x honours them (S4). |
| Alternative POM syntaxes (ModelParser SPI) | Out of scope. |
| Removing explicit `installAtEnd`/`deployAtEnd=true` | Not done: the changed default is stated in S5 but could not be found in Maven core (unverified claim). |

## 6. Assumptions

* The project builds with Maven 3.9.x before migration (the guide's "prepare" step, S5); the script fixes Maven 4
  issues, not Maven 3 build problems.
* `<project-dir>/pom.xml` is the root of the reactor to migrate; the project is under version control so the result
  can be reviewed with `git diff` (the script itself never needs VCS).
* Ignoring backward compatibility as requested: migrated build POMs need Maven 4; published consumer POMs remain
  usable by Maven 3 and other tools (S4, S11i).
* Raising (never lowering) the Java level to `--java-version` is what "target Java version" means; code changes
  needed by the newer Java release are out of scope.
* The rc-7 plugin defaults stay valid for the GA release; to be re-checked when 4.0.0 is published.
