package maven4migrate.rules;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import maven4migrate.engine.Rule;
import maven4migrate.engine.RuleInfo;
import maven4migrate.engine.RulePlan;
import maven4migrate.project.ProjectPaths;
import maven4migrate.project.ProjectSnapshot;
import maven4migrate.settings.Settings;

/**
 * Reports settings files inside the project (e.g. {@code .mvn/settings.xml}, CI settings) that contain Maven 3
 * encrypted passwords.
 *
 * <p>Why: Maven 4 has a new password encryption ({@code mvnenc}, {@code settings-security4.xml}); old values are
 * only readable through a legacy compatibility dispatcher (S7). Re-encryption needs the user's secrets, so this is
 * report only. Scans {@code *settings*.xml} up to 6 levels deep, skipping build and VCS directories.
 */
public final class EncryptedPasswordsCheck implements Rule {

    private static final Pattern ENCRYPTED = Pattern.compile("<(password|passphrase)>\\s*\\{[A-Za-z0-9+/=]{8,}}\\s*</");
    private static final Set<String> SKIPPED_DIRECTORIES = Set.of(".git", "target", "node_modules", ".idea", ".svn");

    private static final RuleInfo INFO = RuleInfo.optional(
            "check-encrypted-passwords",
            "Report Maven 3 encrypted passwords in settings files of the project",
            "Maven 4 has a new password encryption (mvnenc, settings-security4.xml)",
            "S7");

    @Override
    public RuleInfo info() {
        return INFO;
    }

    @Override
    public RulePlan detect(ProjectSnapshot project, Settings settings) {
        RulePlan.Builder plan = RulePlan.builder(INFO.id());
        for (Path file : project.files().walk(Path.of(""), 6)) {
            if (!isSettingsFile(file)) {
                continue;
            }
            Optional<String> text = readUtf8(project, file);
            if (text.isEmpty()) {
                plan.info(".", "could not scan for settings files: cannot read " + ProjectPaths.display(file));
                break;
            }
            if (ENCRYPTED.matcher(text.get()).find()) {
                plan.warning(
                        ProjectPaths.display(file),
                        "contains Maven 3 encrypted passwords; Maven 4 uses new"
                                + " encryption (settings-security4.xml) - re-encrypt them with `mvnenc`");
            }
        }
        return plan.build();
    }

    private static boolean isSettingsFile(Path file) {
        for (Path part : file) {
            if (SKIPPED_DIRECTORIES.contains(part.toString())) {
                return false;
            }
        }
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".xml") && name.contains("settings");
    }

    private static Optional<String> readUtf8(ProjectSnapshot project, Path file) {
        return project.files().read(file).flatMap(bytes -> {
            try {
                return Optional.of(StandardCharsets.UTF_8
                        .newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(bytes))
                        .toString());
            } catch (CharacterCodingException e) {
                return Optional.empty();
            }
        });
    }
}
