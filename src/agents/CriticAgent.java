package agents;

import llm.LlmClient;
import state.ClauseState;
import state.ClauseState.ClauseAnalysis;
import state.ClauseState.ClauseItem;
import state.ClauseState.CriticNote;
import state.Json;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Critic agent: audits the Analyst's Safe/Check/Risky classification and explanation
 * to catch missed traps, exaggerated fears, jargon, or unverified legal claims.
 */
public final class CriticAgent {

    private static final String SYSTEM_PROMPT = """
        You are the Critic agent in ClauseClear, a strict reviewer protecting students.
        Audit the Analyst's rating and plain-English explanation against the verbatim clause excerpt.
        Check for:
        1. Missed traps (e.g., rated SAFE despite exit penalty, broad IP ownership, non-compete, or unilateral unpaid termination).
        2. Over-alarmism (e.g., rated RISKY when the clause is actually standard and fair).
        3. Unverified legal assertions (exact fake case citations, guaranteed legal outcomes without caveat).
        4. Unclear language or missing practical questions a student can actually ask HR/college/warden.
        Return verdict "PASS" only if the rating, explanation, legal caveats, and questions are solid.
        Otherwise return "NEEDS_REVISION" with concrete flaggedIssues and followUpQuestions.
        Respond ONLY with valid JSON matching this exact schema:
        {
          "verdict": "PASS" | "NEEDS_REVISION",
          "flaggedIssues": ["Specific flaw in the analysis..."],
          "followUpQuestions": ["What Analyst must clarify or re-evaluate..."],
          "rationale": "Brief 1-3 sentence justification"
        }
        Do not include markdown fences or extra prose.
        """;

    private final LlmClient llm;
    private final AgentLogger logger;

    public CriticAgent(LlmClient llm, AgentLogger logger) {
        this.llm = llm;
        this.logger = logger;
    }

    public CriticNote review(ClauseState state, ClauseItem clause, int round, ClauseAnalysis analysis) {
        logger.critic("Auditing clause " + clause.id() + " (" + analysis.rating() + "), round " + round + "...");

        String userPrompt = buildPrompt(clause, round, analysis);

        CriticNote note = null;
        RuntimeException lastError = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            String prompt = attempt == 0
                ? userPrompt
                : userPrompt + "\n\nPrevious response was invalid (" + lastError.getMessage()
                  + "). Return valid JSON with verdict (PASS or NEEDS_REVISION), flaggedIssues, followUpQuestions, and rationale.";
            String raw = llm.generateJson("Critic", SYSTEM_PROMPT, prompt);
            try {
                note = parseNote(clause.id(), round, raw);
                break;
            } catch (RuntimeException e) {
                lastError = e;
                logger.critic("Invalid critic JSON for clause " + clause.id() + " (attempt " + (attempt + 1) + "): " + e.getMessage());
            }
        }
        if (note == null) {
            throw new IllegalStateException("Critic failed on clause " + clause.id(), lastError);
        }

        if (note.needsRevision()) {
            logger.critic("Clause " + clause.id() + " -> NEEDS_REVISION (" + note.flaggedIssues().size() + " issue(s))");
        } else {
            logger.critic("Clause " + clause.id() + " -> PASS");
        }
        return note;
    }

    private static String buildPrompt(ClauseItem clause, int round, ClauseAnalysis analysis) {
        StringBuilder sb = new StringBuilder();
        sb.append("Clause ").append(clause.id()).append(": ").append(clause.heading()).append("\n");
        sb.append("Round: ").append(round).append(" of ").append(ClauseState.MAX_ROUNDS).append("\n");
        sb.append("Verbatim excerpt:\n\"").append(clause.excerpt()).append("\"\n\n");
        sb.append("Analyst rating: ").append(analysis.rating()).append(" (confidence=").append(analysis.confidence()).append(")\n");
        sb.append("Plain explanation: ").append(analysis.plainExplanation()).append("\n");
        sb.append("Why it matters: ").append(analysis.whyItMatters()).append("\n");
        sb.append("India context: ").append(analysis.indiaContext()).append("\n");
        sb.append("Questions to ask:\n");
        for (String q : analysis.questionsToAsk()) {
            sb.append("- ").append(q).append("\n");
        }
        sb.append("Items to verify with Irys:\n");
        for (String v : analysis.verifyWithIrys()) {
            sb.append("- ").append(v).append("\n");
        }
        if (round == ClauseState.MAX_ROUNDS) {
            sb.append("\nNote: This is the final round. Still flag any unresolved uncertainty honestly.\n");
        }
        return sb.toString();
    }

    static CriticNote parseNote(int clauseId, int round, String rawJson) {
        Map<String, Object> root = JsonOutput.parseObject(rawJson);
        String rawVerdict = Json.asString(root, "verdict", "").trim().toUpperCase();
        String verdict;
        if ("PASS".equals(rawVerdict) || "APPROVED".equals(rawVerdict)) {
            verdict = "PASS";
        } else if ("NEEDS_REVISION".equals(rawVerdict) || "REVISE".equals(rawVerdict) || "FAIL".equals(rawVerdict)) {
            verdict = "NEEDS_REVISION";
        } else {
            throw new IllegalArgumentException("Invalid verdict: " + rawVerdict);
        }
        List<String> issues = new ArrayList<>();
        for (String i : Json.asStringList(root.get("flaggedIssues"))) {
            if (i != null && !i.trim().isEmpty()) {
                issues.add(i.trim());
            }
        }
        List<String> followUps = new ArrayList<>();
        for (String q : Json.asStringList(root.get("followUpQuestions"))) {
            if (q != null && !q.trim().isEmpty()) {
                followUps.add(q.trim());
            }
        }
        String rationale = Json.asString(root, "rationale", "").trim();
        if (rationale.isEmpty()) {
            rationale = "PASS".equals(verdict)
                ? "Rating and plain-English explanation match the clause text."
                : "Analysis requires adjustment or stronger caveats.";
        }
        return new CriticNote(clauseId, round, verdict, issues, followUps, rationale, Instant.now().toString());
    }
}
