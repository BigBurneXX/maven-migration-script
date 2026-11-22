# Architecture of `migrate.java`

## Goals that shaped the design

1. **One file, no dependencies.** The script runs with `java migrate.java` on a bare JDK 17. Everything —
   rules, engine, XML editor — is in `migrate.java`, organized in numbered sections.
2. **A rule is the unit of change.** Each migration rule is one self-contained class. The engine never knows
   what a rule does; it only runs the rules listed in the registry, in order.
3. **Nothing is written unless everything succeeded.** Rules work on in-memory documents. Files are written at
   the very end, after every document has been re-serialized and re-parsed.
4. **Lossless editing.** Untouched parts of a POM are written back byte for byte (encoding, BOM, line endings,
   indentation, attribute quoting, comments, CDATA, DOCTYPE).

## File layout

| Section | Content | Who edits it |
|---|---|---|
| 1. `Target` | Maven version, model version/namespace/schema, distribution checksum, Maven 4 plugin versions, rc-7 lifecycle plugin defaults, packaging → plugin map | Retargeting |
| 2. `Src` | Citation constants (URLs, `SOURCES.md#experiments`) | Adding a source |
| 3. `registry()` | Ordered list of all rules | Adding/removing/reordering rules |
| 4. Rules | One `static final class …Rule extends Rule` per rule | Adding/changing rules |
| 5. Rule API | `Rule` (id, title, rationale, sources, `apply`) and `Ctx` (what a rule may touch) | Rarely |
| 6. Engine | CLI, `Project` (discovery, POM graph, text files), `Report`, `Writer` | Never for rule work |
| 7. POM helpers | `Pom`, `Poms` (navigation/edit helpers), `TextFile`, `Props`, `MavenConfig` | When a helper is missing |
| 8. XML | `XmlDoc`, `XElement`, `XmlParser`, `Schema` (element order) | Rarely |
| 9. `Versions` | Maven-style version comparison | Rarely |

## Data flow

```
java migrate.java [--dry-run] <dir>
        │
        ▼
 main ──► run(dir)
            │
            ├─ Project.load(dir)
            │     ├─ start at <dir>/pom.xml, follow <modules>/<subprojects> (also in profiles),
            │     │  4.1.0 auto-discovery, and parents inside <dir> reached via relativePath
            │     ├─ XmlDoc.load: decode (XML declaration encoding, BOM), parse losslessly,
            │     │  verify serialize(parse(bytes)) == bytes  (otherwise: refuse, exit 2)
            │     └─ link each Pom to its parent Pom inside the build
            │
            ├─ for rule in registry():           (fixed order)
            │     rule.apply(new Ctx(project, rule))
            │        • reads/edits XElements of Poms and TextFiles (.mvn/*) in memory
            │        • records ctx.change(...) / ctx.advise(...) in the Report
            │     any exception ──► abort, nothing written, exit 2
            │
            ├─ project.pendingUpdates()
            │     serialize every document, re-parse it (well-formedness), keep only changed files
            │
            ├─ --dry-run: print Report.render(...) to stdout, exit 0
            └─ otherwise: Writer.writeAll(updates + REPORT.md)
                  • refuses paths outside <dir> (real path check, no symlinks)
                  • stages each file as a temp file in its directory, then atomic move; deletions last
                  • nothing changed → nothing written (REPORT.md untouched) → idempotent
```

## The rule contract

```java
static final class ExampleRule extends Rule {
    // Source: <URL> (<what the source says>)        <- required next to every rule
    ExampleRule() {
        super("example-id",                  // stable kebab-case id, shown in REPORT.md
              "Short title",                 // one line, shown in REPORT.md
              "Default 'why' for changes",   // used when ctx.change(...) gets no explicit reason
              Src.MIGRATION, Src.EXPERIMENT);// at least one citation (constructor enforces it)
    }

    @Override
    void apply(Ctx ctx) { ... }
}
```

A rule **must**

- be **idempotent**: on an already migrated project it must change nothing and record nothing. Check the target
  state first (e.g. "is the namespace already 4.1.0?") instead of blindly re-applying.
- edit **only** through the in-memory model: `XElement` methods for POMs, `ctx.project().text(".mvn/…")` for
  other files. Never use `Files.write` — the engine owns all writing (and `--dry-run`).
- record every modification with `ctx.change(pom, what)` (or with an explicit `why`), and everything that needs
  a human with `ctx.advise(pom, message)`. A change that is not recorded is a bug.
- throw only for programming errors; a `RuntimeException` aborts the whole run safely.

What a rule can use:

| Need | API |
|---|---|
| All POMs (build order: root first) | `ctx.poms()`; root POM `ctx.project().top()`; inheritance roots `ctx.project().inheritanceRoots()`; a POM's descendants `ctx.project().subtree(pom)` |
| Parent inside the build | `pom.parent()`, `pom.ancestors()`; find a project: `ctx.project().findByGa(g, a)` |
| Coordinates/properties | `pom.artifactId()`, `pom.groupIdRaw()`, `pom.versionRaw()`, `pom.packaging()`, `pom.property(name)`, `pom.resolve("${…}")` |
| Navigation | `el.child("build", "plugins")`, `el.childText("version")`, `el.elements("plugin")`, `el.descendants()`, `el.attr(name)`, `el.attrNames()` |
| Typical POM places | `Poms.modelContainers(pom)` (project + profiles), `Poms.builds`, `Poms.plugins(pom[, g, a])`, `Poms.pluginsIn(build)`, `Poms.configurations(plugin)`, `Poms.dependencyLists(pom, includeManagement)`, `Poms.profiles` |
| Editing | `el.setText(v)`, `el.rename(n)`, `el.remove()`, `el.add(name[, text])` (inserted at the schema position with detected indentation), `el.getOrAdd(name)`, `el.addAfter(sibling, name, text)`, `el.setAttr/removeAttr` (line breaks/tabs in values are written as `&#10;`/`&#13;`/`&#9;`), `el.collapseIfEmpty()` |
| Edit helpers | `Poms.setValue(ctx, pom, el, value, what)` (follows `${property}` to its definition), `Poms.setProperty`, `Poms.findOrAddPlugin`, `Poms.mainSource(pom, scope, lang)`, `Poms.removeIfEmpty`, `Poms.removeIfBare`, `Poms.removeEmptyChain` |
| Other files | `TextFile f = ctx.project().text(".mvn/maven.config")` (any project-relative path, e.g. a Checkstyle config); `f.exists()`, `f.lines()`, `f.setLines(..)`, `f.set(..)`, `f.delete()`; `Props.get/set/remove` for `.properties`; `MavenConfig.tokens(line)`; `XmlDoc.parse(text, name)` for XML files |
| Versions | `Versions.compare(a, b)`, `Versions.major(v)` |

## Ordering

`registry()` runs rules top to bottom; each rule sees the result of the previous ones. The comments in the
registry name every ordering dependency, e.g.

- `PluginUpgradesRule` → `Maven4NativePluginsRule` → `LockLifecyclePluginVersionsRule` (later rules must not
  re-pin what earlier ones set);
- `RetiredSourceLevelToolchainRule` before `CompilerTargetToSourcesRule` (it reads the declared Java level);
- `ModelVersionRule` is the first 4.1.0 rule, `NoHttpPomNamespaceRule` directly after it (it reads the new
  namespace); `ChildCoordinatesInferenceRule` before `ParentInferenceRule`;
  `BomPackagingRule` before `ReactorManagedDependencyRule`; `ModelVersionInferenceRule` last.

Place a new rule after the rules whose output it reads and before the rules that read its output.

## How to add a rule — step by step

1. **Find and record the source.** Find the official statement (Maven docs, release notes, rc-7 source/mvnup).
   Add it to `SOURCES.md` (and to `Src` if it is reused). If the behaviour is not documented precisely, verify it
   with Maven 4.0.0-rc-7 and add an `X…` entry to the *Experiments* table.
2. **Write the class** in section 4, next to related rules: constructor with id/title/rationale/sources, a
   `// Source:` comment, and `apply`. Make it idempotent and record every change.
3. **Register it** in `registry()` at the right position (see *Ordering*). Nothing else in the engine changes.
4. **Compile strictly:** `javac -Xlint:all -Werror -d <tmp> migrate.java` (must be warning-free).
5. **Test** on a sample project: `--dry-run` (no file touched, report shows the change), real run, second run
   ("Nothing to migrate"), then `mvn verify` with Maven 4.0.0-rc-7.
6. **Document**: if the rule adds a limitation, add it to README *Known limitations*.

### Worked example: drop `<prerequisites>` from non-plugin projects

*(Illustration of the procedure only — this rule is not part of the script.)*

Step 1 — source: the POM reference defines `prerequisites/maven` as "For a plugin project (packaging is
maven-plugin), the minimum version of Maven required to use the resulting plugin". The reference is already in
`SOURCES.md` (D7) and in `Src.MODEL`, so no new entry is needed.

Step 2 — the class, placed in section 4 near `DeprecatedModelElementsRule`:

```java
/** Removes <prerequisites> from projects that are not Maven plugins. */
static final class PrerequisitesRule extends Rule {
    // Source: https://maven.apache.org/ref/4.0.0-rc-7/api/maven-api-model/maven.html (prerequisites/maven:
    //         "For a plugin project (packaging is maven-plugin), the minimum version of Maven required ...")
    PrerequisitesRule() {
        super("prerequisites", "Drop <prerequisites> outside plugin projects",
                "Model 4.1.0 defines prerequisites/maven for plugin projects (packaging maven-plugin) only.",
                Src.MODEL);
    }

    @Override
    void apply(Ctx ctx) {
        for (Pom pom : ctx.poms()) {
            XElement prerequisites = pom.root().child("prerequisites");
            if (prerequisites == null || "maven-plugin".equals(pom.packaging())) {
                continue;                       // nothing to do -> idempotent
            }
            prerequisites.remove();             // also removes its indentation
            ctx.change(pom, "removed <prerequisites>");
        }
    }
}
```

Step 3 — registry:

```java
                new DeprecatedModelElementsRule(),
                new PrerequisitesRule(),
                new ResourceFilteringBinaryRule(),
```

Steps 4–6 — compile with `-Xlint:all -Werror`, run `--dry-run`, run twice, build with rc-7. The report now has
a `prerequisites` row in the summary and one line per removed element, citing `Src.MODEL`.

## How to change a rule

1. Find it by id: search for `super("<id>"` in `migrate.java`; the id is also in every report line.
2. Change the logic inside the class only. Keep it idempotent and keep the `// Source:` comment and the sources
   in the constructor accurate (update `SOURCES.md` if a new source is used).
3. Data-driven rules are changed by editing their table, e.g. a new minimum plugin version is one line in
   `PluginUpgradesRule.MINIMUM`:

   ```java
   "org.apache.maven.plugins:maven-javadoc-plugin", new String[] {"3.12.0", null, null},
   ```

   (columns: minimum version, latest 4.x pre-release to keep or `null`, minimum JDK or `null`).
4. Run steps 4–5 of *How to add a rule*.

## How to remove a rule

1. Delete its line from `registry()` and delete its class.
2. Check the registry comments: if another rule was ordered relative to it, keep that order consistent.
3. Remove sources that nothing cites any more from `Src` (the compiler does not warn about unused constants) and
   from `SOURCES.md`, and remove README limitations that only concerned this rule.
4. Compile strictly and re-run the sample projects.

## Retargeting to another Maven version

1. Update section 1 (`Target`): Maven version, checksum, Maven 4 plugin versions, lifecycle defaults (from the
   new `maven-core` `pom.xml`).
2. Re-read the new release notes and mvnup sources; update rule tables (e.g. `PluginUpgradesRule.MINIMUM`).
3. Re-run the experiments in `SOURCES.md` whose results rules rely on (X1–X16), adjust rules where results differ.
