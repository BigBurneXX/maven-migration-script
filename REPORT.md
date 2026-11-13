# Report: Maven 3 to Maven 4 migration script

This report says what `migrate.java` does, why, and where its limits are. Sources are referenced
as `S n.m`, which is the entry number in [SOURCES.md](SOURCES.md).

## 1. Language decision

See [README.md, "Language decision"](README.md#language-decision). In short: one Java source file
run with the JDK 17 source launcher, because a JDK 17 is the only runtime that is known to be
present; the XML handling is a small lossless syntax tree inside the script, because neither the
JDK's nor Python's standard XML library can write a POM back unchanged (verified, S 5.11).

## 2. Target Maven version

**Apache Maven 4.0.0-rc-7**, released 2026-09-24.

The task fixed the target as "the latest stable Maven 4.x release". That release does not exist
yet. On 2026-11-13 the download page lists 4.0.0-rc-7 as "Preview ... NOT safe for production
use" (S 1.1), Maven Central's metadata has no 4.x version after it (S 1.2), GitHub marks it as a
pre-release (S 1.3), and the release history heads the section "Maven 4.0+ (not yet GA)" (S 1.4).
I targeted the newest release there is and flag this deviation here, in the README and in the
source. Everything in this report was observed with rc-7 and may change in 4.0.0 GA.

The version is defined once, as `TARGET_MAVEN_VERSION` in `migrate.java`. It is printed by every
run (first line of the text report, `targetMavenVersion` in JSON, and in `--help`). There is no
option to change it.

## 3. How the Java version is determined per project

| Question | Answer in the script |
|---|---|
| Minimum JDK to run the build | Highest of: 17 (Maven 4.0.0-rc-7, S 1.4; the release notes name no other requirement, S 2.4), and the requirement of every plugin and extension version used after the migration. |
| Where a plugin's requirement comes from | For versions the script selects: the `requiredJavaVersion` of the plugin descriptor, read from the artifact on Maven Central (S 4.4) and stored in `PluginFixes`. For all other plugins and extensions: the jar in the local repository (descriptor, else class file version). Not in the local repository: listed as "not determined". |
| Compilation target | Untouched, unless the minimum build JDK cannot compile it. Then it is raised to the lowest level that JDK supports (rule `compiler-level`). For JDK 17: levels 6 and below become 7. Level 7 is kept and reported, because JDK 20+ needs 8. |
| Where the minimum is written | Into an existing Enforcer `requireJavaVersion` (rule `enforcer-java-version`). Otherwise only reported in the summary and in JSON (`java.minimumBuildJdk`). |

In the plugin table only two selected versions need more than Java 8: jaxb2-maven-plugin 3.2.0
(Java 11) and quarkus-maven-plugin 3.26.0 (Java 17). Neither raises the minimum above 17.

## 4. `mvnup`: decision and rule comparison

### Decision: (b) reimplement its rules, with corrections

`mvnup` is the upgrade tool shipped with Maven 4 since rc-4 (S 2.3). I read its complete source at
the rc-7 tag (S 3.1 to 3.14) and ran it (S 5.4). I did not delegate to it, for three reasons:

1. **It needs Maven 4 to be installed**, which the zero-install constraint does not allow without
   a good reason.
2. **`mvnup apply --all` is not safe for every project.** On a four-module sample (S 5.4) it
   - moved `maven.compiler.release=11` into `<sources><source><targetVersion>` of the parent POM.
     Only maven-compiler-plugin 4.x reads that element; with the 3.x plugin that Maven 4 binds by
     default, the modules were then compiled with `-source 8` instead of `--release 11`, without
     any error;
   - removed every managed dependency that points to a module of the project, which left the BOM
     module with an empty `<dependencyManagement>`;
   - left closing tags without indentation.
3. **It is broader than the task allows.** Its plugin table upgrades versions that work (S 5.7),
   and it adds a fixed list of binary extensions and overrides for unused managed plugins.

Its knowledge is nevertheless the best available source for what fails with rc-7, so every one of
its rules is covered below, either reimplemented, narrowed, or deliberately not used.

### Every `mvnup` rule and how the script covers it

| mvnup strategy / step (rc-7) | What mvnup does | In `migrate.java` |
|---|---|---|
| `ModelUpgradeStrategy`: model version | Sets `modelVersion`, namespace, schema location to 4.1.0 | Rule `model-version`. Also adds the namespace when the POM has none, which Maven 4 requires (S 5.13). |
| `ModelUpgradeStrategy`: modules | `<modules>` to `<subprojects>`, also in profiles | Rule `subprojects`. Same. |
| `ModelUpgradeStrategy`: phases | `pre-`/`post-` phases to `before:`/`after:` | Rule `lifecycle-phases`. Same six phases. |
| `InferenceStrategy`: child groupId/version | Removes them when equal to the parent's | Rule `redundant-child-coordinates`. Same. |
| `InferenceStrategy`: parent trimming | Removes parent groupId/version (if the child has none of its own) and artifactId | Rule `parent-inference`. Removes all three whenever the file at `relativePath` is the parent, which is the condition Maven's inference actually uses (S 3.15, 5.5); also removes a default `relativePath`. |
| `InferenceStrategy`: dependency version | Removes the version of dependencies on project artifacts if the literal text equals the project version | Rule `dependency-version-inference`. Compares interpolated values, so `${project.version}` is handled; limited to the sections Maven infers for (S 3.15) and to the same reactor. |
| `InferenceStrategy`: dependency groupId | Removes the groupId of dependencies on project artifacts | **Not used**, see section 8. |
| `InferenceStrategy`: managed dependencies | Removes managed dependencies that point to project artifacts | **Not used**: it empties BOMs (S 5.4). The entry stays; only its version is removed. |
| `InferenceStrategy`: subprojects list | Removes the list when it equals the subdirectories with a POM | Rule `subprojects-discovery`, **opt-in**, see section 8. |
| `InferenceStrategy`: modelVersion | Removes `<modelVersion>` for 4.1.0 | Part of `model-version`. |
| `CompatibilityFixStrategy`: combine attributes | Removes invalid `combine.children` / `combine.self` | Rule `combine-attributes`. Same. |
| `CompatibilityFixStrategy`: repository expressions | `${basedir}` / `${pom.basedir}` to `${project.basedir}` in repository URLs | Rules `repository-url-expressions` and `deprecated-expressions`. |
| `CompatibilityFixStrategy`: deprecated expressions | `${version}`, `${groupId}`, `${artifactId}` to `${project.*}` | Rule `deprecated-expressions`. Also all `${pom.*}`, which Maven 4 no longer resolves (S 5.2); skips a name the project defines as its own property; never touches comments. |
| `CompatibilityFixStrategy`: parent relativePath | Points `relativePath` at the parent found in the project | Rule `parent-relative-path`. Also writes `<relativePath/>` when the parent is not on disk, which is what Maven 4's message asks for (S 3.15). |
| `CompatibilityFixStrategy`: undefined properties | Comments out dependencies and repositories that use undefined properties | **Not used** as a change: a property can come from the command line or settings, and commenting out a dependency changes the build. Undefined properties in repository URLs are reported (`repository-url-expressions`). |
| `CompatibilityFixStrategy`: warnings | Warns about property-based module paths and CI-friendly parents with version-less dependencies | Not reproduced: both describe Maven issues (#12434, #12435), not project defects. `--verify` shows the failure if it occurs. |
| `DeduplicateDependenciesStrategy` | Removes duplicate dependencies and plugins, keeping the last | Rules `duplicate-dependencies` (keeps the last declaration at the first position, which is what Maven 3 did; confirmed by S 5.10) and `duplicate-plugins` (merges only identical or non-overlapping declarations, reports the rest; mvnup drops the earlier declaration's content). |
| `DuplicateElementStrategy` | Removes duplicate scalar elements | **Not used**: Maven 3 already rejects a duplicated tag in a project POM, so a project that builds with Maven 3 has none. |
| `EnforcerVersionRangeStrategy` | Widens `requireMavenVersion` ranges ending at 4 to 5 | Rule `enforcer-maven-version`. Sets the lower bound to the target version instead, because the migrated POMs cannot be built by Maven 3 any more. Also follows a property and reports a rejecting rule in an external parent. |
| `RepositoryHttpsUpgradeStrategy` | `http://` repository URLs to `https://` | Rule `https-repositories`. Same mappings; leaves `localhost` alone. |
| `ResourceFilteringStrategy` | Adds a fixed list of 30 binary extensions as `nonFilteredFileExtensions` whenever filtering is on | Rule `resource-filtering-binaries`. Adds only the extensions of files that are actually in the filtered directories. |
| `NashornCompatibilityStrategy` | Adds `nashorn-core` 15.7 to antrun with JavaScript | Rule `antrun-nashorn`. Same. |
| `ModuleNameFixStrategy` | Dashes to dots in `Automatic-Module-Name` | Rule `automatic-module-name`. Same, and reports names it cannot repair. |
| `PluginUpgradeStrategy`: declared versions | Raises 24 plugins to a minimum version, directly or through the property | Rule `plugin-upgrades`. Same minimums, narrower triggers (section 6). A property shared with non-plugin artifacts is not changed; the plugin gets the literal version. |
| `PluginUpgradeStrategy`: inherited versions | Builds the effective model (downloads parents) and adds overrides for every outdated plugin of the parent, used or not | Same rule: reads the parent from the local repository (no download), overrides only plugins the project uses. An unreadable parent is reported. |
| `PluginUpgradeStrategy`: plugin dependencies | extra-enforcer-rules to 1.4 | Same rule. |
| `PluginUpgradeStrategy`: migrations | org.scala-tools:maven-scala-plugin to scala-maven-plugin 4.9.5 | Same rule. |
| `PluginUpgradeStrategy`: guards | Skips shade with custom transformers, Quarkus 2.x, and checkstyle below "JDK 21" | Shade and Quarkus guards are kept and reported. The checkstyle guard is dropped: the 3.6.0 descriptor requires Java 1.8 (S 4.4). |
| `SourceStrategy`: compiler level | Moves `maven.compiler.release` etc. to `<targetVersion>` | **Not used**: breaks the build with the 3.x compiler plugin (S 5.4), and the task fixes the compilation target. |
| `SourceStrategy`: directories and resources | `sourceDirectory`, `testSourceDirectory`, `resources`, `testResources` to `<sources>`; drops resources in the default directory | Rule `source-roots`. Converts only when no other POM in the inheritance line configures sources, and carries the default directory over explicitly, because a resource in `<sources>` switches the default off (S 5.5). |
| `ToolchainPluginStrategy` | Adds maven-toolchains-plugin `select-jdk-toolchain` for source levels below 8 | **Not used**: the task prescribes raising the level instead (rule `compiler-level`). |
| `AbstractUpgradeGoal`: `.mvn` directory | Creates `.mvn` | **Not used**: `root="true"` (rule `root-attribute`) does the same job in the POM (S 5.5). A build spanning sibling directories is reported, since only `.mvn` can mark its root. |
| `AbstractUpgradeGoal`: extensions | os-maven-plugin to Nisse 0.4.4 plus `-Dnisse.compat.osDetector`; removes Develocity | Rule `core-extensions`. Same; additionally reports os-maven-plugin used as a POM build extension. |

## 5. Changes the script performs

Kinds: **R** required (the project fails or warns under Maven 4.0.0-rc-7 or JDK 17 without it),
**M** modernisation (Maven 4 feature), **C** clean-up (no longer needed), **A** advisory (detected,
manual fix required). `java migrate.java --list-rules` prints the same list with the full
rationale and the sources of each rule.

| Rule id | Kind | What it does | Why it is safe | Sources |
|---|---|---|---|---|
| `deprecated-expressions` | R | `${pom.*}`, `${version}`, `${groupId}`, `${artifactId}` become `${project.*}` | Same value in Maven 3 and 4 | S 2.1, 3.3, 5.2 |
| `combine-attributes` | R | Removes `combine.children`/`combine.self` with unsupported values | Maven 3 ignored them, i.e. used the default | S 2.8, 3.3, 5.1 |
| `duplicate-dependencies` | R | Leaves one declaration per dependency: the last, at the first position | That is the declaration Maven 3 used | S 3.16, 5.1, 5.10 |
| `duplicate-plugins` | R | Merges identical or non-overlapping duplicate plugin declarations; reports overlapping ones | Maven 3 merged them; textual merge is only done where it is unambiguous | S 2.2, 3.16, 5.1 |
| `parent-relative-path` | R | Corrects `relativePath`, or writes `<relativePath/>` for a repository parent | The same parent is resolved as before | S 3.15, 3.3, 5.3 |
| `repository-url-expressions` | R | `${basedir}` to `${project.basedir}` in repository URLs; reports undefined properties | Same value | S 2.8, 2.6, 3.3 |
| `https-repositories` | R | `http://` repository URLs to `https://` | External HTTP repositories are blocked anyway | S 3.8 |
| `plugin-upgrades` | R | Raises plugins to the lowest working version; overrides inherited versions; replaces maven-scala-plugin | Only where the current version does not work | S 3.5, 4.4, 5.7, 5.8 |
| `core-extensions` | R | os-maven-plugin to Nisse; removes Develocity extension | Follows mvnup; removal is logged | S 3.1, 2.8 |
| `resource-filtering-binaries` | R | Excludes binary file types found in filtered resource directories | The files are copied unchanged instead of being filtered | S 3.9 |
| `antrun-nashorn` | R | Adds nashorn-core to antrun when it runs JavaScript | Restores the engine JDK 15 removed | S 3.10 |
| `automatic-module-name` | R | Dashes to dots in `Automatic-Module-Name` | The old name was not a legal module name | S 3.11 |
| `removed-jvm-options` | R | Removes JVM options JDK 17 refuses, in `.mvn/jvm.config` and POMs | The JVM does not start with them | S 5.9 |
| `maven-config-options` | R | Removes and renames command line options, updates logger properties | Removed options were no-ops; renamed ones mean the same | S 4.3, 3.19, 3.20 |
| `wrapper-distribution` | R | Wrapper `distributionUrl` and checksum to 4.0.0-rc-7 | Only the version inside the URL changes | S 2.2, 4.1, 5.6 |
| `enforcer-maven-version` | R | Existing `requireMavenVersion` demands the target version | The migrated POMs need Maven 4 | S 2.2, 3.7 |
| `compiler-level` | R | Raises source/target/release levels the build JDK cannot compile | Compilation would fail otherwise | S 3.13 |
| `enforcer-java-version` | R | Existing `requireJavaVersion` demands the minimum build JDK | Maven 4 needs it | S 2.1 |
| `model-version` | M | POM model 4.1.0: namespace, schema location, no `<modelVersion>` | Consumers get a 4.0.0 consumer POM | S 2.1, 3.2, 3.15, 5.13 |
| `root-attribute` | M | `root="true"` on the root POM | Declares what Maven otherwise guesses | S 2.1, 2.2, 5.5 |
| `subprojects` | M | `<modules>` to `<subprojects>` | Same content and meaning | S 2.1, 3.2 |
| `lifecycle-phases` | M | `pre-`/`post-` phases to `before:`/`after:` | The alias and its replacement are the same phase | S 2.1, 2.2, 3.2 |
| `source-roots` | M | Legacy source and resource elements to `<sources>` | Only where inheritance cannot change the result | S 2.1, 3.17, 5.5 |
| `redundant-child-coordinates` | C | Removes groupId/version equal to the parent's | Inherited anyway | S 3.4 |
| `dependency-version-inference` | M | Removes versions of dependencies on subprojects | Only if the version equals what Maven infers | S 2.1, 3.15, 5.5 |
| `parent-inference` | M | Removes parent coordinates Maven reads from disk | Only if the file at `relativePath` is the parent | S 2.1, 3.15, 5.5 |
| `subprojects-discovery` | M, opt-in | Removes a `<subprojects>` list Maven would discover | Off by default, see section 8 | S 2.1, 3.15 |
| `bom-packaging` | M | `pom` to `bom` packaging for pure BOMs | Published consumer POM stays a `pom` with the same content | S 2.1, 2.2, 5.5 |
| `flatten-plugin` | C | Removes flatten-maven-plugin used only for CI-friendly versions | Maven 4 resolves them in the consumer POM | S 2.1, 2.2 |
| `stricter-validation` | A | Reports duplicate profile and repository ids, repository id `local`, plugin versions `LATEST`/`RELEASE`, non-boolean values | Needs a decision | S 3.16, 5.1 |
| `out-of-scope-pins` | A | Reports Maven 3 and old Java versions pinned in CI files, Dockerfiles, tool version files | Outside the editable scope | S 2.2 |
| `unmigrated-poms` | A | Reports parent POMs outside the directory and POMs that are not part of the build | Outside the editable scope | Task scope |

## 6. Plugin version choices

Rule from the task: upgrade only if the current version depends on the Maven version, take the
lowest version that works, never simply the latest. The minimums come from the upgrade table of
`mvnup` 4.0.0-rc-7 (S 3.5), which is the Maven team's own list of lowest working versions. The
"When" column is where the script is narrower than mvnup. The Java column was read from each
artifact's plugin descriptor (S 4.4).

| Plugin | Version chosen | When it is applied | Reason (from S 3.5 unless noted) | Java |
|---|---|---|---|---|
| maven-compiler-plugin | 3.11.0 (4.0.0-beta-4 for projects on a 4.0.0 pre-release) | Only if the declaration uses Error Prone, or is an older 4.0.0 pre-release | Versions before 3.11 cannot load the Error Prone plug-in under Maven 4 class loading. Without Error Prone, 3.1 builds fine (S 5.7) | 8 |
| exec-maven-plugin | 3.5.0 | Below minimum | Maven 4 compatibility | 8 |
| maven-enforcer-plugin | 3.5.0 | Below minimum | Maven 4 compatibility; 1.4.1 fails with an API incompatibility (S 5.8) | 8 |
| flatten-maven-plugin | 1.2.7 | Below minimum | Maven 4 compatibility | 8 (class files are Java 7) |
| maven-shade-plugin | 3.5.0 | Below minimum, not with custom transformers (reported instead) | Maven 4 compatibility | 8 |
| maven-remote-resources-plugin | 3.0.0 | Below minimum | Maven 4 compatibility | 8 (class files are Java 7) |
| maven-surefire-plugin, maven-failsafe-plugin, maven-surefire-report-plugin | 3.5.2 | Below minimum | Maven 4 compatibility | 8 |
| scala-maven-plugin | 4.9.5 | Below minimum; also replaces org.scala-tools:maven-scala-plugin | Older versions modify lists the Maven 4 API returns as immutable | 8 |
| maven-resources-plugin | 3.3.1 | Only for 4.0.0 pre-releases | 4.0.0-beta-1 fails at run time; stable 3.x versions work (2.6 tested, S 5.7) | 8 |
| maven-jar-plugin | 3.4.1 (4.0.0-beta-1 stays) | Only for 4.0.0 pre-releases | Pre-releases were built against a different Maven 4 API; 2.4 works (S 5.7). mvnup avoids 3.4.2+ because of two regressions | 8 |
| maven-install-plugin, maven-deploy-plugin | 3.1.4 (4.0.0-beta-2 stays) | Only for older 4.0.0 pre-releases | Same; install 2.4 works (S 5.7) | 8 |
| maven-clean-plugin | 3.5.0 (4.0.0-beta-2 stays) | Only for older 4.0.0 pre-releases | Same; 2.5 works (S 5.7) | 8 |
| jaxb2-maven-plugin | 3.2.0 | Below minimum | Older versions depend on jaxb-parent 3.0.0, whose POM Maven 4 rejects | 11 |
| quarkus-maven-plugin (io.quarkus and io.quarkus.platform) | 3.26.0 | Below minimum, not for Quarkus 2.x (reported instead) | Resolver API changes in Maven 4 | 17 |
| gmavenplus-plugin | 4.2.0 | Below minimum | Older versions modify immutable lists | 8 |
| maven-war-plugin | 3.4.0 | Below minimum | Older versions use reflection JDK 17 forbids | 8 |
| maven-ear-plugin | 3.4.0 | Below minimum | Older versions use reflection JDK 17 forbids | 8 |
| maven-bundle-plugin | 5.1.1 | Below minimum | Bundled bndlib fails on JDK 17 (FELIX-6259) | 8 |
| bnd-maven-plugin | 5.1.0 | Below minimum | Same | 8 |
| maven-checkstyle-plugin | 3.6.0 | Below minimum | Maven 4 compatibility. mvnup's "JDK 21" guard is not reproduced: the descriptor requires Java 1.8 | 8 |
| extra-enforcer-rules (plugin dependency) | 1.4 | Below minimum | Older versions use an API Maven 4 removed | 8 |
| nashorn-core (added dependency) | 15.7 | antrun with JavaScript | Version mvnup uses | 11 |
| Nisse extension (replacement) | 0.4.4 | os-maven-plugin in `.mvn/extensions.xml` | Version mvnup uses | not determined |

Not in the table although mvnup lists it: **maven-toolchains-plugin 3.2.0**. mvnup needs it only
for the `select-jdk-toolchain` goal it adds; the script does not add that goal.

**What I could and could not confirm.** I reproduced the failure of an old enforcer version and
the success of old clean, resources, compiler, jar and install versions (S 5.7, 5.8). Surefire
2.12.4 and shade 2.4.3 passed a trivial build, so their minimums are not needed by every project;
I kept them, because mvnup's entries come from failures in real projects and a feature dependent
failure is still a failure. For the remaining plugins the table rests on mvnup alone (SOURCES.md,
section 7).

## 7. Coverage matrix: Maven 4 breaking changes and new features

Each entry maps to **a rule**, to **detected, manual fix required**, or to **not applicable /
deliberately not used** with the reason.

### 7.1 Breaking and behaviour changes

| Change | Mapped to | Reason / detail | Source |
|---|---|---|---|
| Maven needs Java 17 to run | Rules `enforcer-java-version`, `compiler-level`, `removed-jvm-options`; advisory `out-of-scope-pins`; summary | Per-project minimum JDK, see section 3 | S 1.4, 2.1 |
| Duplicate dependency declarations are errors | Rule `duplicate-dependencies` | | S 5.1 |
| Duplicate plugin declarations are errors | Rule `duplicate-plugins`; overlapping ones: detected, manual | | S 2.2, 5.1 |
| Stricter `combine.children` / `combine.self` | Rule `combine-attributes` | | S 2.8, 5.1 |
| Duplicate profile ids, duplicate repository ids, repository id `local`, plugin version `LATEST`/`RELEASE`, non-boolean values are errors | Detected, manual (`stricter-validation`) | Which one to keep or pin is a decision | S 3.16, 5.1 |
| `${pom.*}` expressions removed | Rule `deprecated-expressions` | | S 2.1, 5.2 |
| `executionRootDirectory`, `multiModuleProjectDirectory` deprecated or removed | Not applicable | `${executionRootDirectory}` resolved in neither Maven 3 nor 4 (S 5.2), so a working project does not use it in a POM; `${maven.multiModuleProjectDirectory}` still resolves in rc-7. Replacing it with `${session.rootDirectory}` is optional and was not automated | S 2.2, 5.2 |
| Explicit wrong `relativePath` is fatal; wrong default warns | Rule `parent-relative-path` | | S 3.15, 5.3 |
| Repository URLs are interpolated early and validated | Rule `repository-url-expressions`; undefined properties: detected, manual | | S 2.6, 2.8 |
| `${basedir}` in an inherited repository URL resolves against the declaring POM | Not applicable (Maven behaviour) | Found by `--verify` (S 5.10). Cannot be preserved by a POM edit; `--verify` lists it as an expected difference | S 5.10 |
| External HTTP repositories are blocked | Rule `https-repositories` | Since 3.8.1, unchanged | S 3.8 |
| `pre-*` / `post-*` phases deprecated, aliases only | Rule `lifecycle-phases` | | S 2.1, 2.2 |
| `after:<phase>` always runs with its phase (a `post-clean` binding now runs on `mvn clean`) | Not applicable (Maven behaviour) | Applies to the alias as well, so the rewrite does not cause it. Mentioned in the rule's rationale | S 2.1 |
| Plugins using Maven 2 APIs or Plexus injection no longer work | Rule `plugin-upgrades` for the known cases; others: not detectable offline | See known limitations | S 2.1, 3.5 |
| 4.0.0 pre-release plugin versions incompatible with rc-7 | Rule `plugin-upgrades` | | S 3.5 |
| Default versions of lifecycle plugins changed | Not applicable | A project that does not pin a version gets Maven 4's defaults, which work by definition. Pinning them is a project decision. `--verify` lists the changes as expected | S 4.2, 5.10 |
| Maven warns "Version not locked for default bindings plugins" | Not used | A warning Maven 3 projects did not have to satisfy; adding pins would be a plugin change that is not necessary | S 5.5 |
| Super POM no longer manages versions of non-lifecycle plugins (antrun, assembly, dependency, release) | Not applicable | Affects only plugins invoked without a version from the command line. Listed by `--verify` as expected | S 5.10 |
| os-maven-plugin as core extension replaced by Nisse | Rule `core-extensions`; as POM build extension: detected, manual | | S 2.8, 3.1 |
| Develocity extension cannot be loaded | Rule `core-extensions` | Unverified against the vendor, see SOURCES.md section 7 | S 3.1 |
| Binary files in filtered resources fail | Rule `resource-filtering-binaries` | | S 3.9 |
| Nashorn missing on JDK 15+ (antrun JavaScript) | Rule `antrun-nashorn` | | S 3.10 |
| Invalid `Automatic-Module-Name` fails with the default jar plugin | Rule `automatic-module-name` | | S 3.11 |
| JVM options removed in JDK 17 | Rule `removed-jvm-options` | | S 5.9 |
| Removed CLI options (`-cpu`, `-npr`, `-npu`, `-up`, `-llr`); `-gs`/`-gt` deprecated | Rule `maven-config-options` | | S 4.3, 3.19 |
| Logger configuration moved to `maven.logger.*`; transfer listener class renamed | Rule `maven-config-options` | Legacy prefix is still mapped by rc-7, but the old listener class name no longer matches | S 2.8, 3.20 |
| `requireMavenVersion` ranges that exclude 4 | Rule `enforcer-maven-version`; in an external parent: detected, manual | | S 2.2, 3.7 |
| Wrapper must point at Maven 4 | Rule `wrapper-distribution`; non-standard URL: detected, manual | | S 2.2, 5.6 |
| Model 4.1.0 requires a namespace | Rule `model-version` | | S 5.13 |
| Model 4.1.0: aggregators must have `pom` packaging | Not applicable | Maven 3 already requires it | S 2.6 |
| `<sources>` and legacy directories cannot be mixed for the same purpose | Rule `source-roots` converts all or nothing per POM | | S 3.17 |
| Default encodings: `project.build.sourceEncoding` and `project.reporting.outputEncoding` default to UTF-8; `project.build.outputTimestamp` is set | Not applicable (Maven behaviour) | Found by `--verify` (S 5.10). A project that relied on the platform encoding should set `project.build.sourceEncoding` itself; the script cannot know the intended encoding | S 5.10 |
| User properties override model properties | Not applicable | Command line behaviour, nothing to change in the project | S 2.8 |
| Install and deploy at end of build by default | Not applicable | Applies to install/deploy plugin 4.x. Maven 4.0.0-rc-7 binds 3.2.0, and the script does not move projects to beta plugins | S 2.2, 4.2 |
| Consumer POM is generated; build POM deployed with classifier `build` | Rules `flatten-plugin`, `bom-packaging`; otherwise not applicable | Happens automatically | S 2.1 |
| Consumer POM flattening is off by default | Not used | Opt-in user property; turning it on changes what is published | S 2.1, 2.6 |
| Maven Central no longer listed in the effective POM; name change in the super POM | Not applicable | No effect on resolution | S 2.8, 5.10 |
| Deployment only when all subprojects built | Not applicable | Maven behaviour | S 2.1 |
| Nonexistent profile in `-P` fails | Not applicable | Already the case in Maven 3 as a warning; no `-P` handling in project files was automated | S 2.1 |
| `MAVEN_OPTS` no longer parsed by the script; `.mvn` files read as UTF-8; `jvm.config` handling | Not applicable | Environment, not project files. Old Java or Maven pins in CI files are reported | S 2.5, 2.6, 2.7 |
| Settings, encryption (`mvnenc`), toolchains files | Not applicable | Outside the project directory | S 2.1 |
| Root directory warning when neither `.mvn` nor `root="true"` exists | Rule `root-attribute`; sibling layout: detected, manual | | S 2.2, 5.5 |

### 7.2 New features

| Feature | Mapped to | Reason / detail | Source |
|---|---|---|---|
| Model version 4.1.0 | Rule `model-version` | | S 2.1 |
| `<subprojects>` | Rule `subprojects` | | S 2.1 |
| `root` attribute | Rule `root-attribute` | | S 2.1 |
| Parent inference (`<parent/>`) | Rule `parent-inference` | | S 2.1 |
| Dependency version inference for subprojects | Rule `dependency-version-inference` | | S 2.1 |
| Dependency groupId inference | Deliberately not used | Section 8 | S 3.15 |
| Subprojects discovery | Rule `subprojects-discovery`, opt-in | Section 8 | S 2.1 |
| CI-friendly versions without flatten-maven-plugin | Rule `flatten-plugin`; other flatten modes: detected, manual | | S 2.1, 2.2 |
| `bom` packaging | Rule `bom-packaging` | | S 2.1 |
| `<sources>` element | Rule `source-roots`; blocked cases: detected, manual | | S 2.1 |
| `<targetVersion>` in `<source>` | Deliberately not used | Section 8 | S 5.4 |
| `before:` / `after:` phases | Rule `lifecycle-phases` (existing alias bindings) | | S 2.1 |
| Execution ordering `phase[n]`, `all` and `each` phases | Deliberately not used | Section 8 | S 2.1 |
| Condition-based profile activation | Deliberately not used | Section 8 | S 2.1 |
| New artifact types (`classpath-jar`, `modular-jar`, `processor`, ...) | Deliberately not used | Section 8 | S 2.1 |
| BOM import with classifier, exclusions in BOM imports | Not applicable | Nothing in a Maven 3 POM maps to them | S 2.1 |
| `${project.rootDirectory}`, `${session.rootDirectory}`, `${session.topDirectory}` | Deliberately not used | Section 8 | S 2.1 |
| `.mvn/maven-user.properties` | Deliberately not used | Section 8 | S 2.1 |
| Optional profiles (`-P?id`), `--fail-on-severity`, `--resume`, `-is`/`-it`, ad-hoc argument file | `-is`/`-it`: rule `maven-config-options`. Others: not applicable | Command line features | S 2.1, 4.3 |
| Concurrent builder (`-b concurrent`), tree-based lifecycle | Not applicable | Opt-in command line behaviour | S 2.1 |
| Maven Shell (`mvnsh`), Maven daemon, `mvnenc`, `mvnup` | Not applicable | Tools, not project content | S 2.1 |
| Resolver 2.0, new HTTP transport | Not applicable | Internal | S 2.1, 2.5 |
| Alternate POM syntaxes (ModelParser SPI) | Deliberately not used | Section 8 | S 2.1 |
| New Maven 4 plugin API, Maven 4 plugin versions (4.0.0-beta) | Deliberately not used | Section 8 | S 2.1, 2.2 |
| Consistent snapshot timestamps, reactor improvements | Not applicable | Automatic | S 2.1 |

## 8. Features evaluated and deliberately not used

| Feature | Why not |
|---|---|
| `<targetVersion>` instead of `maven.compiler.release` | Only maven-compiler-plugin 4.x reads it. With the 3.x plugin the setting is silently lost (S 5.4). The task also fixes the compilation target. |
| Maven 4 plugin versions (4.0.0-beta of compiler, jar, install, deploy, clean, resources) | Pre-releases; the migration guide advises against them unless a plugin needs them (S 2.2), and the task forbids switching to the latest version. |
| Removing `installAtEnd` / `deployAtEnd` = `true` | The new default belongs to the 4.x plugins. With the 3.2.0 plugins that rc-7 binds, removing the setting would change behaviour. |
| Dependency groupId inference | A dependency without `groupId` is found by artifactId alone in the reactor. It saves one line and makes the POM unreadable for people and for tools that read build POMs. The version, which is what has to be kept in sync, is inferred. |
| Removing managed dependencies on project modules (mvnup) | Empties BOMs and parent POMs that others import (S 5.4). |
| Subprojects discovery by default | Not behaviour preserving in general: Maven lists the directory with `Files.list` (S 3.15), so the order of unrelated subprojects depends on the file system, and any directory with a `pom.xml` added later joins the build silently. Available with `--enable subprojects-discovery`. |
| `.mvn` directory creation (mvnup) | `root="true"` is the Maven 4 way and needs no extra file. |
| Toolchains for retired source levels (mvnup) | The task prescribes raising the level. |
| Converting profile activations to `<condition>` | Existing activation elements stay valid; a rewrite adds risk and no simplification. |
| `all` / `each` phases, `phase[n]` ordering | No Maven 3 construct maps to them unambiguously. |
| New artifact types (`processor`, `modular-jar`, ...) | Only the 4.x compiler plugin honours them (S 2.1). |
| `${project.rootDirectory}` in place of hand-made root directory properties | The hand-made variants are project specific; replacing them needs knowledge of intent. |
| Moving `-D` entries from `maven.config` to `.mvn/maven-user.properties` | `maven.config` is still fully supported; the move changes nothing. |
| Consumer POM flattening (`maven.consumer.pom.flatten`) | Changes what is published. Reported as an option where flatten-maven-plugin is used with a flattening mode. |
| Alternate POM syntaxes | Not a migration. |
| Commenting out dependencies with undefined properties (mvnup) | The property may come from outside the POM; removing a dependency changes the build. |
| Adding plugin version pins to silence "Version not locked" | Not necessary for the build; would be a plugin change without need. |

## 9. Cases the script cannot handle

- A parent POM that is neither in the project nor in the local repository: inherited plugin
  versions are not checked, `<sources>` and `bom` conversions are skipped. Reported per POM.
- Plugins outside the compatibility table that fail with Maven 4. Not detectable without running
  the build.
- Java requirements of plugins whose jar is not in the local repository. Listed as not determined.
- Values that depend on profiles, `settings.xml`, the environment or the command line.
- Overlapping duplicate plugin declarations; duplicate profile or repository ids; `LATEST` /
  `RELEASE` plugin versions; repository id `local`. Reported.
- Quarkus 2.x projects (the working plugin version needs Quarkus 3). Reported.
- maven-shade-plugin below 3.5.0 with custom transformers. Reported.
- flatten-maven-plugin in a flattening mode. Reported.
- Wrapper `distributionUrl` that is not an `apache-maven` distribution (for example mvnd). Reported.
- Builds that span sibling directories: the root cannot be marked in a POM. Reported.
- Files outside the scope (CI, Docker, tool version files, parent POMs outside the directory).
  Reported, never changed.
- POMs with a namespace prefix on POM elements, and POMs that are not well-formed: the run aborts
  with a message and writes nothing.
- Behaviour changes of Maven 4 itself (section 7.1, "Maven behaviour"), such as the UTF-8 default
  for the source encoding. `--verify` shows the ones that reach the effective POM.

## 10. Quality

### Tooling

The final script is clean under all of the following (details and commands in
[AGENTS.md](AGENTS.md)):

| Tool | Result |
|---|---|
| `javac` 17.0.21 with `-Xlint:all -Xdoclint:all/package -Werror` | No warning, no error |
| google-java-format 2.0.0 | Formatted; `--dry-run` reports nothing to change |
| Checkstyle 14.4.0, `google_checks.xml` | No finding, with two suppressions that the single-file constraint forces (`PackageDeclaration`, `OuterTypeFilename`) |

I did not run a bug-pattern analyser (Error Prone, SpotBugs, PMD); that would be the next step for
stricter tooling.

### How it was tested

The tests are working material and not delivered. With the delivered version:

- 125 checks of the pure parts (version comparison, version requirements, path handling, XML
  round trip and rejection of malformed XML, every edit operation, an in-memory migration,
  diff output, command line parsing, and that every rule has a unique id, a rationale and sources).
- Five fixture projects, each run through dry run (nothing written), apply with the JDK 17 source
  launcher, scope check (only `pom.xml` and `.mvn` files differ), second run (zero changes, every
  file byte-identical), JSON parse, and comparison with reviewed golden results.
- `mvn validate` with Maven 4.0.0-rc-7 succeeds on four of them and on a generated 300-module
  project; one multi-module fixture was fully built (`verify`) and compiled with its original
  `--release 11`. The fifth fixture intentionally contains unfixable defects.
- Formatting: a POM in ISO-8859-1 with CRLF, tabs, single quotes, DOCTYPE, CDATA and comments,
  and a POM with a UTF-8 byte order mark, differ from their originals only in the edited places.
- Git guard (exit code 3, nothing written; `--force` and `--dry-run` accepted), malformed POM
  (exit code 1, file named, nothing written), usage errors (exit code 2).
- `--verify` with Maven 3.9.16 and 4.0.0-rc-7 on two fixtures.
- Run time: a project with 301 POMs and 2,967 changes takes 1.3 seconds.

Not tested: Linux and macOS (the code has no platform specific logic except starting processes
through `cmd.exe` on Windows and `sh mvnw` elsewhere), and real-world projects, to which I had no
access at this stage.

### Process

The task describes two phases. I wrote the script in the target architecture from the start
(engine, rule classes, registry) rather than as a throwaway first version, built the fixtures and
tests against it, and then did the quality phase on the same code: strict compiler settings,
formatter, linter, documentation comments, restructuring of the methods the linter flagged, and
performance caches. The golden results recorded before the quality phase were unchanged after it,
apart from one deliberate addition to the report text. There is no separate Phase 1 version.

## 11. Assumptions

1. The newest Maven 4 release is the intended target although it is not stable (section 2).
2. A project builds with Maven 3 before the migration. Constructs Maven 3 already rejects are not
   looked for.
3. "Minimum JDK" means the build must work on that JDK; the compilation target is raised only if
   that JDK cannot compile it. For JDK 17 this keeps level 7, which JDK 20+ cannot compile; the
   script reports it.
4. The local repository may be read (`~/.m2/repository` or `--local-repo`) because Maven reads it
   too. Nothing is downloaded.
5. A `pom.xml` below `src/` or `target/` that no build refers to is not part of the project.
6. mvnup's plugin minimums are correct where I could not reproduce them (section 6).
7. An existing Enforcer `requireMavenVersion` should demand Maven 4 after the migration, not
   merely allow it, because the migrated POMs cannot be built with Maven 3.
8. `mvnw` and `mvnw.cmd` need no change. This was tested on Windows with `mvnw.cmd` only.
9. Removing the Develocity extension is acceptable because mvnup does it; a team that depends on
   build scans can keep it with `--skip core-extensions` and test.
