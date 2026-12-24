package llm;

/**
 * Typed exception raised by LLM clients, carrying HTTP status and retryability metadata.
 */
public class LlmException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final int statusCode;
    private final boolean retryable;

    public LlmException(String message) {
        this(message, -1, false, null);
    }

    public LlmException(String message, int statusCode, boolean retryable) {
        this(message, statusCode, retryable, null);
    }

    public LlmException(String message, int statusCode, boolean retryable, Throwable cause) {
        super(message, cause);
        this.statusCode = statusCode;
        this.retryable = retryable;
    }

    public int getStatusCode() {
        return statusCode;
    }

    public boolean isRetryable() {
        return retryable;
    }
}
