# Instructions for AI coding agents

This repository contains a tool that migrates Maven 3 projects to Maven 4 (POM model 4.1.0). Read
`docs/ARCHITECTURE.md` before changing code; this file is the short version plus the traps.

## Layout

| Path | What |
|------|------|
| `v2/src/main/java/maven4migrate/` | **The maintained implementation.** Overview comment at the top of `Main.java`. |
| `v2/src/main/java/maven4migrate/rules/` | One class per rule (`…Rule`) or report-only check (`…Check`). |
| `v2/src/main/java/maven4migrate/engine/RuleRegistry.java` | The only list of rules (order matters, constraints in its comment). |
| `v2/src/test/java/` | Unit tests (one per rule, `testing.TestProject` builds in-memory projects) and `FixturesEndToEndTest`. |
| `migrate_v2.java` | Launcher: compiles `v2/src/main/java` in memory, runs `maven4migrate.Main`. Do not add logic here. |
| `migrate_v1.java` | Phase 1 single-file version, same behaviour. Not the place for new features. |
| `tests/fixtures/<name>/` | `input/` (Maven 3 project), `expected/`, `expected-log.json`, optional `args.txt`, `expected-exit.txt`, `maven-goals.txt`, `skip-maven3.txt`. |
| `tests/RunFixtures.java` | Fixture runner for both versions; can also build fixtures with real Maven. |
| `SOURCES.md` | Every source (S-numbers). Every rule's `RuleInfo.source` must cite one. |

## Commands

```
java migrate_v2.java --dry-run <project>                       # run the tool (JDK 17+)
mvn -f v2 verify                                               # tests + Error Prone/NullAway (-Werror) + Checkstyle + Spotless
mvn -f v2 spotless:apply                                       # format before verify
java tests/RunFixtures.java --script migrate_v2.java           # end-to-end on all fixtures
java tests/RunFixtures.java --script migrate_v1.java --compare-with migrate_v2.java   # v1/v2 parity
java tests/RunFixtures.java --script migrate_v2.java --update  # regenerate goldens, then REVIEW the diff
```

The dev build needs Maven 4 (the dev POM uses model 4.1.0) and JDK 21+. The shipped tool needs only JDK 17+.

## Conventions

* A rule is pure: `detect(ProjectSnapshot, Settings)` returns a `RulePlan`. No `java.io`/`java.nio.file.Files` in
  rules; read files through `project.files()` / `project.textFile(...)`.
* Edit text only through `XmlEditor` (never re-serialise XML). Fragments use `\n` and `\t` per indentation level.
* Every change and finding gets a message that says what and briefly why; messages are part of the golden logs.
* `Optional` for absent values, `@Nullable` (our own `maven4migrate.util.Nullable`) only where a record component
  or field is legitimately null. NullAway runs on everything.
* Small methods (Checkstyle: max 60 lines, cyclomatic complexity 12, 8 parameters), Javadoc on every public type
  and method, no global mutable state.
* New behaviour needs a unit test, and fixtures/goldens if it changes them.

## Pitfalls (each of these happened)

1. **Sources must be pure ASCII.** JDK 17 reads source files in the platform charset (Cp1252 on Windows); UTF-8
   became the default only in JDK 18. Checkstyle enforces this. Write non-ASCII characters as numbers, e.g.
   `(char) 0xFC` or the constant `XmlEscaping.BYTE_ORDER_MARK`. Note: some editing tools turn a typed backslash-u
   escape into the raw character, so prefer the numeric form.
2. **Java 17 only.** No pattern matching in `switch`, no record patterns, no `List.getFirst()`, no unnamed
   variables. The launcher compiles with `--release 17`; test with a JDK 17 when in doubt.
3. **Never compare `PomFile`s with `==`** - snapshots are re-created after every plan; compare `path()`.
4. **Order in `RuleRegistry` matters** (e.g. parent inference needs the corrected relativePath, plugin locking runs
   after plugin upgrades). Read the constraints in its class comment.
5. **Maven's real behaviour beats documentation and mvnup.** mvnup removes some things Maven does not infer
   (profile/plugin dependency versions, reactor `dependencyManagement`). Check `DefaultModelBuilder` (S11b) before
   adding an inference.
6. **Golden files are the specification.** After `--update`, read the diff; do not update goldens to make a
   failing test pass without understanding why it failed.
7. **Do not write outside the project or before verification.** All writes go through `io.ProjectWriter`.
8. On Windows/OneDrive, directories may be read-only or briefly locked; the fixture runner retries deletes.
