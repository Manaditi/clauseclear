package agents;

import llm.LlmClient;
import state.ClauseState;
import state.ClauseState.ClauseItem;
import state.ClauseState.ClauseStatus;
import state.ClauseState.Status;
import state.Json;
import state.StateStore;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Orchestrator agent: segments a student offer letter, hostel agreement, or college form
 * into distinct, reviewable clauses (1 to 8) while preserving exact excerpts.
 */
public final class OrchestratorAgent {

    public static final int MAX_CLAUSES = 8;

    private static final String SYSTEM_PROMPT = """
        You are the Orchestrator agent in ClauseClear, a student document checker.
        Split the pasted document into 1 to 8 distinct, logical clauses or sections so a
        first-year college student can review every important term (e.g., stipend/pay,
        exit penalty or bond, non-compete/exclusivity, IP and personal projects,
        working hours, termination, confidentiality, hostel rules/fees).
        Group minor boilerplate together only if needed to stay within 8 clauses.
        Copy the relevant verbatim text into "excerpt" (keep exact numbers, amounts, durations).
        Respond ONLY with valid JSON matching this exact schema:
        {
          "clauses": [
            {
              "heading": "Short clause label (2-6 words)",
              "excerpt": "Verbatim quote of this clause from the document"
            }
          ]
        }
        Do not include markdown fences or extra prose.
        """;

    private final LlmClient llm;
    private final AgentLogger logger;
    private final StateStore store;

    public OrchestratorAgent(LlmClient llm, AgentLogger logger, StateStore store) {
        this.llm = llm;
        this.logger = logger;
        this.store = store;
    }

    public List<ClauseItem> splitClauses(ClauseState state) throws IOException {
        if (!state.getClauses().isEmpty()) {
            logger.orchestrator("Reusing " + state.getClauses().size() + " extracted clause(s) from state.json.");
            return state.getClauses();
        }

        state.setStatus(Status.SPLITTING);
        logger.orchestrator("Extracting clauses from \"" + state.getDocumentTitle() + "\"...");
        store.save(state);

        String userPrompt = "Document title: " + state.getDocumentTitle()
            + "\n\nDocument text:\n" + state.getDocumentText();

        List<ClauseItem> clauses = null;
        RuntimeException lastError = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            String prompt = attempt == 0
                ? userPrompt
                : userPrompt + "\n\nPrevious response was invalid (" + lastError.getMessage()
                  + "). Return valid JSON with a non-empty clauses array (heading and excerpt).";
            String raw = llm.generateJson("Orchestrator", SYSTEM_PROMPT, prompt);
            try {
                clauses = parseClauses(raw);
                break;
            } catch (RuntimeException e) {
                lastError = e;
                logger.orchestrator("Invalid clause split on attempt " + (attempt + 1) + ": " + e.getMessage());
            }
        }
        if (clauses == null) {
            throw new IllegalStateException("Orchestrator failed to extract clauses", lastError);
        }

        List<ClauseItem> attached = attachSpans(clauses, state.getDocumentText());
        state.setClauses(attached);
        for (ClauseItem c : attached) {
            logger.orchestrator("Clause " + c.id() + ": " + c.heading() + " (" + c.spanLabel() + ")");
        }
        store.save(state);
        return attached;
    }

    static List<ClauseItem> attachSpans(List<ClauseItem> clauses, String documentText) {
        if (documentText == null || documentText.isEmpty()) {
            return clauses;
        }
        List<ClauseItem> out = new ArrayList<>(clauses.size());
        int cursor = 0;
        for (ClauseItem c : clauses) {
            String excerpt = c.excerpt();
            int start = documentText.indexOf(excerpt, cursor);
            if (start < 0) {
                start = documentText.indexOf(excerpt);
            }
            if (start < 0 && excerpt.length() >= 24) {
                // Anchor on first 24 characters if trailing whitespace/punctuation differed slightly
                String prefix = excerpt.substring(0, 24);
                int prefixStart = documentText.indexOf(prefix, cursor);
                if (prefixStart < 0) {
                    prefixStart = documentText.indexOf(prefix);
                }
                if (prefixStart >= 0) {
                    int end = Math.min(documentText.length(), prefixStart + excerpt.length());
                    out.add(c.withSpan(prefixStart, end));
                    cursor = Math.max(cursor, prefixStart);
                    continue;
                }
            }
            if (start >= 0) {
                int end = start + excerpt.length();
                out.add(c.withSpan(start, end));
                cursor = Math.max(cursor, start);
            } else {
                out.add(c);
            }
        }
        return out;
    }

    static List<ClauseItem> parseClauses(String rawJson) {
        Map<String, Object> root = JsonOutput.parseObject(rawJson);
        List<Object> items = Json.asArray(root, "clauses");
        if (items.isEmpty()) {
            throw new IllegalArgumentException("Expected at least 1 clause");
        }
        List<ClauseItem> out = new ArrayList<>();
        int nextId = 1;
        for (Object item : items) {
            if (out.size() >= MAX_CLAUSES) {
                break;
            }
            if (!(item instanceof Map<?, ?> rawMap)) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> map = (Map<String, Object>) rawMap;
            String heading = Json.asString(map, "heading", "").trim();
            String excerpt = Json.asString(map, "excerpt", "").trim();
            if (heading.isEmpty() || excerpt.isEmpty()) {
                continue;
            }
            out.add(new ClauseItem(nextId++, heading, excerpt, ClauseStatus.PENDING.name()));
        }
        if (out.isEmpty()) {
            throw new IllegalArgumentException("No valid clauses with heading and excerpt found");
        }
        return out;
    }
}
