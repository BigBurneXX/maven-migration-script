# AGENTS.md: working on migrate.java

This file is for maintainers of `migrate.java`, human or AI. Start with [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Layout

| File | Purpose |
|------|---------|
| `migrate.java` | the whole script: one Java 17 source file, package `migrate`, about 13k lines; navigate with `// SECTION:` |
| `README.md` | usage, prerequisites, language and mvnup decisions, limitations |
| `REPORT.md` | every rule, the coverage matrix, plugin choices, experiments, tooling, assumptions |
| `SOURCES.md` | every source with URL, date, version, what it informed, and whether it is authoritative; flagged claims |
| `docs/ARCHITECTURE.md` | design, data flow, rule API, how to add a rule, retargeting |

## Commands

```sh
java migrate.java --help                          # run (JDK 17+)
java migrate.java --dry-run path/to/project       # see the diff without writing
javac -Xlint:all -Werror -d out migrate.java      # compile check (must be warning-free)
```

There is no build file. The script must keep running with `java migrate.java` on a plain JDK 17. For the same reason
there are **no dependencies**: only `java.*` APIs.

## Conventions

- **One rule = one class**, with a `static final RuleInfo INFO` (id, title, rationale, source, kind), registered in
  `RuleRegistry`. Never add rule logic to the engine.
- **Rules are pure.** `detect` must not do I/O, read the clock or use mutable static state. Facts come from
  `RuleContext`. A rule that needs a new fact gets it through a new `RuleContext` method, which `DefaultRuleContext`
  computes beforehand.
- **Never write files directly.** Return findings. The orchestration writes once, atomically, at the end.
- **Preserve formatting.** Edit XML only through `XmlEditor` (text splicing). Never re-serialize a document, and never
  use the JDK's DOM, SAX or StAX for writing: they lose formatting. New elements must use `XmlSnippet` so that they
  copy the surrounding indentation and line separator.
- **Every change needs a reason and a source.** Rationale texts must say why the change is needed or safe for Maven
  4.0.0-rc-7. Sources must be authoritative (Maven docs, or Maven source at the release tag) or an experiment
  documented in REPORT.md#verified-by-experiment. Add new sources to SOURCES.md.
- **Lowest working version.** Plugin upgrades go to the lowest version that works, never higher without a documented
  bug reason, and never lower than what the project has.
- **Only migration-related changes.** No reformatting, no "improvements" that Maven 4 does not need.
- **Javadoc** on every type and every non-private method. Explain *why*, not *what*.
- **Style:** google-java-format 2.0.0 `--aosp`, line length ≤ 120. Use `Objects.equals(x, "literal")` for String
  comparisons, which is null-safe and satisfies both Error Prone and PMD.

## Quality gate (all must be clean before a change is done)

The development tooling is not delivered. It consists of a small Maven project that compiles a copy of `migrate.java`:

| Tool | Configuration |
|------|---------------|
| javac | `-Xlint:all -Werror` |
| Error Prone 2.53.0 | all checks as errors, including disabled-by-default ones; the exclusions are listed in REPORT.md section 10 |
| Checkstyle 14.4.0 | Google style, 4-space indent, Javadoc required, cyclomatic complexity ≤ 15, method length ≤ 80 |
| PMD 7.29.0 | all categories, documented exclusions |
| google-java-format 2.0.0 | `--aosp` |
| tests | unit tests (in-memory rules, XML round trips, log parser, diff), plus a harness that migrates four fixture projects. For each fixture it checks the exit code and the result of `./mvnw -o verify`, then runs the migration again and requires zero changes with byte-identical files |

When you add a rule, add its unit test and run the harness. A rule is only done when a second run makes no changes.

## Pitfalls (learned the hard way)

- **Do not write Java source through shell heredocs or unescaped scripting strings.** Backslashes are silently
  rewritten: `"\\s+"` became `"\s+"`, which Java 15+ reads as an escaped *space*. Edit the file with an editor or
  through raw strings only.
- **`Objects.requireNonNullElse(a, b)` throws if `b` is null.** For "first non-null, may be null" use an explicit
  conditional. This mistake broke the log parser once.
- **Static initialization order:** a `static final` field initialized by a method runs at its textual position, so
  constants the method uses must be declared above it.
- **maven-compiler-plugin 3.x ignores `<sources><targetVersion>`.** Any rule that writes `targetVersion` relies on
  `compiler-for-sources`.
- **Compiler 4 reads `1.8` as release 1.** Always normalize with `Knowledge.javaFeature`.
- **`<sources>` merge per source between parent and child.** A child that declares its own main-java source loses the
  inherited `targetVersion`.
- **rc-7 leaves `${pom.*}` uninterpolated** without any warning. Only text comparison finds it.
- **Records with array components** need explicit content comparison (`Arrays.equals`); the generated `equals` compares
  references.
- **The effective model is frozen** after the first trial build. Rules that depend on it must tolerate a model that
  is slightly older than the current state.
- **File scope is a convention:** only `SCOPED_FIX` rules may load files outside POMs, `.mvn/**` and the wrapper
  scripts.
- **Trial builds never install or deploy.** Do not add goals that publish, and never write outside the project except
  for scratch copies and logs in the system temp directory.

## Retargeting

See docs/ARCHITECTURE.md, section 6. The target is a single constant (`Target.MAVEN_VERSION`). Everything that
depends on it lives in `Target` and `Knowledge`.
