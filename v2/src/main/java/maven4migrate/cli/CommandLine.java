package maven4migrate.cli;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RuleKind;
import maven4migrate.settings.OutputFormat;
import maven4migrate.settings.Settings;

/**
 * Parses the command line into a {@link Command}. The opt-out flags come from the rules' metadata
 * ({@link RuleInfo#optOutFlag()}), so a new rule needs no change here.
 */
public final class CommandLine {

    private final List<Rule> rules;

    /** Creates a parser that knows the given rules. */
    public CommandLine(List<Rule> rules) {
        this.rules = List.copyOf(rules);
    }

    /** The usage text, including one line per opt-out flag. */
    public String usage(String launcher) {
        StringBuilder sb = new StringBuilder();
        sb.append("Usage: java ").append(launcher).append(" [options] <project-dir>\n\n");
        sb.append("Migrates the Maven 3 project in <project-dir> to Maven 4 (POM model 4.1.0).\n\n");
        sb.append("Options:\n");
        sb.append("  --dry-run                     show what would change, write nothing\n");
        sb.append("  --format text|json            output format of the change log (default: text)\n");
        sb.append("  --maven-version <version>     target Maven 4 version (default: ")
                .append(Settings.DEFAULT_MAVEN_VERSION)
                .append(")\n");
        sb.append("  --java-version <n>            target Java release (default: ")
                .append(Settings.DEFAULT_JAVA_VERSION)
                .append(")\n");
        sb.append("  --disable <rule-id>[,...]     disable optional rules by id (see --list-rules)\n");
        sb.append("  --keep-source-target          raise source/target but do not convert them to release\n");
        sb.append(
                "  --minimal-plugin-upgrades     only raise plugins to the Maven 4 minimum, not to Maven 4 defaults\n");
        sb.append("  --list-rules                  list all rules and exit\n");
        sb.append("  --help                        show this help\n\n");
        sb.append("Opt-out flags for judgment-call modernizations (all enabled by default):\n");
        for (Rule rule : rules) {
            rule.info()
                    .optOutFlag()
                    .ifPresent(flag -> sb.append(String.format(
                            "  %-29s disable %s%n", flag, rule.info().id())));
        }
        return sb.toString();
    }

    /** Parses the arguments. */
    public Command parse(String[] args) throws UsageException {
        Parsed parsed = new Parsed();
        List<String> positional = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String argument = args[i];
            Optional<String> inlineValue = Optional.empty();
            int equals = argument.indexOf('=');
            if (argument.startsWith("--") && equals > 0) {
                inlineValue = Optional.of(argument.substring(equals + 1));
                argument = argument.substring(0, equals);
            }
            if (takesValue(argument)) {
                String value = inlineValue.isPresent() ? inlineValue.get() : valueAt(args, ++i, argument);
                applyValueOption(parsed, argument, value);
            } else if (argument.startsWith("-")) {
                applyFlag(parsed, argument);
            } else {
                positional.add(argument);
            }
        }
        if (parsed.help) {
            return new Command.Help();
        }
        if (parsed.listRules) {
            return new Command.ListRules();
        }
        if (positional.size() != 1) {
            throw new UsageException("exactly one <project-dir> is required");
        }
        return new Command.Migrate(new Settings(
                Path.of(positional.get(0)).toAbsolutePath().normalize(),
                parsed.dryRun,
                parsed.format,
                parsed.mavenVersion,
                parsed.javaVersion,
                parsed.keepSourceTarget,
                parsed.minimalPluginUpgrades,
                parsed.disabled));
    }

    /** Mutable state while parsing. */
    private static final class Parsed {
        private boolean help;
        private boolean listRules;
        private boolean dryRun;
        private boolean keepSourceTarget;
        private boolean minimalPluginUpgrades;
        private OutputFormat format = OutputFormat.TEXT;
        private String mavenVersion = Settings.DEFAULT_MAVEN_VERSION;
        private int javaVersion = Settings.DEFAULT_JAVA_VERSION;
        private final Set<String> disabled = new LinkedHashSet<>();
    }

    private static boolean takesValue(String option) {
        return option.equals("--format")
                || option.equals("--maven-version")
                || option.equals("--java-version")
                || option.equals("--disable");
    }

    private void applyValueOption(Parsed parsed, String option, String value) throws UsageException {
        switch (option) {
            case "--format" -> parsed.format = parseFormat(value);
            case "--maven-version" -> parsed.mavenVersion = parseMavenVersion(value);
            case "--java-version" -> parsed.javaVersion = parseJavaVersion(value);
            default -> {
                for (String id : value.split(",", -1)) {
                    parsed.disabled.add(disableableRule(id.trim()).id());
                }
            }
        }
    }

    private void applyFlag(Parsed parsed, String flag) throws UsageException {
        switch (flag) {
            case "--dry-run" -> parsed.dryRun = true;
            case "--help", "-h" -> parsed.help = true;
            case "--list-rules" -> parsed.listRules = true;
            case "--keep-source-target" -> parsed.keepSourceTarget = true;
            case "--minimal-plugin-upgrades" -> parsed.minimalPluginUpgrades = true;
            default -> parsed.disabled.add(ruleWithFlag(flag).id());
        }
    }

    private RuleInfo ruleWithFlag(String flag) throws UsageException {
        for (Rule rule : rules) {
            if (rule.info().optOutFlag().map(flag::equals).orElse(false)) {
                return rule.info();
            }
        }
        throw new UsageException("unknown option " + flag);
    }

    private RuleInfo disableableRule(String id) throws UsageException {
        for (Rule rule : rules) {
            if (rule.info().id().equals(id)) {
                if (rule.info().kind() == RuleKind.REQUIRED) {
                    throw new UsageException("rule '" + id + "' is required for Maven 4 and cannot be disabled");
                }
                return rule.info();
            }
        }
        throw new UsageException("unknown rule id '" + id + "' (see --list-rules)");
    }

    private static OutputFormat parseFormat(String value) throws UsageException {
        return switch (value) {
            case "text" -> OutputFormat.TEXT;
            case "json" -> OutputFormat.JSON;
            default -> throw new UsageException("--format must be 'text' or 'json'");
        };
    }

    private static String parseMavenVersion(String value) throws UsageException {
        if (!value.matches("4\\.[0-9].*")) {
            throw new UsageException("--maven-version must be a Maven 4.x version, got " + value);
        }
        return value;
    }

    private static int parseJavaVersion(String value) throws UsageException {
        int version;
        try {
            version = Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new UsageException("--java-version must be a number, got " + value);
        }
        if (version < 8 || version > 99) {
            throw new UsageException("--java-version must be between 8 and 99");
        }
        return version;
    }

    private static String valueAt(String[] args, int index, String option) throws UsageException {
        if (index >= args.length) {
            throw new UsageException(option + " requires a value");
        }
        return args[index];
    }
}
