package agents;

import llm.LlmClient;
import state.ClauseState;
import state.ClauseState.ClauseAnalysis;
import state.ClauseState.ClauseItem;
import state.ClauseState.CriticNote;
import state.ClauseState.Rating;
import state.Json;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Analyst agent: explains a single clause in simple student-friendly English,
 * assigns a SAFE / CHECK / RISKY traffic-light rating, highlights general India context,
 * and suggests practical questions to ask before signing.
 */
public final class AnalystAgent {

    private static final String SYSTEM_PROMPT = """
        You are the Analyst agent in ClauseClear, helping first-year students in India
        understand internship offer letters, hostel agreements, and college forms.
        Explain each clause in simple, everyday English — zero scary legalese.
        Rating rubric (strict):
        - "SAFE": Standard, fair, balanced, no surprise penalty or broad rights grab.
        - "CHECK": Ambiguous, missing key details (dates, amounts, refund terms, scope), or needs clarification.
        - "RISKY": One-sided or harmful term (exit penalty/bond larger than stipend, non-compete/ban on future work,
          broad ownership of personal/side projects, unpaid unilateral termination, unlimited liability, etc.).
        Legal-accuracy rules:
        - This is general educational guidance, NOT formal legal advice.
        - Never invent fake case names, section numbers, URLs, or exact court holdings.
        - Only mention well-known Indian principles cautiously (e.g., restraint of trade under Contract Act concepts)
          and list specific points under "verifyWithIrys" so the user can check exact statutes/cases in Irys.
        - When critic feedback is provided, directly fix every flagged issue.
        Respond ONLY with valid JSON matching this exact schema:
        {
          "rating": "SAFE" | "CHECK" | "RISKY",
          "plainExplanation": "2-3 simple sentences explaining what this clause means in practice",
          "whyItMatters": "1-2 sentences on the real-world student impact",
          "indiaContext": "Short general India context with caveats, or 'No special legal red flags noted; verify locally if unsure.'",
          "questionsToAsk": ["Polite, specific question to ask HR/warden/college before signing"],
          "verifyWithIrys": ["Exact legal question or Indian statute/case point to double-check in Irys"],
          "confidence": "low" | "medium" | "high"
        }
        Do not include markdown fences or extra prose.
        """;

    private final LlmClient llm;
    private final AgentLogger logger;

    public AnalystAgent(LlmClient llm, AgentLogger logger) {
        this.llm = llm;
        this.logger = logger;
    }

    public ClauseAnalysis analyze(
        ClauseState state,
        ClauseItem clause,
        int round,
        ClauseAnalysis previousAnalysis,
        CriticNote previousCritique
    ) {
        if (round > 1 && previousCritique != null) {
            logger.analyst("Revising clause " + clause.id() + " (" + clause.heading() + "), round " + round + "...");
        } else {
            logger.analyst("Reviewing clause " + clause.id() + " (" + clause.heading() + "), round " + round + "...");
        }

        String userPrompt = buildPrompt(state, clause, round, previousAnalysis, previousCritique);

        ClauseAnalysis analysis = null;
        RuntimeException lastError = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            String prompt = attempt == 0
                ? userPrompt
                : userPrompt + "\n\nPrevious response was invalid (" + lastError.getMessage()
                  + "). Return valid JSON with rating (SAFE/CHECK/RISKY), plainExplanation, whyItMatters, indiaContext, questionsToAsk, verifyWithIrys, and confidence.";
            String raw = llm.generateJson("Analyst", SYSTEM_PROMPT, prompt);
            try {
                analysis = parseAnalysis(clause.id(), round, raw);
                break;
            } catch (RuntimeException e) {
                lastError = e;
                logger.analyst("Invalid analysis JSON for clause " + clause.id() + " (attempt " + (attempt + 1) + "): " + e.getMessage());
            }
        }
        if (analysis == null) {
            throw new IllegalStateException("Analyst failed on clause " + clause.id(), lastError);
        }

        logger.analyst("Clause " + clause.id() + " -> " + analysis.rating()
            + " (confidence=" + analysis.confidence()
            + ", questions=" + analysis.questionsToAsk().size() + ")");
        return analysis;
    }

    private static String buildPrompt(
        ClauseState state,
        ClauseItem clause,
        int round,
        ClauseAnalysis prev,
        CriticNote prevCritique
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("Document: ").append(state.getDocumentTitle()).append("\n");
        sb.append("Clause ").append(clause.id()).append(": ").append(clause.heading()).append("\n");
        sb.append("Verbatim excerpt:\n\"").append(clause.excerpt()).append("\"\n");
        sb.append("Round: ").append(round).append(" of ").append(ClauseState.MAX_ROUNDS).append("\n");

        if (prev != null) {
            sb.append("\nPrevious rating: ").append(prev.rating()).append("\n");
            sb.append("Previous explanation: ").append(prev.plainExplanation()).append("\n");
        }
        if (prevCritique != null && prevCritique.needsRevision()) {
            sb.append("\nCritic feedback to fix:\n");
            sb.append("Rationale: ").append(prevCritique.rationale()).append("\n");
            for (String issue : prevCritique.flaggedIssues()) {
                sb.append("- Flagged issue: ").append(issue).append("\n");
            }
            for (String q : prevCritique.followUpQuestions()) {
                sb.append("- Follow-up: ").append(q).append("\n");
            }
        }
        return sb.toString();
    }

    static ClauseAnalysis parseAnalysis(int clauseId, int round, String rawJson) {
        Map<String, Object> root = JsonOutput.parseObject(rawJson);
        String rawRating = Json.asString(root, "rating", "").trim().toUpperCase();
        if (!rawRating.equals("SAFE") && !rawRating.equals("CHECK") && !rawRating.equals("RISKY")) {
            throw new IllegalArgumentException("Invalid rating: " + rawRating);
        }
        String plain = Json.asString(root, "plainExplanation", "").trim();
        if (plain.isEmpty()) {
            throw new IllegalArgumentException("plainExplanation cannot be empty");
        }
        String why = Json.asString(root, "whyItMatters", "").trim();
        if (why.isEmpty()) {
            why = "Affects your obligations or flexibility under this agreement.";
        }
        String india = Json.asString(root, "indiaContext", "").trim();
        if (india.isEmpty()) {
            india = "Educational note only — verify applicable Indian rules with Irys or a qualified advisor.";
        }
        List<String> questions = cleanList(Json.asStringList(root.get("questionsToAsk")));
        if (questions.isEmpty() && Rating.fromString(rawRating) != Rating.SAFE) {
            questions = List.of("Can you clarify or soften the exact scope and numbers in this clause in writing?");
        }
        List<String> verify = cleanList(Json.asStringList(root.get("verifyWithIrys")));
        String conf = Json.asString(root, "confidence", "medium").trim().toLowerCase();
        if (!conf.equals("low") && !conf.equals("medium") && !conf.equals("high")) {
            conf = "medium";
        }
        return new ClauseAnalysis(
            clauseId, round, rawRating, plain, why, india, questions, verify, conf, Instant.now().toString()
        );
    }

    private static List<String> cleanList(List<String> raw) {
        List<String> out = new ArrayList<>();
        for (String s : raw) {
            if (s != null && !s.trim().isEmpty()) {
                out.add(s.trim());
            }
        }
        return out;
    }
}
