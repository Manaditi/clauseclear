package llm;

import agents.AgentLogger;
import state.ClauseState;
import state.ClauseState.CacheEntry;
import state.Json;
import state.StateStore;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Pure JDK HttpClient wrapper for Google Gemini generateContent API.
 * Reads GEMINI_API_KEY from environment, retries transient 429/5xx errors with backoff
 * and Retry-After handling, strips thinking parts, and caches responses in state.json.
 */
public final class GeminiClient implements LlmClient {

    public static final String DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com";
    public static final String DEFAULT_MODEL = "gemini-3.8-flash";
    private static final int DEFAULT_MAX_RETRIES = 4;
    private static final long DEFAULT_INITIAL_BACKOFF_MS = 1_500L;
    private static final long MAX_BACKOFF_MS = 30_000L;

    @FunctionalInterface
    public interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private final HttpClient httpClient;
    private final String apiKey;
    private final String baseUrl;
    private final String model;
    private final ClauseState state;
    private final StateStore store;
    private final AgentLogger logger;
    private final int maxRetries;
    private final long initialBackoffMs;
    private final Sleeper sleeper;

    public GeminiClient(ClauseState state, StateStore store, AgentLogger logger) {
        this(
            readRequiredEnv("GEMINI_API_KEY"),
            resolveModel(),
            DEFAULT_BASE_URL,
            state,
            store,
            logger,
            DEFAULT_MAX_RETRIES,
            DEFAULT_INITIAL_BACKOFF_MS,
            Thread::sleep
        );
    }

    public GeminiClient(
        String apiKey,
        String model,
        String baseUrl,
        ClauseState state,
        StateStore store,
        AgentLogger logger,
        int maxRetries,
        long initialBackoffMs,
        Sleeper sleeper
    ) {
        if (apiKey == null || apiKey.isBlank()) {
            throw new LlmException(
                "GEMINI_API_KEY is not set. Get a free key from Google AI Studio and set GEMINI_API_KEY."
            );
        }
        this.apiKey = apiKey.trim();
        this.model = (model == null || model.isBlank()) ? DEFAULT_MODEL : model.trim();
        this.baseUrl = stripTrailingSlash((baseUrl == null || baseUrl.isBlank()) ? DEFAULT_BASE_URL : baseUrl.trim());
        this.state = state;
        this.store = store;
        this.logger = logger;
        this.maxRetries = Math.max(0, maxRetries);
        this.initialBackoffMs = Math.max(0L, initialBackoffMs);
        this.sleeper = sleeper == null ? Thread::sleep : sleeper;
        this.httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();
    }

    public static String resolveModel() {
        String env = System.getenv("GEMINI_MODEL");
        return (env == null || env.isBlank()) ? DEFAULT_MODEL : env.trim();
    }

    /**
     * Optional tiered model routing inspired by stateful-swarm best practices:
     * - GEMINI_WORKER_MODEL for Orchestrator & Analyst (fast/low-cost extraction)
     * - GEMINI_REVIEWER_MODEL for Critic & Synthesizer (stronger skeptical review)
     * Falls back to GEMINI_MODEL or DEFAULT_MODEL when unset.
     */
    public String resolveModelForRole(String role) {
        if ("Critic".equalsIgnoreCase(role) || "Synthesizer".equalsIgnoreCase(role)) {
            String reviewer = System.getenv("GEMINI_REVIEWER_MODEL");
            if (reviewer != null && !reviewer.isBlank()) {
                return reviewer.trim();
            }
        } else {
            String worker = System.getenv("GEMINI_WORKER_MODEL");
            if (worker != null && !worker.isBlank()) {
                return worker.trim();
            }
        }
        return model;
    }

    private static String readRequiredEnv(String name) {
        String val = System.getenv(name);
        if (val == null || val.isBlank()) {
            throw new LlmException(
                name + " environment variable is missing. Get a free key from Google AI Studio and set " + name + "."
            );
        }
        return val;
    }

    @Override
    public String modelName() {
        return model;
    }

    @Override
    public String generate(String role, String systemPrompt, String userPrompt, boolean jsonMode) {
        String roleModel = resolveModelForRole(role);
        String cacheKey = buildCacheKey(roleModel, jsonMode, role, systemPrompt, userPrompt);
        CacheEntry cached = state.getCachedResponse(cacheKey);
        if (cached != null) {
            if (logger != null) {
                logger.log(role, "Cache hit in state.json (key=" + cacheKey.substring(0, 8) + ")");
            }
            return cached.response();
        }

        String requestBody = buildRequestBody(systemPrompt, userPrompt, jsonMode);
        URI endpoint = URI.create(baseUrl + "/v1beta/models/" + roleModel + ":generateContent");

        LlmException lastError = null;
        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            try {
                HttpRequest request = HttpRequest.newBuilder(endpoint)
                    .timeout(Duration.ofSeconds(90))
                    .header("Content-Type", "application/json")
                    .header("x-goog-api-key", apiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8))
                    .build();

                HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                int status = response.statusCode();
                if (status >= 200 && status < 300) {
                    String text = extractText(response.body());
                    state.putCachedResponse(cacheKey, new CacheEntry(roleModel, role, text, Instant.now().toString()));
                    persistState();
                    return text;
                }

                boolean retryable = isRetryableStatus(status);
                lastError = new LlmException(
                    "Gemini API HTTP " + status + " for " + role + ": " + summarizeApiError(response.body()),
                    status,
                    retryable
                );
                if (!retryable || attempt == maxRetries) {
                    throw lastError;
                }

                long delayMs = computeBackoffMs(attempt, response.headers().firstValue("Retry-After"));
                if (logger != null) {
                    logger.log(role, "HTTP " + status + " rate limit / transient error. Retrying in " + delayMs + " ms (attempt " + (attempt + 1) + "/" + maxRetries + ")...");
                }
                sleepQuietly(delayMs);
            } catch (LlmException e) {
                if (!e.isRetryable() || attempt == maxRetries) {
                    throw e;
                }
                lastError = e;
            } catch (IOException e) {
                lastError = new LlmException("Network error calling Gemini API: " + e.getMessage(), -1, true, e);
                if (attempt == maxRetries) {
                    throw lastError;
                }
                long delayMs = computeBackoffMs(attempt, Optional.empty());
                if (logger != null) {
                    logger.log(role, "Network error (" + e.getMessage() + "). Retrying in " + delayMs + " ms...");
                }
                sleepQuietly(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new LlmException("Interrupted while waiting for Gemini API response", -1, false, e);
            }
        }

        throw lastError != null ? lastError : new LlmException("Gemini request failed after retries");
    }

    private void persistState() {
        if (store == null) {
            return;
        }
        try {
            store.save(state);
        } catch (IOException e) {
            throw new LlmException("Failed to persist cached LLM response: " + e.getMessage(), -1, false, e);
        }
    }

    private void sleepQuietly(long delayMs) {
        if (delayMs <= 0) {
            return;
        }
        try {
            sleeper.sleep(delayMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException("Interrupted during retry backoff", -1, false, e);
        }
    }

    long computeBackoffMs(int attempt, Optional<String> retryAfterHeader) {
        if (retryAfterHeader.isPresent()) {
            try {
                long seconds = Long.parseLong(retryAfterHeader.get().trim());
                if (seconds >= 0) {
                    return Math.min(seconds * 1_000L, MAX_BACKOFF_MS);
                }
            } catch (NumberFormatException ignored) {
                // Fall back to exponential backoff
            }
        }
        if (initialBackoffMs == 0L) {
            return 0L;
        }
        long exp = initialBackoffMs * (1L << Math.min(attempt, 10));
        long capped = Math.min(exp, MAX_BACKOFF_MS);
        long jitterBound = Math.max(1L, capped / 4);
        long jitter = ThreadLocalRandom.current().nextLong(0, jitterBound);
        return Math.min(capped + jitter, MAX_BACKOFF_MS);
    }

    static boolean isRetryableStatus(int status) {
        return status == 429 || status == 500 || status == 502 || status == 503 || status == 504;
    }

    static String buildRequestBody(String systemPrompt, String userPrompt, boolean jsonMode) {
        Map<String, Object> body = Json.object();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            Map<String, Object> sys = Json.object();
            Map<String, Object> part = Json.object();
            part.put("text", systemPrompt);
            sys.put("parts", List.of(part));
            body.put("systemInstruction", sys);
        }
        Map<String, Object> userPart = Json.object();
        userPart.put("text", userPrompt == null ? "" : userPrompt);
        Map<String, Object> userContent = Json.object();
        userContent.put("role", "user");
        userContent.put("parts", List.of(userPart));
        body.put("contents", List.of(userContent));

        Map<String, Object> config = Json.object();
        config.put("temperature", jsonMode ? 0.15 : 0.3);
        if (jsonMode) {
            config.put("responseMimeType", "application/json");
        }
        body.put("generationConfig", config);
        return Json.stringifyCompact(body);
    }

    @SuppressWarnings("unchecked")
    static String extractText(String responseJson) {
        Map<String, Object> root = Json.parseObject(responseJson);
        List<Object> candidates = Json.asArray(root, "candidates");
        if (candidates.isEmpty()) {
            Map<String, Object> feedback = Json.asObject(root, "promptFeedback");
            String reason = feedback != null ? Json.asString(feedback, "blockReason", "no candidates returned") : "no candidates returned";
            throw new LlmException("Gemini response contained no candidates (" + reason + ")");
        }
        Map<String, Object> first = (Map<String, Object>) candidates.get(0);
        Map<String, Object> content = Json.asObject(first, "content");
        if (content == null) {
            throw new LlmException("Gemini candidate had no content (finishReason=" + Json.asString(first, "finishReason", "unknown") + ")");
        }
        StringBuilder sb = new StringBuilder();
        for (Object p : Json.asArray(content, "parts")) {
            if (p instanceof Map<?, ?> partMapRaw) {
                Map<String, Object> partMap = (Map<String, Object>) partMapRaw;
                if (Json.asBoolean(partMap, "thought", false)) {
                    continue;
                }
                String text = Json.asString(partMap, "text", null);
                if (text != null) {
                    sb.append(text);
                }
            }
        }
        String result = sb.toString().trim();
        if (result.isEmpty()) {
            throw new LlmException("Gemini response text was empty");
        }
        return result;
    }

    private static String summarizeApiError(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return "(empty body)";
        }
        try {
            Map<String, Object> err = Json.asObject(Json.parseObject(responseBody), "error");
            if (err != null) {
                String status = Json.asString(err, "status", "");
                String message = Json.asString(err, "message", responseBody);
                return status.isEmpty() ? message : status + " - " + message;
            }
        } catch (RuntimeException ignored) {
            // Non-JSON error body
        }
        return responseBody.length() > 300 ? responseBody.substring(0, 300) + "..." : responseBody;
    }

    public static String buildCacheKey(String model, boolean jsonMode, String role, String systemPrompt, String userPrompt) {
        String material = model + "\n" + jsonMode + "\n" + role + "\n"
            + (systemPrompt == null ? "" : systemPrompt) + "\n"
            + (userPrompt == null ? "" : userPrompt);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(material.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
