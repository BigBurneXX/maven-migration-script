package maven4migrate.cli;

/** A problem with the command line; the message is shown together with the usage text. */
public final class UsageException extends Exception {

    private static final long serialVersionUID = 1L;

    /** Creates an exception with a user-facing message. */
    public UsageException(String message) {
        super(message);
    }
}
