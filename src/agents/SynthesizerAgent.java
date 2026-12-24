package agents;

import llm.LlmClient;
import state.ClauseState;
import state.ClauseState.ClauseAnalysis;
import state.ClauseState.ClauseItem;
import state.ClauseState.CriticNote;
import state.ClauseState.Rating;
import state.ClauseState.Status;
import state.StateStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Synthesizer agent: writes a crystal-clear, student-friendly Safe / Check / Risky Markdown report
 * (report.md) with negotiation questions, disclaimers, Irys verification checklist, and deterministic Audit Ledger.
 */
public final class SynthesizerAgent {

    private static final String SYSTEM_PROMPT = """
        You are the Synthesizer agent in ClauseClear, a student document checker.
        Write a clear, calm, plain-English Markdown report summarizing all analyzed clauses.
        Rules:
        - Use ONLY the provided clauses, ratings, explanations, India context notes, and Critic notes.
        - Never invent fake statute sections, case names, or URLs.
        - Include these sections:
          # ClauseClear Report: <Document Title>
          ## Traffic-Light Summary (Safe / Check / Risky counts and 2-sentence takeaway)
          ## Clause-by-Clause Breakdown (for each clause: Rating label, excerpt quote, simple explanation, why it matters, India context note, questions to ask)
          ## Top Questions to Ask Before Signing (prioritized bullet list)
          ## Unresolved Critic Caveats & Verify With Irys
        - Include a clear disclaimer that ClauseClear gives educational guidance, NOT legal advice.
        - Do NOT wrap the whole output in ```markdown fences.
        """;

    private final LlmClient llm;
    private final AgentLogger logger;
    private final StateStore store;

    public SynthesizerAgent(LlmClient llm, AgentLogger logger, StateStore store) {
        this.llm = llm;
        this.logger = logger;
        this.store = store;
    }

    public Path synthesize(ClauseState state, Path reportPath) throws IOException {
        state.setStatus(Status.SYNTHESIZING);
        state.setReportPath(reportPath.toString());
        Map<Rating, Integer> counts = state.countRatings();
        logger.synthesizer(String.format(
            "Building report.md (Safe=%d, Check=%d, Risky=%d)...",
            counts.get(Rating.SAFE), counts.get(Rating.CHECK), counts.get(Rating.RISKY)
        ));
        store.save(state);

        String body = stripOuterFence(llm.generateText("Synthesizer", SYSTEM_PROMPT, buildPrompt(state)).trim());
        String fullReport = body + "\n\n---\n\n" + buildAuditLedger(state, counts, llm.modelName());
        writeAtomic(reportPath, fullReport);

        state.setStatus(Status.COMPLETED);
        state.setLastError("");
        logger.synthesizer("Report saved to " + reportPath.toAbsolutePath().normalize());
        store.save(state);
        return reportPath;
    }

    private static String buildPrompt(ClauseState state) {
        Map<Rating, Integer> counts = state.countRatings();
        StringBuilder sb = new StringBuilder();
        sb.append("Document Title: ").append(state.getDocumentTitle()).append("\n");
        sb.append("Counts: SAFE=").append(counts.get(Rating.SAFE))
            .append(", CHECK=").append(counts.get(Rating.CHECK))
            .append(", RISKY=").append(counts.get(Rating.RISKY)).append("\n");
        sb.append("Rounds completed: ").append(state.getCurrentRound()).append(" of ").append(state.getMaxRounds()).append("\n\n");

        for (ClauseItem c : state.getClauses()) {
            ClauseAnalysis a = state.getLatestAnalysis(c.id());
            CriticNote n = state.getLatestCriticNote(c.id());
            sb.append("### Clause ").append(c.id()).append(": ").append(c.heading()).append("\n");
            sb.append("Excerpt: \"").append(c.excerpt()).append("\"\n");
            if (a != null) {
                sb.append("Rating: ").append(a.rating()).append(" (confidence=").append(a.confidence()).append(")\n");
                sb.append("Plain explanation: ").append(a.plainExplanation()).append("\n");
                sb.append("Why it matters: ").append(a.whyItMatters()).append("\n");
                sb.append("India context: ").append(a.indiaContext()).append("\n");
                if (!a.questionsToAsk().isEmpty()) {
                    sb.append("Questions to ask:\n");
                    for (String q : a.questionsToAsk()) {
                        sb.append("- ").append(q).append("\n");
                    }
                }
                if (!a.verifyWithIrys().isEmpty()) {
                    sb.append("Verify with Irys:\n");
                    for (String v : a.verifyWithIrys()) {
                        sb.append("- ").append(v).append("\n");
                    }
                }
            }
            if (n != null) {
                sb.append("Critic verdict (round ").append(n.round()).append("): ").append(n.verdict())
                    .append(" — ").append(n.rationale()).append("\n");
                for (String issue : n.flaggedIssues()) {
                    sb.append("  - Unresolved flag: ").append(issue).append("\n");
                }
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    private static String buildAuditLedger(ClauseState state, Map<Rating, Integer> counts, String modelName) {
        StringBuilder sb = new StringBuilder();
        sb.append("## ClauseClear Audit Ledger\n\n");
        sb.append("> **Disclaimer:** ClauseClear explains contract text for educational purposes and is **not legal advice**. ")
            .append("Verify India-specific legal rights and exact citations in **Irys** or with a qualified lawyer before signing.\n\n");
        sb.append("- **Generated at:** `").append(Instant.now()).append("`\n");
        String modeLabel = "OFFLINE_RULE_BASED".equalsIgnoreCase(state.getAnalysisMode())
            ? "Offline rule-based mode"
            : "Gemini AI swarm";
        sb.append("- **Analysis mode:** `").append(modeLabel).append("`\n");
        sb.append("- **Model:** `").append(modelName).append("`\n");
        sb.append("- **Summary:** `SAFE: ").append(counts.get(Rating.SAFE))
            .append("` · `CHECK: ").append(counts.get(Rating.CHECK))
            .append("` · `RISKY: ").append(counts.get(Rating.RISKY)).append("`\n");
        sb.append("- **Rounds completed:** ").append(state.getCurrentRound()).append(" / ").append(state.getMaxRounds()).append("\n");
        sb.append("- **Convergence reason:** `")
            .append(state.getConvergenceReason().isBlank() ? "UNKNOWN" : state.getConvergenceReason())
            .append("`\n");
        Map<String, Integer> sigCounts = state.countSignals();
        sb.append("- **Blackboard signals:** `OPEN: ").append(sigCounts.getOrDefault("OPEN", 0))
            .append("` · `ADDRESSED: ").append(sigCounts.getOrDefault("ADDRESSED", 0))
            .append("` · `DISCLOSED: ").append(sigCounts.getOrDefault("DISCLOSED", 0)).append("`\n");
        sb.append("- **Cached LLM calls in `state.json`:** ").append(state.getCacheSize()).append("\n\n");

        sb.append("| # | Clause | Source Span | Rating | Confidence | Critic Verdict |\n");
        sb.append("|---|--------|-------------|--------|------------|----------------|\n");
        Set<String> irysItems = new LinkedHashSet<>();
        for (ClauseItem c : state.getClauses()) {
            ClauseAnalysis a = state.getLatestAnalysis(c.id());
            CriticNote n = state.getLatestCriticNote(c.id());
            sb.append("| ").append(c.id())
                .append(" | ").append(escapePipe(c.heading()))
                .append(" | `").append(c.spanLabel()).append("`")
                .append(" | `").append(a != null ? a.rating() : "n/a").append("`")
                .append(" | ").append(a != null ? a.confidence() : "n/a")
                .append(" | ").append(n != null ? n.verdict() : "n/a")
                .append(" |\n");
            if (a != null) {
                irysItems.addAll(a.verifyWithIrys());
            }
        }
        if (!state.getSignals().isEmpty()) {
            sb.append("\n### Typed Signal Ledger\n\n");
            sb.append("| Signal | Clause | Round | Severity | Status | Issue | Resolution |\n");
            sb.append("|--------|--------|-------|----------|--------|-------|------------|\n");
            for (ClauseState.Signal s : state.getSignals()) {
                sb.append("| `").append(s.id()).append("`")
                    .append(" | ").append(s.clauseId())
                    .append(" | ").append(s.roundOpened())
                    .append(" | `").append(s.severity()).append("`")
                    .append(" | `").append(s.status()).append("`")
                    .append(" | ").append(escapePipe(s.message()))
                    .append(" | `").append(s.resolution().isBlank() ? "-" : s.resolution()).append("`")
                    .append(" |\n");
            }
        }
        if (!irysItems.isEmpty()) {
            sb.append("\n### Citation Verification Checklist (for Irys)\n\n");
            List<String> list = new ArrayList<>(irysItems);
            for (int i = 0; i < list.size(); i++) {
                sb.append(i + 1).append(". ").append(list.get(i)).append("\n");
            }
        }
        return sb.toString();
    }

    private static String escapePipe(String s) {
        return s == null ? "" : s.replace("|", "\\|");
    }

    private static String stripOuterFence(String text) {
        if (!text.startsWith("```")) {
            return text;
        }
        int firstNewline = text.indexOf('\n');
        int lastFence = text.lastIndexOf("```");
        if (firstNewline > 0 && lastFence > firstNewline) {
            return text.substring(firstNewline + 1, lastFence).trim();
        }
        return text;
    }

    private static void writeAtomic(Path target, String content) throws IOException {
        Path normalized = target.toAbsolutePath().normalize();
        Path parent = normalized.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path tmp = normalized.resolveSibling(normalized.getFileName().toString() + ".tmp");
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, normalized, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, normalized, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
