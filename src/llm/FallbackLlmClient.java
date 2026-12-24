package llm;

import agents.AgentLogger;
import state.ClauseState;
import state.StateStore;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Resilient LlmClient that uses Google Gemini when GEMINI_API_KEY is configured,
 * and seamlessly falls back to RuleBasedClient ("Offline rule-based mode") if the key
 * is missing or Gemini returns an error — logging technical details server-side only.
 */
public final class FallbackLlmClient implements LlmClient {

    public static final String MODE_GEMINI = "GEMINI";
    public static final String MODE_OFFLINE = "OFFLINE_RULE_BASED";

    private final LlmClient primary;
    private final RuleBasedClient fallback;
    private final ClauseState state;
    private final AgentLogger logger;
    private final AtomicBoolean usingFallback;

    public FallbackLlmClient(ClauseState state, StateStore store, AgentLogger logger) {
        this.state = state;
        this.logger = logger;
        this.fallback = new RuleBasedClient();

        String apiKey = System.getenv("GEMINI_API_KEY");
        if (apiKey == null || apiKey.isBlank()) {
            this.primary = null;
            this.usingFallback = new AtomicBoolean(true);
            state.setAnalysisMode(MODE_OFFLINE);
            System.err.println("[Server] GEMINI_API_KEY is not set; using Offline rule-based mode.");
            if (logger != null) {
                logger.system("Running in Offline rule-based mode (local pattern analysis).");
            }
        } else {
            this.primary = new GeminiClient(state, store, logger);
            this.usingFallback = new AtomicBoolean(false);
            state.setAnalysisMode(MODE_GEMINI);
        }
    }

    /**
     * Testing constructor allowing injection of a stub primary client alongside the real rule-based fallback.
     */
    public FallbackLlmClient(LlmClient primary, RuleBasedClient fallback, ClauseState state, AgentLogger logger) {
        this.primary = primary;
        this.fallback = fallback == null ? new RuleBasedClient() : fallback;
        this.state = state;
        this.logger = logger;
        this.usingFallback = new AtomicBoolean(primary == null);
        state.setAnalysisMode(primary == null ? MODE_OFFLINE : MODE_GEMINI);
    }

    public boolean isUsingFallback() {
        return usingFallback.get();
    }

    @Override
    public String modelName() {
        return usingFallback.get() ? fallback.modelName() : primary.modelName();
    }

    @Override
    public String generate(String role, String systemPrompt, String userPrompt, boolean jsonMode) {
        if (usingFallback.get() || primary == null) {
            return fallback.generate(role, systemPrompt, userPrompt, jsonMode);
        }
        try {
            return primary.generate(role, systemPrompt, userPrompt, jsonMode);
        } catch (RuntimeException e) {
            // Log technical details strictly server-side; never expose API-key errors to visitors
            System.err.println("[Server] Gemini call failed for " + role + " (" + e.getMessage() + "); switching to Offline rule-based mode.");
            if (usingFallback.compareAndSet(false, true)) {
                state.setAnalysisMode(MODE_OFFLINE);
                state.setLastError("");
                if (logger != null) {
                    logger.system("Switched to Offline rule-based mode for reliable analysis.");
                }
            }
            return fallback.generate(role, systemPrompt, userPrompt, jsonMode);
        }
    }
}
