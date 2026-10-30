package maven4migrate.util;

/**
 * A problem that aborts the whole migration before anything is written (unreadable or malformed POM, a rule
 * producing invalid XML, a write that would leave the project directory). The message is shown to the user as is.
 */
public final class MigrationException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** Creates an exception with a user-facing message. */
    public MigrationException(String message) {
        super(message);
    }

    /** Creates an exception with a user-facing message and the underlying cause. */
    public MigrationException(String message, Throwable cause) {
        super(message, cause);
    }
}
