# AGENTS.md — instructions for AI coding agents (and humans)

## Repository layout

| Path | What it is |
|---|---|
| `migrate.java` | **The** deliverable: one Java 17 source file, run as `java migrate.java <project-dir>`. |
| `README.md` | Usage, prerequisites, language decision, limitations. |
| `REPORT.md` | What the script migrates and why: target version, Java rules, mvnup comparison, coverage matrix, plugin choices, limitations. |
| `SOURCES.md` | Every source used, with access date, version and the rule it informed. |
| `docs/ARCHITECTURE.md` | Design, data flow, and how to add/change/remove a rule (worked example). **Read before editing.** |
| `AGENTS.md` | This file. |

Tests, fixtures and tool configurations are not part of the deliverable. This file describes how to recreate them.

## Orientation in `migrate.java`

The file header lists the numbered sections. Jump by searching for the banner, e.g. `// 3. RULE REGISTRY`.

- To change **what** is migrated: section 4 (one class per rule) and `Registry.RULES` (section 3).
- To change **data** (plugin minimum versions, plugin Java requirements, Maven 4 defaults): `PluginCatalog` (4f) and `SuperPom` (4e).
- To change the **target Maven version**: `Target` (section 1), then re-check the data above against the new release.
- Do not touch the engine (section 5) to add a rule. If you think you must, the rule is probably not pure; see the contract in docs/ARCHITECTURE.md.

## Conventions

- **Rules are pure.** `apply`/`detect` read only the `ProjectState`. No `Files`, no `System.getenv`, no clock. File-system access lives in section 9 only.
- **Idempotence.** `apply` must return nothing when applied to its own result. The engine runs all rules until a pass is empty; a rule that oscillates makes the run fail after 10 passes.
- **Edit spans, never re-serialize.** Use `PomEditor` / `XmlEdit` / `TextEdits`. Never build a POM with a DOM library or string concatenation of the whole file. New elements: `XmlSnippet` + `XmlEdit.insertChild` or `PomSections.addChildren` (creates missing containers once).
- **One change per file per rule.** Collect edits in an `EditSet` / `PomEditor`. Use `editor.claim(element)` (done by `setText`/`remove`) so two decisions do not edit the same element.
- **Change values where they are defined.** Use `ValueSite.of(index, pom, element)` for anything that may be a `${property}`.
- **Every rule documents itself.** `RuleInfo.rationale` says what it does and why it is safe; `RuleInfo.sources` cites the evidence. Add the source to SOURCES.md and the rule to REPORT.md.
- **Findings for anything a human must decide.** Use `warning(path, message)` / `note(path, message)` from `Rule`.
- **Files outside POM/.mvn/mvnw.** Only with `Category.ERROR_FIX` and `Change.preventing("<the Maven 4 error>")`. `WriteScope` enforces this.
- **Style.** google-java-format (AOSP: 4 spaces, 100 columns); Javadoc on every non-private type and method (what, why, edge cases); methods ≤ 60 lines, cyclomatic ≤ 12, cognitive ≤ 15; `Optional` instead of `null` in signatures; no global mutable state; literal-first `equals`.

## Pitfalls (learned the hard way)

- **Text blocks with the wrapper scripts (section 11) must stay byte-exact.** `WrapperScripts.mvnw()/mvnwCmd()` verify the SHA-256 before use and fail if the content changed. Do not let tools "fix" whitespace there (it is excluded from Checkstyle with `CHECKSTYLE.OFF/ON: EmbeddedResource`).
- **`.mvn/maven.config` is one argument per line** in Maven ≥ 3.9 and 4 (not whitespace-separated). Use `MavenConfig.arguments`.
- **`4.0.0-rc-7` sorts below `4.0.0`.** `[3.6.3,4)` admits the RC but rejects the GA. See `EnforcerMavenVersionRule.excludesTarget`.
- **Do not rename `<modules>` inside profiles.** Maven 4.0.0-rc-7 strips project-level `<subprojects>` from consumer POMs, but not profile-level ones, so the consumer POM of a pom-packaged parent would fail to install.
- **Reactor version inference does not apply to profile or plugin dependencies.** `DefaultModelBuilder.inferDependencies` covers only project-level `<dependencies>` and `<dependencyManagement>`.
- **`installAtEnd`/`deployAtEnd`**: the docs say Maven 4 defaults them to true, but the default install/deploy plugins of rc-7 (3.2.0) still default to false. Do not remove explicit `true`.
- **Short-circuit evaluation in helpers**: when extracting boolean helpers, keep lazy evaluation (an eager array access broke the diff once).
- **Windows**: paths are normalised to `/` in `ProjectState`; `Processes.run` prefixes `cmd.exe /c` for non-`.exe` commands.

## Quality tooling (development only — the shipped script needs none of it)

| Tool | Version used | Purpose |
|---|---|---|
| JDK | 17.0.21 (Temurin) to run the script; 25 for tooling | `javac --release 17 -Xlint:all -Werror` = strict compile against the Java 17 API |
| google-java-format | 2.0.0 (`--aosp`) | formatter (4 spaces, 100 columns) |
| Error Prone | 2.52.0 + `io.github.eisop:dataflow-errorprone:3.41.0-eisop1` | bug patterns, all suggestions as warnings, `-Werror` |
| Checkstyle | 14.4.0 (`checkstyle-14.4.0-all.jar`) | Javadoc, naming, size, complexity, coding rules (config below) |
| PMD | 7.29.0 | all Java categories, curated exclusions with reasons (ruleset below) |

The final `migrate.java` is clean under all five (0 findings).

### Setup (any OS with a JDK ≥ 21 for the tools; Git Bash on Windows)

```sh
mkdir -p tools && cd tools
C=https://repo.maven.apache.org/maven2
curl -fLo ep.jar        $C/com/google/errorprone/error_prone_core/2.52.0/error_prone_core-2.52.0-with-dependencies.jar
curl -fLo dataflow.jar  $C/io/github/eisop/dataflow-errorprone/3.41.0-eisop1/dataflow-errorprone-3.41.0-eisop1.jar
curl -fLo gjf.jar       $C/com/google/googlejavaformat/google-java-format/2.0.0/google-java-format-2.0.0-all-deps.jar
curl -fLo checkstyle.jar https://github.com/checkstyle/checkstyle/releases/download/checkstyle-14.4.0/checkstyle-14.4.0-all.jar
curl -fLo pmd.zip https://github.com/pmd/pmd/releases/download/pmd_releases/7.29.0/pmd-dist-7.29.0-bin.zip && unzip -q pmd.zip
cd ..
```

### Commands

```sh
JAVAC_EXPORTS="--add-exports=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED --add-exports=jdk.compiler/com.sun.tools.javac.code=ALL-UNNAMED --add-exports=jdk.compiler/com.sun.tools.javac.file=ALL-UNNAMED --add-exports=jdk.compiler/com.sun.tools.javac.parser=ALL-UNNAMED --add-exports=jdk.compiler/com.sun.tools.javac.tree=ALL-UNNAMED --add-exports=jdk.compiler/com.sun.tools.javac.util=ALL-UNNAMED"

# 1. format (writes the file in place; afterwards convert CRLF to LF on Windows)
java $JAVAC_EXPORTS -jar tools/gjf.jar --aosp --replace migrate.java

# 2. strict compile against the Java 17 API
javac --release 17 -Xlint:all -Werror -d /tmp/classes migrate.java

# 3. Error Prone (run javac with -J prefixed exports, i.e. -J--add-exports=..., plus --add-opens for code and comp)
javac -J--add-exports=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED [... all exports above with -J ...] \
  -J--add-opens=jdk.compiler/com.sun.tools.javac.code=ALL-UNNAMED -J--add-opens=jdk.compiler/com.sun.tools.javac.comp=ALL-UNNAMED \
  --release 17 -Xlint:all -Werror -XDcompilePolicy=simple --should-stop=ifError=FLOW \
  -processorpath "tools/ep.jar:tools/dataflow.jar" \
  "-Xplugin:ErrorProne -XepAllSuggestionsAsWarnings -XepDisableWarningsInGeneratedCode -Xep:BooleanParameter:WARN -Xep:ClassName:OFF -Xep:DefaultPackage:OFF -Xep:ConstantPatternCompile:WARN -Xep:FieldCanBeFinal:WARN -Xep:FieldCanBeStatic:WARN -Xep:ForEachIterable:WARN -Xep:InterfaceWithOnlyStatics:WARN -Xep:LambdaFunctionalInterface:WARN -Xep:MissingBraces:WARN -Xep:MixedArrayDimensions:WARN -Xep:MultipleTopLevelClasses:WARN -Xep:MultiVariableDeclaration:WARN -Xep:PackageLocation:OFF -Xep:PrivateConstructorForUtilityClass:WARN -Xep:RemoveUnusedImports:WARN -Xep:ReturnMissingNullable:OFF -Xep:SwitchDefault:WARN -Xep:ThrowsUncheckedException:WARN -Xep:UngroupedOverloads:WARN -Xep:UnnecessaryBoxedVariable:WARN -Xep:UnnecessarilyFullyQualified:WARN -Xep:UnnecessaryStaticImport:WARN -Xep:UseEnumSwitch:WARN -Xep:WildcardImport:WARN -Xep:YodaCondition:OFF -Xep:CheckedExceptionNotThrown:WARN -Xep:InconsistentOverloads:WARN -Xep:InitializeInline:WARN -Xep:UnusedException:WARN -Xep:UnusedVariable:WARN -Xep:UnusedMethod:WARN -Xep:Var:OFF -Xep:Varifier:OFF" \
  -d /tmp/ep migrate.java

# 4. Checkstyle
java -jar tools/checkstyle.jar -c checkstyle.xml migrate.java

# 5. PMD
tools/pmd-bin-7.29.0/bin/pmd check --no-cache -R pmd.xml -d migrate.java -f text --use-version java-17
```

Error Prone checks switched off, and why: `ClassName`/`DefaultPackage`/`PackageLocation` (a single file run by the source launcher, `migrate.java` holds class `Migrate` in the unnamed package); `YodaCondition` (it conflicts with the literal-first null-safe `equals` that Checkstyle `EqualsAvoidNull` and PMD `LiteralsFirstInComparisons` require); `ReturnMissingNullable` (no `null` returns, `Optional` is used); `Var`/`Varifier` (style choices, contradicting each other).

### checkstyle.xml

```xml
<?xml version="1.0"?>
<!DOCTYPE module PUBLIC "-//Checkstyle//DTD Checkstyle Configuration 1.3//EN" "https://checkstyle.org/dtds/configuration_1_3.dtd">
<module name="Checker">
  <property name="charset" value="UTF-8"/>
  <property name="severity" value="error"/>
  <module name="SuppressWithPlainTextCommentFilter">
    <property name="offCommentFormat" value="CHECKSTYLE.OFF: EmbeddedResource"/>
    <property name="onCommentFormat" value="CHECKSTYLE.ON: EmbeddedResource"/>
  </module>
  <module name="FileTabCharacter"/>
  <module name="NewlineAtEndOfFile"/>
  <module name="LineLength">
    <property name="max" value="100"/>
    <property name="ignorePattern" value="^import |https?://|^\s*\* @see|^\s*[+(]?\s*&quot;[^&quot;]*&quot;[,;)]*$"/>
  </module>
  <module name="TreeWalker">
    <module name="MissingJavadocType"><property name="scope" value="package"/></module>
    <module name="MissingJavadocMethod">
      <property name="scope" value="package"/>
      <property name="allowMissingPropertyJavadoc" value="true"/>
      <property name="tokens" value="METHOD_DEF,CTOR_DEF,ANNOTATION_FIELD_DEF,COMPACT_CTOR_DEF"/>
      <property name="ignoreMethodNamesRegex" value="^(main)$"/>
      <property name="minLineCount" value="2"/>
    </module>
    <module name="SummaryJavadoc"/>
    <module name="JavadocMissingWhitespaceAfterAsterisk"/>
    <module name="JavadocBlockTagLocation"/>
    <module name="InvalidJavadocPosition"/>
    <module name="NonEmptyAtclauseDescription"/>
    <module name="AtclauseOrder"/>
    <module name="JavadocMethod"><property name="accessModifiers" value="public,protected,package"/><property name="allowMissingParamTags" value="true"/><property name="allowMissingReturnTag" value="true"/></module>
    <module name="ConstantName"/> <module name="LocalVariableName"/> <module name="LocalFinalVariableName"/>
    <module name="MemberName"/> <module name="MethodName"/> <module name="ParameterName"/>
    <module name="LambdaParameterName"/> <module name="StaticVariableName"/> <module name="TypeName"/>
    <module name="RecordComponentName"/> <module name="PatternVariableName"/>
    <module name="AbbreviationAsWordInName"><property name="allowedAbbreviationLength" value="3"/></module>
    <module name="AvoidStarImport"/> <module name="RedundantImport"/> <module name="UnusedImports"/> <module name="IllegalImport"/>
    <module name="MethodLength"><property name="max" value="60"/><property name="countEmpty" value="false"/></module>
    <module name="ParameterNumber"><property name="max" value="7"/><property name="tokens" value="METHOD_DEF,CTOR_DEF"/></module>
    <module name="CyclomaticComplexity"><property name="max" value="12"/><property name="switchBlockAsSingleDecisionPoint" value="true"/></module>
    <module name="BooleanExpressionComplexity"><property name="max" value="5"/></module>
    <module name="NestedIfDepth"><property name="max" value="3"/></module>
    <module name="NestedForDepth"><property name="max" value="2"/></module>
    <module name="NestedTryDepth"><property name="max" value="1"/></module>
    <module name="AnonInnerLength"><property name="max" value="30"/></module>
    <module name="LambdaBodyLength"><property name="max" value="15"/></module>
    <module name="EqualsHashCode"/> <module name="CovariantEquals"/> <module name="EqualsAvoidNull"/>
    <module name="StringLiteralEquality"/> <module name="SimplifyBooleanExpression"/> <module name="SimplifyBooleanReturn"/>
    <module name="InnerAssignment"/> <module name="EmptyStatement"/>
    <module name="EmptyBlock"><property name="option" value="text"/></module>
    <module name="EmptyCatchBlock"><property name="commentFormat" value=".+"/></module>
    <module name="MissingSwitchDefault"/> <module name="DefaultComesLast"/> <module name="FallThrough"/>
    <module name="MultipleVariableDeclarations"/> <module name="OneStatementPerLine"/>
    <module name="ModifiedControlVariable"/> <module name="ParameterAssignment"/> <module name="UnnecessaryParentheses"/>
    <module name="UnusedLocalVariable"/> <module name="UnnecessarySemicolonInEnumeration"/>
    <module name="UnnecessarySemicolonAfterTypeMemberDeclaration"/>
    <module name="IllegalInstantiation"><property name="classes" value="java.lang.Boolean,java.lang.Integer,java.lang.Long"/></module>
    <module name="IllegalThrows"/> <module name="AvoidNestedBlocks"/> <module name="MissingOverride"/> <module name="NeedBraces"/>
    <module name="ArrayTypeStyle"/> <module name="UpperEll"/> <module name="ModifierOrder"/> <module name="RedundantModifier"/>
    <module name="FinalClass"/> <module name="HideUtilityClassConstructor"/> <module name="OneTopLevelClass"/>
    <module name="TodoComment"><property name="format" value="(TODO|FIXME|XXX)"/></module>
    <module name="VisibilityModifier"><property name="packageAllowed" value="false"/><property name="protectedAllowed" value="false"/></module>
  </module>
</module>
```

### pmd.xml

```xml
<?xml version="1.0"?>
<ruleset name="migrate-strict" xmlns="http://pmd.sourceforge.net/ruleset/2.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://pmd.sourceforge.net/ruleset/2.0.0 https://pmd.sourceforge.io/ruleset_2_0_0.xsd">
  <description>All PMD 7 Java categories with justified exclusions (see AGENTS.md).</description>
  <rule ref="category/java/bestpractices.xml"><exclude name="TypeNameMismatch"/></rule>
  <rule ref="category/java/errorprone.xml">
    <exclude name="AvoidDuplicateLiterals"/><exclude name="AvoidLiteralsInIfCondition"/>
    <exclude name="AvoidFieldNameMatchingMethodName"/>
  </rule>
  <rule ref="category/java/errorprone.xml/EmptyCatchBlock">
    <properties><property name="allowCommentedBlocks" value="true"/></properties>
  </rule>
  <rule ref="category/java/multithreading.xml"><exclude name="UseConcurrentHashMap"/><exclude name="DoNotUseThreads"/></rule>
  <rule ref="category/java/performance.xml">
    <exclude name="AvoidInstantiatingObjectsInLoops"/><exclude name="ConsecutiveAppendsShouldReuse"/>
    <exclude name="InsufficientStringBufferDeclaration"/><exclude name="ConsecutiveLiteralAppends"/>
  </rule>
  <rule ref="category/java/security.xml"/>
  <rule ref="category/java/design.xml">
    <exclude name="GodClass"/><exclude name="TooManyMethods"/><exclude name="NcssCount"/><exclude name="ExcessiveImports"/>
    <exclude name="CouplingBetweenObjects"/><exclude name="LoosePackageCoupling"/><exclude name="LawOfDemeter"/>
    <exclude name="CyclomaticComplexity"/>
  </rule>
  <rule ref="category/java/design.xml/CyclomaticComplexity">
    <properties><property name="methodReportLevel" value="12"/><property name="classReportLevel" value="100000"/></properties>
  </rule>
  <rule ref="category/java/codestyle.xml">
    <exclude name="NoPackage"/><exclude name="MethodArgumentCouldBeFinal"/><exclude name="LocalVariableCouldBeFinal"/>
    <exclude name="OnlyOneReturn"/><exclude name="ShortVariable"/><exclude name="LongVariable"/><exclude name="ShortMethodName"/>
    <exclude name="ShortClassName"/><exclude name="CommentDefaultAccessModifier"/>
    <exclude name="LocalVariableDeclarationShouldBeAtStartOfBlock"/><exclude name="ConfusingTernary"/>
    <exclude name="AtLeastOneConstructor"/>
  </rule>
  <rule ref="category/java/documentation.xml"><exclude name="CommentRequired"/><exclude name="CommentSize"/></rule>
</ruleset>
```

PMD exclusions and why:
- Whole-file metrics (`GodClass`, `TooManyMethods`, `NcssCount`, `ExcessiveImports`, `CouplingBetweenObjects`, `LoosePackageCoupling`): the single-file requirement makes the outer class a namespace, so these metrics do not measure a design unit. Per-method limits stay strict.
- Rules that contradict each other or the formatter (`MethodArgumentCouldBeFinal`, `LocalVariableCouldBeFinal`, `OnlyOneReturn`, `ShortVariable`, `LongVariable`, `ShortMethodName`, `ShortClassName`, `CommentDefaultAccessModifier`, `LocalVariableDeclarationShouldBeAtStartOfBlock`, `LawOfDemeter`, `ConfusingTernary`, `AtLeastOneConstructor`).
- `CommentRequired`/`CommentSize`: documentation is enforced by Checkstyle's Javadoc checks.
- `AvoidDuplicateLiterals`/`AvoidLiteralsInIfCondition`: XML element names read better inline.
- `AvoidFieldNameMatchingMethodName`: record-style accessors.
- `UseConcurrentHashMap`/`DoNotUseThreads`: single-threaded program, apart from one output-pump thread per child process in `--verify`.
- Micro-optimisations (`AvoidInstantiatingObjectsInLoops`, `ConsecutiveAppendsShouldReuse`, `ConsecutiveLiteralAppends`, `InsufficientStringBufferDeclaration`).

## How to test a change (tests are not shipped; recreate them)

1. **Unit-level**: compile `migrate.java` to classes (`javac --release 17 -d classes migrate.java`) and write a small test class in the default package that builds an in-memory `Migrate.ProjectState` (`new Migrate.ProjectState(Path.of("."), files, paths, p -> Optional.empty(), Migrate.ExternalPoms.none(), false)`) and runs `Migrate.Engine.run(state, Migrate.Registry.RULES)`. Assert on `finalState().text("pom.xml")`, on the log, and that a second `Engine.run` on `finalState()` logs nothing.
2. **Fixture projects**: keep a few small projects (single module with CRLF/BOM/tabs; multi-module with profiles, `${revision}`, property-managed plugin versions, an old jar-based wrapper, `.mvn/maven.config`; a project whose parent lives in a fake local repository passed with `--local-repo`). Run the script, run it again (expect `Changes (0 in 0 files)` and byte-identical files), and compare with recorded golden outputs (`--format json`).
3. **Real Maven**: `--verify --maven3-cmd "<maven-3.9>/bin/mvn" --maven4-cmd "<maven-4.0.0-rc-7>/bin/mvn"` must report 0 unexpected differences, and `./mvnw install` on the migrated fixture must succeed without `[WARNING]`s caused by the migration.
4. Run the five quality gates above.
