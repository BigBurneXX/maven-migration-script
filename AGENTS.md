# Instructions for AI coding agents

This repository contains one program: `migrate.java`, a Java 17 single-file script that migrates Maven 3
projects to Maven 4.0.0-rc-7 (POM model 4.1.0). Read `docs/ARCHITECTURE.md` before changing anything; it
explains the sections of the file, the rule contract and the step-by-step procedures.

## Hard constraints

- **Single file, JDK 17 only.** Keep everything in `migrate.java`. No external libraries, no build tool, no
  language features or JDK APIs newer than Java 17. It must keep running as `java migrate.java …`.
- **The engine is not touched for rule work.** Adding, changing or removing a migration = editing one rule class
  in section 4 and/or one line in `registry()` (section 3). If a rule needs a missing capability, add a small,
  general helper to section 7 (`Poms`, `TextFile`, …) or 8 (`XElement`), never rule-specific code in the engine.
- **Rules never touch the file system for writing.** They edit `XElement`s and `TextFile`s in memory; only
  `Writer` writes, and only inside the project directory. This is what makes `--dry-run` and "nothing written
  on error" true.
- **Every rule is idempotent.** A second run on a migrated project must produce no change and no report entry.
- **Every rule cites its source**: a `// Source:` comment next to the rule and at least one entry in the
  constructor's `sources` (the constructor rejects none). New sources go into `SOURCES.md`; behaviour you
  verified by running Maven goes into the *Experiments* table of `SOURCES.md` and is cited as `Src.EXPERIMENT`.
- **Every modification is recorded** with `ctx.change(...)`; anything a human must decide is `ctx.advise(...)`.
- **Do not rely on memory of Maven 4.** Check the official docs, the rc-7 release notes or the rc-7 sources
  (`SOURCES.md` lists them) and, when behaviour matters, verify it with Maven 4.0.0-rc-7.
- **Preserve formatting.** Use the `XElement` editing methods (`add`, `getOrAdd`, `remove`, `setText`,
  `rename`, `setAttr`); they keep indentation and line endings. Never rebuild a POM from scratch.
- **Null-safety pitfall:** `Set.of(...)`/`List.of(...).contains(null)` throws. `childText(...)` returns `null`
  for missing elements, so compare with `"x".equals(value)` or check for `null` first.

## Definition of done for a change

1. `javac -Xlint:all -Werror -d <tmp-dir> migrate.java` compiles without warnings (JDK 17).
2. On at least one sample Maven 3 project that exercises the change:
   - `java migrate.java --dry-run <copy>` modifies no file and shows the expected change in the report;
   - `java migrate.java <copy>` applies it; a second run prints "Nothing to migrate" and changes no byte;
   - `mvn clean verify` (or `install`) with Maven 4.0.0-rc-7 succeeds without new warnings.
3. `README.md` (*What it changes*, *Known limitations*), `SOURCES.md` and `docs/ARCHITECTURE.md` are updated
   when the change affects them. Keep the rule count in README accurate.

Tests, fixtures and sample projects are not part of the deliverables; create them outside the repository (e.g.
in a temp directory) and never commit them here.

## Orientation

| Task | Where |
|---|---|
| Change target Maven version or Maven 4 plugin versions | section 1 `Target` |
| Add/remove/reorder rules | section 3 `registry()` (ordering dependencies are commented there) |
| Plugin minimum versions | `PluginUpgradesRule.MINIMUM` |
| Find the rule behind a REPORT.md line | search for `super("<rule-id>"` |
| XML formatting problems | section 8 (`XElement.insert`, `remove`, `XmlDoc.detectIndent`) |
| Project discovery / which POMs are migrated | `Project.load`, `Pom.declaredSubprojects` |
| Report layout | `Report.render` |

## Behaviour that looks wrong but is intentional

- `maven-jar-plugin`, `maven-resources-plugin`, `maven-clean-plugin` and `maven-source-plugin` stay on 3.x;
  only compiler/install/deploy move to Maven 4 betas (see `SOURCES.md` X4, X5).
- `maven-enforcer-plugin` minimum is 3.6.0, not mvnup's 3.5.0 (X5).
- Overridden Java levels use the `maven.compiler.release` property with an inherited
  `<targetVersion>${maven.compiler.release}</targetVersion>` instead of per-module `<sources>` (X2).
- `maven.compiler.source/target` are set to empty values when the build inherits from an external parent (X13).
- Classic profile activations are not converted to `<condition>` (X16); only the `packaging` property is (X10).
- `REPORT.md` is not rewritten when nothing changed (idempotency of the project directory).
