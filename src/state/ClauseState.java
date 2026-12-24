package state;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Shared persistent state for a ClauseClear multi-agent document review.
 * Saved atomically to state.json after every agent step so interrupted runs resume cleanly.
 */
public final class ClauseState {

    public static final int SCHEMA_VERSION = 1;
    public static final int MAX_ROUNDS = 3;

    public enum Status {
        CREATED,
        SPLITTING,
        ANALYZING,
        CRITIQUING,
        SYNTHESIZING,
        COMPLETED;

        public boolean isUnfinished() {
            return this != COMPLETED;
        }

        public static Status fromString(String raw) {
            if (raw == null || raw.isBlank()) {
                return CREATED;
            }
            try {
                return Status.valueOf(raw.trim().toUpperCase());
            } catch (IllegalArgumentException e) {
                return CREATED;
            }
        }
    }

    public enum ClauseStatus {
        PENDING,
        ANALYZED,
        NEEDS_REVISION,
        APPROVED;

        public static ClauseStatus fromString(String raw) {
            if (raw == null || raw.isBlank()) {
                return PENDING;
            }
            try {
                return ClauseStatus.valueOf(raw.trim().toUpperCase());
            } catch (IllegalArgumentException e) {
                return PENDING;
            }
        }
    }

    public enum Rating {
        SAFE,
        CHECK,
        RISKY;

        public static Rating fromString(String raw) {
            if (raw == null || raw.isBlank()) {
                return CHECK;
            }
            String normalized = raw.trim().toUpperCase();
            return switch (normalized) {
                case "SAFE", "LOW", "GREEN" -> SAFE;
                case "RISKY", "HIGH", "DANGER", "RED" -> RISKY;
                default -> CHECK;
            };
        }
    }

    public record ClauseItem(int id, String heading, String excerpt, String status, int startOffset, int endOffset) {
        public ClauseItem(int id, String heading, String excerpt, String status) {
            this(id, heading, excerpt, status, -1, -1);
        }

        public ClauseItem withStatus(ClauseStatus next) {
            return new ClauseItem(id, heading, excerpt, next.name(), startOffset, endOffset);
        }

        public ClauseItem withSpan(int start, int end) {
            return new ClauseItem(id, heading, excerpt, status, start, end);
        }

        public boolean hasSpan() {
            return startOffset >= 0 && endOffset > startOffset;
        }

        public String spanLabel() {
            return hasSpan() ? "chars " + startOffset + "-" + endOffset : "span unmapped";
        }

        public ClauseStatus statusEnum() {
            return ClauseStatus.fromString(status);
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = Json.object();
            m.put("id", id);
            m.put("heading", heading);
            m.put("excerpt", excerpt);
            m.put("status", status);
            m.put("startOffset", startOffset);
            m.put("endOffset", endOffset);
            return m;
        }

        static ClauseItem fromMap(Map<String, Object> m) {
            return new ClauseItem(
                Json.asInt(m, "id", 0),
                Json.asString(m, "heading", ""),
                Json.asString(m, "excerpt", ""),
                Json.asString(m, "status", ClauseStatus.PENDING.name()),
                Json.asInt(m, "startOffset", -1),
                Json.asInt(m, "endOffset", -1)
            );
        }
    }

    /**
     * Typed blackboard signal tracking open operational gaps or caveats raised by the Critic.
     * Supports defeasible closure: OPEN -> ADDRESSED (resolved in later round) or DISCLOSED (max-rounds closeout).
     */
    public record Signal(
        String id,
        int clauseId,
        int roundOpened,
        String severity,
        String status,
        String message,
        String resolution
    ) {
        public boolean isOpen() {
            return "OPEN".equalsIgnoreCase(status);
        }

        public Signal resolve(String nextStatus, String resolutionNote) {
            return new Signal(id, clauseId, roundOpened, severity, nextStatus, message, resolutionNote);
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = Json.object();
            m.put("id", id);
            m.put("clauseId", clauseId);
            m.put("roundOpened", roundOpened);
            m.put("severity", severity);
            m.put("status", status);
            m.put("message", message);
            m.put("resolution", resolution);
            return m;
        }

        static Signal fromMap(Map<String, Object> m) {
            return new Signal(
                Json.asString(m, "id", ""),
                Json.asInt(m, "clauseId", 0),
                Json.asInt(m, "roundOpened", 1),
                Json.asString(m, "severity", "OPERATIONAL"),
                Json.asString(m, "status", "OPEN"),
                Json.asString(m, "message", ""),
                Json.asString(m, "resolution", "")
            );
        }
    }

    public record ClauseAnalysis(
        int clauseId,
        int round,
        String rating,
        String plainExplanation,
        String whyItMatters,
        String indiaContext,
        List<String> questionsToAsk,
        List<String> verifyWithIrys,
        String confidence,
        String timestamp
    ) {
        public ClauseAnalysis {
            questionsToAsk = List.copyOf(questionsToAsk);
            verifyWithIrys = List.copyOf(verifyWithIrys);
        }

        public Rating ratingEnum() {
            return Rating.fromString(rating);
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = Json.object();
            m.put("clauseId", clauseId);
            m.put("round", round);
            m.put("rating", rating);
            m.put("plainExplanation", plainExplanation);
            m.put("whyItMatters", whyItMatters);
            m.put("indiaContext", indiaContext);
            m.put("questionsToAsk", new ArrayList<>(questionsToAsk));
            m.put("verifyWithIrys", new ArrayList<>(verifyWithIrys));
            m.put("confidence", confidence);
            m.put("timestamp", timestamp);
            return m;
        }

        static ClauseAnalysis fromMap(Map<String, Object> m) {
            return new ClauseAnalysis(
                Json.asInt(m, "clauseId", 0),
                Json.asInt(m, "round", 1),
                Json.asString(m, "rating", Rating.CHECK.name()),
                Json.asString(m, "plainExplanation", ""),
                Json.asString(m, "whyItMatters", ""),
                Json.asString(m, "indiaContext", ""),
                Json.asStringList(m.get("questionsToAsk")),
                Json.asStringList(m.get("verifyWithIrys")),
                Json.asString(m, "confidence", "medium"),
                Json.asString(m, "timestamp", "")
            );
        }
    }

    public record CriticNote(
        int clauseId,
        int round,
        String verdict,
        List<String> flaggedIssues,
        List<String> followUpQuestions,
        String rationale,
        String timestamp
    ) {
        public CriticNote {
            flaggedIssues = List.copyOf(flaggedIssues);
            followUpQuestions = List.copyOf(followUpQuestions);
        }

        public boolean needsRevision() {
            return "NEEDS_REVISION".equalsIgnoreCase(verdict);
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = Json.object();
            m.put("clauseId", clauseId);
            m.put("round", round);
            m.put("verdict", verdict);
            m.put("flaggedIssues", new ArrayList<>(flaggedIssues));
            m.put("followUpQuestions", new ArrayList<>(followUpQuestions));
            m.put("rationale", rationale);
            m.put("timestamp", timestamp);
            return m;
        }

        static CriticNote fromMap(Map<String, Object> m) {
            return new CriticNote(
                Json.asInt(m, "clauseId", 0),
                Json.asInt(m, "round", 1),
                Json.asString(m, "verdict", "PASS"),
                Json.asStringList(m.get("flaggedIssues")),
                Json.asStringList(m.get("followUpQuestions")),
                Json.asString(m, "rationale", ""),
                Json.asString(m, "timestamp", "")
            );
        }
    }

    public record LogEntry(String timestamp, String agent, String message) {
        Map<String, Object> toMap() {
            Map<String, Object> m = Json.object();
            m.put("timestamp", timestamp);
            m.put("agent", agent);
            m.put("message", message);
            return m;
        }

        static LogEntry fromMap(Map<String, Object> m) {
            return new LogEntry(
                Json.asString(m, "timestamp", ""),
                Json.asString(m, "agent", "System"),
                Json.asString(m, "message", "")
            );
        }
    }

    public record CacheEntry(String model, String role, String response, String cachedAt) {
        Map<String, Object> toMap() {
            Map<String, Object> m = Json.object();
            m.put("model", model);
            m.put("role", role);
            m.put("response", response);
            m.put("cachedAt", cachedAt);
            return m;
        }

        static CacheEntry fromMap(Map<String, Object> m) {
            return new CacheEntry(
                Json.asString(m, "model", ""),
                Json.asString(m, "role", ""),
                Json.asString(m, "response", ""),
                Json.asString(m, "cachedAt", "")
            );
        }
    }

    private int schemaVersion = SCHEMA_VERSION;
    private String documentTitle = "Student Document";
    private String documentText = "";
    private Status status = Status.CREATED;
    private int currentRound = 1;
    private int maxRounds = MAX_ROUNDS;
    private String lastError = "";
    private String convergenceReason = "";
    private String analysisMode = "GEMINI";
    private String reportPath = "report.md";
    private String createdAt;
    private String updatedAt;
    private final List<ClauseItem> clauses = new ArrayList<>();
    private final List<ClauseAnalysis> analyses = new ArrayList<>();
    private final List<CriticNote> criticNotes = new ArrayList<>();
    private final List<Signal> signals = new ArrayList<>();
    private final List<LogEntry> logs = new ArrayList<>();
    private final Map<String, CacheEntry> llmCache = new LinkedHashMap<>();

    public ClauseState() {
        String now = Instant.now().toString();
        this.createdAt = now;
        this.updatedAt = now;
    }

    public static ClauseState createNew(String documentTitle, String documentText) {
        Objects.requireNonNull(documentText, "documentText must not be null");
        String trimmedText = documentText.trim();
        if (trimmedText.isEmpty()) {
            throw new IllegalArgumentException("Document text cannot be blank");
        }
        ClauseState state = new ClauseState();
        state.documentTitle = (documentTitle == null || documentTitle.isBlank())
            ? "Student Document"
            : documentTitle.trim();
        state.documentText = trimmedText;
        state.status = Status.CREATED;
        state.currentRound = 1;
        state.maxRounds = MAX_ROUNDS;
        return state;
    }

    public synchronized boolean isUnfinished() {
        return !documentText.isBlank() && status.isUnfinished();
    }

    public synchronized void touch() {
        this.updatedAt = Instant.now().toString();
    }

    public synchronized String getDocumentTitle() { return documentTitle; }
    public synchronized String getDocumentText() { return documentText; }
    public synchronized Status getStatus() { return status; }

    public synchronized void setStatus(Status status) {
        this.status = Objects.requireNonNull(status);
        touch();
    }

    public synchronized int getCurrentRound() { return currentRound; }

    public synchronized void setCurrentRound(int currentRound) {
        this.currentRound = Math.max(1, currentRound);
        touch();
    }

    public synchronized int getMaxRounds() { return maxRounds; }

    public synchronized void setMaxRounds(int maxRounds) {
        this.maxRounds = Math.min(MAX_ROUNDS, Math.max(1, maxRounds));
        touch();
    }

    public synchronized String getLastError() { return lastError; }

    public synchronized void setLastError(String lastError) {
        this.lastError = lastError == null ? "" : lastError;
        touch();
    }

    public synchronized String getConvergenceReason() { return convergenceReason; }

    public synchronized void setConvergenceReason(String convergenceReason) {
        this.convergenceReason = convergenceReason == null ? "" : convergenceReason;
        touch();
    }

    public synchronized String getAnalysisMode() { return analysisMode; }

    public synchronized void setAnalysisMode(String analysisMode) {
        this.analysisMode = (analysisMode == null || analysisMode.isBlank()) ? "GEMINI" : analysisMode.trim();
        touch();
    }

    public synchronized String getReportPath() { return reportPath; }

    public synchronized void setReportPath(String reportPath) {
        this.reportPath = (reportPath == null || reportPath.isBlank()) ? "report.md" : reportPath;
        touch();
    }

    public synchronized String getCreatedAt() { return createdAt; }
    public synchronized String getUpdatedAt() { return updatedAt; }

    public synchronized List<ClauseItem> getClauses() {
        return List.copyOf(clauses);
    }

    public synchronized void setClauses(List<ClauseItem> items) {
        clauses.clear();
        clauses.addAll(items);
        touch();
    }

    public synchronized void updateClauseStatus(int clauseId, ClauseStatus next) {
        for (int i = 0; i < clauses.size(); i++) {
            ClauseItem item = clauses.get(i);
            if (item.id() == clauseId) {
                clauses.set(i, item.withStatus(next));
                touch();
                return;
            }
        }
    }

    public synchronized List<ClauseAnalysis> getAnalyses() {
        return List.copyOf(analyses);
    }

    public synchronized void addAnalysis(ClauseAnalysis analysis) {
        analyses.removeIf(a -> a.clauseId() == analysis.clauseId() && a.round() == analysis.round());
        analyses.add(analysis);
        touch();
    }

    public synchronized ClauseAnalysis getLatestAnalysis(int clauseId) {
        ClauseAnalysis latest = null;
        for (ClauseAnalysis a : analyses) {
            if (a.clauseId() == clauseId && (latest == null || a.round() >= latest.round())) {
                latest = a;
            }
        }
        return latest;
    }

    public synchronized boolean hasAnalysisFor(int clauseId, int round) {
        for (ClauseAnalysis a : analyses) {
            if (a.clauseId() == clauseId && a.round() == round) {
                return true;
            }
        }
        return false;
    }

    public synchronized List<CriticNote> getCriticNotes() {
        return List.copyOf(criticNotes);
    }

    public synchronized void addCriticNote(CriticNote note) {
        criticNotes.removeIf(n -> n.clauseId() == note.clauseId() && n.round() == note.round());
        criticNotes.add(note);
        touch();
    }

    public synchronized CriticNote getLatestCriticNote(int clauseId) {
        CriticNote latest = null;
        for (CriticNote n : criticNotes) {
            if (n.clauseId() == clauseId && (latest == null || n.round() >= latest.round())) {
                latest = n;
            }
        }
        return latest;
    }

    public synchronized boolean hasCriticNoteFor(int clauseId, int round) {
        for (CriticNote n : criticNotes) {
            if (n.clauseId() == clauseId && n.round() == round) {
                return true;
            }
        }
        return false;
    }

    public synchronized List<Signal> getSignals() {
        return List.copyOf(signals);
    }

    public synchronized Signal openSignal(int clauseId, int round, String severity, String message) {
        String id = "sig-" + (signals.size() + 1);
        Signal sig = new Signal(id, clauseId, round, severity, "OPEN", message, "");
        signals.add(sig);
        touch();
        return sig;
    }

    public synchronized int resolveSignalsForClause(int clauseId, String nextStatus, String resolutionNote) {
        int changed = 0;
        for (int i = 0; i < signals.size(); i++) {
            Signal s = signals.get(i);
            if (s.clauseId() == clauseId && s.isOpen()) {
                signals.set(i, s.resolve(nextStatus, resolutionNote));
                changed++;
            }
        }
        if (changed > 0) {
            touch();
        }
        return changed;
    }

    public synchronized Map<String, Integer> countSignals() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        counts.put("OPEN", 0);
        counts.put("ADDRESSED", 0);
        counts.put("DISCLOSED", 0);
        for (Signal s : signals) {
            String key = s.status() == null ? "OPEN" : s.status().toUpperCase();
            counts.put(key, counts.getOrDefault(key, 0) + 1);
        }
        return counts;
    }

    public synchronized Map<Rating, Integer> countRatings() {
        Map<Rating, Integer> counts = new LinkedHashMap<>();
        counts.put(Rating.SAFE, 0);
        counts.put(Rating.CHECK, 0);
        counts.put(Rating.RISKY, 0);
        for (ClauseItem c : clauses) {
            ClauseAnalysis latest = getLatestAnalysis(c.id());
            if (latest != null) {
                Rating r = latest.ratingEnum();
                counts.put(r, counts.get(r) + 1);
            }
        }
        return counts;
    }

    public synchronized List<LogEntry> getLogs() {
        return List.copyOf(logs);
    }

    public synchronized void addLog(LogEntry entry) {
        logs.add(entry);
        while (logs.size() > 500) {
            logs.remove(0);
        }
        touch();
    }

    public synchronized CacheEntry getCachedResponse(String key) {
        return llmCache.get(key);
    }

    public synchronized void putCachedResponse(String key, CacheEntry entry) {
        llmCache.put(key, entry);
        touch();
    }

    public synchronized int getCacheSize() {
        return llmCache.size();
    }

    public synchronized Map<String, Object> toMap(boolean includeFullDocumentAndCache) {
        Map<String, Object> m = Json.object();
        m.put("schemaVersion", schemaVersion);
        m.put("documentTitle", documentTitle);
        if (includeFullDocumentAndCache) {
            m.put("documentText", documentText);
        } else {
            m.put("documentChars", documentText.length());
        }
        m.put("status", status.name());
        m.put("currentRound", currentRound);
        m.put("maxRounds", maxRounds);
        m.put("lastError", lastError);
        m.put("convergenceReason", convergenceReason);
        m.put("analysisMode", analysisMode);
        m.put("reportPath", reportPath);
        m.put("createdAt", createdAt);
        m.put("updatedAt", updatedAt);

        Map<Rating, Integer> ratingCounts = countRatings();
        Map<String, Object> summary = Json.object();
        summary.put("SAFE", ratingCounts.get(Rating.SAFE));
        summary.put("CHECK", ratingCounts.get(Rating.CHECK));
        summary.put("RISKY", ratingCounts.get(Rating.RISKY));
        m.put("ratingCounts", summary);

        Map<String, Object> sigCounts = Json.object();
        for (Map.Entry<String, Integer> e : countSignals().entrySet()) {
            sigCounts.put(e.getKey(), e.getValue());
        }
        m.put("signalCounts", sigCounts);

        List<Object> clauseList = Json.array();
        for (ClauseItem c : clauses) {
            clauseList.add(c.toMap());
        }
        m.put("clauses", clauseList);

        List<Object> analysisList = Json.array();
        for (ClauseAnalysis a : analyses) {
            analysisList.add(a.toMap());
        }
        m.put("analyses", analysisList);

        List<Object> criticList = Json.array();
        for (CriticNote n : criticNotes) {
            criticList.add(n.toMap());
        }
        m.put("criticNotes", criticList);

        List<Object> signalList = Json.array();
        for (Signal s : signals) {
            signalList.add(s.toMap());
        }
        m.put("signals", signalList);

        List<Object> logList = Json.array();
        for (LogEntry entry : logs) {
            logList.add(entry.toMap());
        }
        m.put("logs", logList);

        if (includeFullDocumentAndCache) {
            Map<String, Object> cacheMap = Json.object();
            for (Map.Entry<String, CacheEntry> e : llmCache.entrySet()) {
                cacheMap.put(e.getKey(), e.getValue().toMap());
            }
            m.put("llmCache", cacheMap);
        } else {
            m.put("cacheEntries", llmCache.size());
        }
        return m;
    }

    public synchronized String toJson() {
        return Json.stringify(toMap(true));
    }

    public static ClauseState fromJson(String json) {
        Map<String, Object> root = Json.parseObject(json);
        ClauseState state = new ClauseState();
        state.schemaVersion = Json.asInt(root, "schemaVersion", SCHEMA_VERSION);
        state.documentTitle = Json.asString(root, "documentTitle", "Student Document");
        state.documentText = Json.asString(root, "documentText", "");
        state.status = Status.fromString(Json.asString(root, "status", Status.CREATED.name()));
        state.currentRound = Math.max(1, Json.asInt(root, "currentRound", 1));
        state.maxRounds = Math.min(MAX_ROUNDS, Math.max(1, Json.asInt(root, "maxRounds", MAX_ROUNDS)));
        state.lastError = Json.asString(root, "lastError", "");
        state.convergenceReason = Json.asString(root, "convergenceReason", "");
        state.analysisMode = Json.asString(root, "analysisMode", "GEMINI");
        state.reportPath = Json.asString(root, "reportPath", "report.md");
        String now = Instant.now().toString();
        state.createdAt = Json.asString(root, "createdAt", now);
        state.updatedAt = Json.asString(root, "updatedAt", now);

        for (Object item : Json.asArray(root, "clauses")) {
            if (item instanceof Map<?, ?> raw) {
                @SuppressWarnings("unchecked")
                Map<String, Object> cast = (Map<String, Object>) raw;
                state.clauses.add(ClauseItem.fromMap(cast));
            }
        }
        for (Object item : Json.asArray(root, "analyses")) {
            if (item instanceof Map<?, ?> raw) {
                @SuppressWarnings("unchecked")
                Map<String, Object> cast = (Map<String, Object>) raw;
                state.analyses.add(ClauseAnalysis.fromMap(cast));
            }
        }
        for (Object item : Json.asArray(root, "criticNotes")) {
            if (item instanceof Map<?, ?> raw) {
                @SuppressWarnings("unchecked")
                Map<String, Object> cast = (Map<String, Object>) raw;
                state.criticNotes.add(CriticNote.fromMap(cast));
            }
        }
        for (Object item : Json.asArray(root, "signals")) {
            if (item instanceof Map<?, ?> raw) {
                @SuppressWarnings("unchecked")
                Map<String, Object> cast = (Map<String, Object>) raw;
                state.signals.add(Signal.fromMap(cast));
            }
        }
        for (Object item : Json.asArray(root, "logs")) {
            if (item instanceof Map<?, ?> raw) {
                @SuppressWarnings("unchecked")
                Map<String, Object> cast = (Map<String, Object>) raw;
                state.logs.add(LogEntry.fromMap(cast));
            }
        }
        Map<String, Object> cacheObj = Json.asObject(root, "llmCache");
        if (cacheObj != null) {
            for (Map.Entry<String, Object> e : cacheObj.entrySet()) {
                if (e.getValue() instanceof Map<?, ?> raw) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> cast = (Map<String, Object>) raw;
                    state.llmCache.put(e.getKey(), CacheEntry.fromMap(cast));
                }
            }
        }
        return state;
    }

    public synchronized String formatProgressSummary() {
        Map<Rating, Integer> counts = countRatings();
        return String.format(
            "Status=%s | Round=%d/%d | Clauses=%d (Safe=%d, Check=%d, Risky=%d) | Cache=%d",
            status, currentRound, maxRounds, clauses.size(),
            counts.get(Rating.SAFE), counts.get(Rating.CHECK), counts.get(Rating.RISKY), llmCache.size()
        );
    }
}
