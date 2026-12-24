import agents.AgentLogger;
import agents.AnalystAgent;
import agents.CriticAgent;
import agents.OrchestratorAgent;
import agents.SwarmRunner;
import agents.SynthesizerAgent;
import com.sun.net.httpserver.HttpServer;
import llm.FallbackLlmClient;
import llm.GeminiClient;
import llm.LlmClient;
import llm.LlmException;
import llm.RuleBasedClient;
import state.ClauseState;
import state.ClauseState.Rating;
import state.ClauseState.Status;
import state.Json;
import state.StateStore;
import web.ClauseClearWebServer;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

public final class ClauseClearTest {

    public static void main(String[] args) throws Exception {
        testStatePersistence();
        testGeminiClientRetryAndCache();
        testSwarmLoopResumeAndReport();
        testRuleBasedFallbackAndAllPatterns();
        testWebServerFlow();
        System.out.println("PASS: All ClauseClear end-to-end tests passed.");
    }

    private static void testStatePersistence() throws Exception {
        Path tmp = Files.createTempDirectory("cc-state-");
        StateStore store = new StateStore(tmp.resolve("state.json"));
        try {
            ClauseState state = ClauseState.createNew("Sample Offer", "1. Stipend Rs 15,000. \"Quoted\" \\ slash.");
            state.setStatus(Status.ANALYZING);
            store.save(state);
            ClauseState loaded = store.load().orElseThrow();
            assertEq(true, loaded.isUnfinished(), "unfinished detected");
            assertEq("Sample Offer", loaded.getDocumentTitle(), "title preserved");
            assertEq("1. Stipend Rs 15,000. \"Quoted\" \\ slash.", loaded.getDocumentText(), "doc text escaped cleanly");
            loaded.setStatus(Status.COMPLETED);
            store.save(loaded);
            assertEq(false, store.load().orElseThrow().isUnfinished(), "completed not unfinished");
        } finally {
            store.deleteIfExists();
            Files.deleteIfExists(tmp);
        }
    }

    private static void testGeminiClientRetryAndCache() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        List<Long> sleeps = new ArrayList<>();
        HttpServer mock = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mock.createContext("/", ex -> {
            int n = calls.incrementAndGet();
            int code;
            String body;
            if (n == 1) {
                code = 429;
                ex.getResponseHeaders().add("Retry-After", "1");
                body = "{\"error\":{\"status\":\"RESOURCE_EXHAUSTED\",\"message\":\"limit\"}}";
            } else if (n == 2) {
                code = 200;
                body = "{\"candidates\":[{\"content\":{\"parts\":[{\"thought\":true,\"text\":\"hmm\"},{\"text\":\"{\\\"ok\\\":true}\"}]}}]}";
            } else {
                code = 400;
                body = "{\"error\":{\"status\":\"INVALID_ARGUMENT\",\"message\":\"bad\"}}";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(code, bytes.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
        });
        mock.start();

        Path tmp = Files.createTempDirectory("cc-gemini-");
        StateStore store = new StateStore(tmp.resolve("state.json"));
        try {
            ClauseState state = ClauseState.createNew("Doc", "Clause text");
            String url = "http://127.0.0.1:" + mock.getAddress().getPort();
            GeminiClient client = new GeminiClient("dummy-key", "gemini-3.8-flash", url, state, store, new AgentLogger(state), 3, 5L, sleeps::add);

            String out = client.generateJson("Analyst", "Sys", "User");
            assertEq("{\"ok\":true}", out, "thought stripped");
            assertEq(2, calls.get(), "429 retried once");
            assertEq(1000L, sleeps.get(0), "Retry-After honored");

            // Reload from disk -> cache hit avoids network
            ClauseState reloaded = store.load().orElseThrow();
            GeminiClient client2 = new GeminiClient("dummy-key", "gemini-3.8-flash", url, reloaded, store, new AgentLogger(reloaded), 2, 5L, sleeps::add);
            assertEq("{\"ok\":true}", client2.generateJson("Analyst", "Sys", "User"), "cache hit after reload");
            assertEq(2, calls.get(), "cache avoided HTTP call");

            boolean threw = false;
            try {
                client2.generateText("Analyst", "Sys", "Trigger 400");
            } catch (LlmException e) {
                threw = true;
                assertEq(400, e.getStatusCode(), "400 status");
            }
            assertEq(true, threw, "400 fails fast");
            assertEq(3, calls.get(), "400 did not retry");
        } finally {
            mock.stop(0);
            store.deleteIfExists();
            Files.deleteIfExists(tmp);
        }
    }

    private static void testSwarmLoopResumeAndReport() throws Exception {
        AtomicInteger analystCalls = new AtomicInteger();
        AtomicInteger criticCalls = new AtomicInteger();
        AtomicBoolean stopFlag = new AtomicBoolean(false);

        LlmClient stub = new LlmClient() {
            @Override
            public String modelName() { return "stub-model"; }

            @Override
            public String generate(String role, String systemPrompt, String userPrompt, boolean jsonMode) {
                if ("Orchestrator".equals(role)) {
                    return """
                        {
                          "clauses": [
                            {"heading": "Stipend", "excerpt": "Rs 15,000 monthly stipend."},
                            {"heading": "Non-Compete", "excerpt": "Two-year ban across India."},
                            {"heading": "Exit Penalty", "excerpt": "Pay Rs 50,000 if leaving early."}
                          ]
                        }
                        """;
                }
                if ("Analyst".equals(role)) {
                    int n = analystCalls.incrementAndGet();
                    if (n == 1) {
                        stopFlag.set(true);
                    }
                    if (userPrompt.contains("Clause 1:")) {
                        return """
                            {"rating":"SAFE","plainExplanation":"You get Rs 15,000 per month.","whyItMatters":"Clear payment terms.","indiaContext":"Verify payment date.","questionsToAsk":[],"verifyWithIrys":[],"confidence":"high"}
                            """;
                    }
                    if (userPrompt.contains("Clause 2:")) {
                        return """
                            {"rating":"CHECK","plainExplanation":"Restricts joining competitors for two years.","whyItMatters":"Limits job options after internship.","indiaContext":"Check Indian restraint-of-trade rules.","questionsToAsk":["Can you remove the post-internship non-compete?"],"verifyWithIrys":["Enforceability of post-employment non-compete under Indian Contract Act"],"confidence":"medium"}
                            """;
                    }
                    return """
                        {"rating":"RISKY","plainExplanation":"Exit fee of Rs 50,000 is bigger than 3 months stipend.","whyItMatters":"Traps you even during exams or illness.","indiaContext":"Verify liquidated-damages rules.","questionsToAsk":["Will you waive the exit bond for exams or medical issues?"],"verifyWithIrys":["Enforceability of internship training bonds in India"],"confidence":"medium"}
                        """;
                }
                if ("Critic".equals(role)) {
                    criticCalls.incrementAndGet();
                    // Clause 1 passes R1; Clause 2 keeps needing revision (tests 3-round hard cap); Clause 3 passes R2
                    if (userPrompt.contains("Clause 1:")) {
                        return "{\"verdict\":\"PASS\",\"flaggedIssues\":[],\"followUpQuestions\":[],\"rationale\":\"Fair and clear.\"}";
                    }
                    if (userPrompt.contains("Clause 2:")) {
                        return "{\"verdict\":\"NEEDS_REVISION\",\"flaggedIssues\":[\"Rating may be too soft for a 2-year India-wide ban\"],\"followUpQuestions\":[\"Should this be RISKY?\"],\"rationale\":\"Too lenient.\"}";
                    }
                    if (userPrompt.contains("Round: 1 of 3")) {
                        return "{\"verdict\":\"NEEDS_REVISION\",\"flaggedIssues\":[\"Mention notice period alternative\"],\"followUpQuestions\":[\"Ask for 1-week notice instead\"],\"rationale\":\"Add practical alternative.\"}";
                    }
                    return "{\"verdict\":\"PASS\",\"flaggedIssues\":[],\"followUpQuestions\":[],\"rationale\":\"Good caveat.\"}";
                }
                return "# ClauseClear Report: Sample Offer\n\n## Traffic-Light Summary\nSafe=1, Check=1, Risky=1.\n";
            }
        };

        Path tmp = Files.createTempDirectory("cc-loop-");
        Path statePath = tmp.resolve("state.json");
        Path reportPath = tmp.resolve("report.md");
        StateStore store = new StateStore(statePath);
        try {
            String docText = "Header. Rs 15,000 monthly stipend. Two-year ban across India. Pay Rs 50,000 if leaving early.";
            ClauseState s1 = ClauseState.createNew("Sample Offer", docText);
            AgentLogger l1 = new AgentLogger(s1);
            boolean done1 = new SwarmRunner(new OrchestratorAgent(stub, l1, store), new AnalystAgent(stub, l1), new CriticAgent(stub, l1), new SynthesizerAgent(stub, l1, store), store, l1, stopFlag::get)
                .runAll(s1, reportPath);
            assertEq(false, done1, "paused after clause 1");
            assertEq("PAUSED_BY_USER", store.load().orElseThrow().getConvergenceReason(), "pause reason recorded");
            assertEq(1, analystCalls.get(), "1 analyst call before pause");

            stopFlag.set(false);
            ClauseState s2 = store.load().orElseThrow();
            assertEq(8, s2.getClauses().get(0).startOffset(), "span start offset anchored in documentText");
            assertEq(34, s2.getClauses().get(0).endOffset(), "span end offset anchored in documentText");
            AgentLogger l2 = new AgentLogger(s2);
            boolean done2 = new SwarmRunner(new OrchestratorAgent(stub, l2, store), new AnalystAgent(stub, l2), new CriticAgent(stub, l2), new SynthesizerAgent(stub, l2, store), store, l2, stopFlag::get)
                .runAll(s2, reportPath);
            assertEq(true, done2, "resumed run completed");
            assertEq(6, analystCalls.get(), "R1:3 + R2:2 + R3:1 = 6");
            assertEq(6, criticCalls.get(), "6 critic calls");
            assertEq("CLOSEOUT_MAX_ROUNDS", s2.getConvergenceReason(), "explicit closeout reason");

            Map<String, Integer> sigCounts = s2.countSignals();
            assertEq(0, sigCounts.get("OPEN"), "no OPEN signals remain after closeout");
            assertEq(1, sigCounts.get("ADDRESSED"), "clause 3 signal ADDRESSED in round 2");
            assertEq(3, sigCounts.get("DISCLOSED"), "clause 2 signals DISCLOSED at closeout");

            Map<Rating, Integer> counts = s2.countRatings();
            assertEq(1, counts.get(Rating.SAFE), "1 SAFE");
            assertEq(1, counts.get(Rating.CHECK), "1 CHECK");
            assertEq(1, counts.get(Rating.RISKY), "1 RISKY");

            String report = Files.readString(reportPath);
            assertTrue(report.contains("## ClauseClear Audit Ledger"), "audit ledger present");
            assertTrue(report.contains("### Typed Signal Ledger"), "signal ledger present");
            assertTrue(report.contains("CLOSEOUT_MAX_ROUNDS"), "convergence reason in report");
            assertTrue(report.contains("chars 8-34"), "span pointer in audit ledger");
            assertTrue(report.contains("not legal advice"), "disclaimer present");
            assertTrue(report.contains("Citation Verification Checklist (for Irys)"), "Irys checklist present");
        } finally {
            Files.deleteIfExists(reportPath);
            store.deleteIfExists();
            Files.deleteIfExists(tmp);
        }
    }

    private static void testRuleBasedFallbackAndAllPatterns() throws Exception {
        String sampleDoc = Files.readString(Path.of("samples/sample-internship-offer.txt"), StandardCharsets.UTF_8);
        Path tmp = Files.createTempDirectory("cc-fallback-");
        Path statePath = tmp.resolve("state.json");
        Path reportPath = tmp.resolve("report.md");
        StateStore store = new StateStore(statePath);
        try {
            // Simulate a broken Gemini key error -> FallbackLlmClient must switch cleanly to Offline rule-based mode
            LlmClient failingPrimary = new LlmClient() {
                @Override public String modelName() { return "gemini-failing"; }
                @Override public String generate(String role, String sys, String user, boolean jsonMode) {
                    throw new LlmException("API key not valid", 400, false);
                }
            };
            ClauseState state = ClauseState.createNew("Sample Internship Offer", sampleDoc);
            AgentLogger logger = new AgentLogger(state);
            FallbackLlmClient fallbackClient = new FallbackLlmClient(failingPrimary, new RuleBasedClient(), state, logger);

            boolean done = new SwarmRunner(
                new OrchestratorAgent(fallbackClient, logger, store),
                new AnalystAgent(fallbackClient, logger),
                new CriticAgent(fallbackClient, logger),
                new SynthesizerAgent(fallbackClient, logger, store),
                store,
                logger,
                () -> false
            ).runAll(state, reportPath);

            assertEq(true, done, "fallback completed cleanly");
            assertEq(true, fallbackClient.isUsingFallback(), "fallback engaged on error");
            assertEq("OFFLINE_RULE_BASED", state.getAnalysisMode(), "analysisMode set to OFFLINE_RULE_BASED");
            assertEq("", state.getLastError(), "visitor-facing lastError stays empty");
            assertEq(6, state.getClauses().size(), "all 6 sample clauses extracted");

            Map<Rating, Integer> counts = state.countRatings();
            assertEq(2, counts.get(Rating.SAFE), "2 SAFE clauses (stipend + mentorship)");
            assertEq(4, counts.get(Rating.RISKY), "4 RISKY clauses (exit, non-compete, IP, unpaid termination)");
            assertEq("ALL_SIGNALS_CLOSED", state.getConvergenceReason(), "converged cleanly");

            // Assert every single sample clause carries ONLY its own matched rule's explanation (no cross-bleed!)
            String c1 = state.getLatestAnalysis(1).plainExplanation().toLowerCase();
            String c2 = state.getLatestAnalysis(2).plainExplanation().toLowerCase();
            String c3 = state.getLatestAnalysis(3).plainExplanation().toLowerCase();
            String c4 = state.getLatestAnalysis(4).plainExplanation().toLowerCase();
            String c5 = state.getLatestAnalysis(5).plainExplanation().toLowerCase();
            String c6 = state.getLatestAnalysis(6).plainExplanation().toLowerCase();

            assertTrue(c1.contains("stipend") && !c1.contains("mentorship"), "clause 1 explains stipend only");
            assertTrue(c2.contains("mentor") && c2.contains("certificate"), "clause 2 explains mentorship & certificate");
            assertTrue(c3.contains("exit penalty") || c3.contains("training bond"), "clause 3 explains exit penalty");
            assertTrue(c4.contains("non-compete") && !c4.contains("personal project"), "clause 4 explains non-compete only");
            assertTrue(c5.contains("ip ownership") && c5.contains("personal project"), "clause 5 explains IP & personal projects");
            assertTrue(!c5.contains("non-compete") && !c5.contains("freelancing"), "clause 5 must NOT contain non-compete text");
            assertTrue(!state.getLatestAnalysis(5).indiaContext().toLowerCase().contains("section 27"), "clause 5 indiaContext must NOT cite non-compete");
            assertTrue(c6.contains("termination") && c6.contains("pay"), "clause 6 explains termination & pay");
            assertTrue(!c6.contains("exit penalty") && !c6.contains("training bond"), "clause 6 must NOT contain exit-penalty text");
            assertTrue(!state.getLatestAnalysis(6).whyItMatters().toLowerCase().contains("exit fee"), "clause 6 whyItMatters must NOT cite exit fee");

            String report = Files.readString(reportPath, StandardCharsets.UTF_8);
            assertTrue(report.contains("Offline rule-based mode"), "report labeled Offline rule-based mode");
            assertTrue(report.contains("exit penalty") || report.contains("penalty"), "exit penalty covered");
            assertTrue(report.contains("non-compete"), "non-compete covered");

            // Check delayed stipend + long hours rules explicitly
            ClauseState extra = ClauseState.createNew("Extra Rules",
                "1. Payment Timing: Stipend will be paid within 60 days after completion of the project.\n\n"
                    + "2. Working Hours: Intern must work 12 hours daily with mandatory weekend shifts and no extra pay."
            );
            AgentLogger extraLog = new AgentLogger(extra);
            RuleBasedClient rb = new RuleBasedClient();
            new SwarmRunner(
                new OrchestratorAgent(rb, extraLog, store),
                new AnalystAgent(rb, extraLog),
                new CriticAgent(rb, extraLog),
                new SynthesizerAgent(rb, extraLog, store),
                store,
                extraLog,
                () -> false
            ).runAll(extra, reportPath);
            assertEq(Rating.CHECK, extra.getLatestAnalysis(1).ratingEnum(), "delayed stipend flagged CHECK");
            assertEq(Rating.RISKY, extra.getLatestAnalysis(2).ratingEnum(), "extreme long hours flagged RISKY");
        } finally {
            Files.deleteIfExists(reportPath);
            store.deleteIfExists();
            Files.deleteIfExists(tmp);
        }
    }

    private static void testWebServerFlow() throws Exception {
        LlmClient stub = new LlmClient() {
            @Override
            public String modelName() { return "stub-web"; }

            @Override
            public String generate(String role, String systemPrompt, String userPrompt, boolean jsonMode) {
                return switch (role) {
                    case "Orchestrator" -> "{\"clauses\":[{\"heading\":\"Exit Fee\",\"excerpt\":\"Pay Rs 50,000.\"}]}";
                    case "Analyst" -> "{\"rating\":\"RISKY\",\"plainExplanation\":\"Large penalty for leaving.\",\"whyItMatters\":\"Hurts students.\",\"indiaContext\":\"Verify locally.\",\"questionsToAsk\":[\"Remove fee?\"],\"verifyWithIrys\":[\"Bond enforceability\"],\"confidence\":\"medium\"}";
                    case "Critic" -> "{\"verdict\":\"PASS\",\"flaggedIssues\":[],\"followUpQuestions\":[],\"rationale\":\"Accurate.\"}";
                    default -> "# ClauseClear Report: Demo\n\nRisky clause flagged.";
                };
            }
        };

        Path tmp = Files.createTempDirectory("cc-web-");
        Path statePath = tmp.resolve("state.json");
        Path reportPath = tmp.resolve("report.md");
        StateStore store = new StateStore(statePath);
        ClauseClearWebServer server = new ClauseClearWebServer(0, store, reportPath, (s, st, l) -> stub);
        server.start();
        String base = "http://127.0.0.1:" + server.getPort();
        HttpClient http = HttpClient.newHttpClient();
        try {
            HttpResponse<String> idx = http.send(HttpRequest.newBuilder(URI.create(base + "/")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEq(200, idx.statusCode(), "GET / 200");
            HttpResponse<String> health = http.send(HttpRequest.newBuilder(URI.create(base + "/health")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEq(200, health.statusCode(), "GET /health 200");
            Map<String, Object> healthObj = Json.parseObject(health.body());
            assertEq("ok", Json.asString(healthObj, "status", ""), "health status=ok");
            assertEq(true, healthObj.get("geminiKeyPresent") instanceof Boolean, "geminiKeyPresent is boolean");
            assertEq(2, healthObj.size(), "/health only returns status and geminiKeyPresent");
            assertEq("nosniff", idx.headers().firstValue("X-Content-Type-Options").orElse(""), "nosniff set");
            assertTrue(idx.body().contains("Try Sample Offer"), "sample button rendered");
            assertTrue(idx.body().contains("Offline rule-based mode"), "offline mode label present");
            assertTrue(!idx.body().contains("GEMINI_API_KEY is not set in the server environment"), "missing-key banner removed");
            assertTrue(idx.body().contains("Blackboard (state.json)"), "blackboard tab rendered");
            assertTrue(idx.body().contains("Typed Signal Ledger"), "signal ledger panel rendered");
            assertTrue(idx.body().contains("data-theme=\"light\""), "light editorial theme default");
            assertTrue(idx.body().contains("Click 'Try Sample Offer'"), "valid JS string in empty state");
            assertTrue(!idx.body().contains("innerHTML"), "zero innerHTML usage for XSS safety");

            HttpResponse<String> bad = http.send(
                HttpRequest.newBuilder(URI.create(base + "/api/start"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"title\":\"Empty\",\"text\":\"  \"}", StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEq(400, bad.statusCode(), "empty doc returns 400");

            HttpResponse<String> start = http.send(
                HttpRequest.newBuilder(URI.create(base + "/api/start"))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"title\":\"Offer\",\"text\":\"Pay Rs 50,000 if leaving early.\"}", StandardCharsets.UTF_8))
                    .build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEq(202, start.statusCode(), "start accepted");

            boolean done = false;
            for (int i = 0; i < 60; i++) {
                HttpResponse<String> st = http.send(HttpRequest.newBuilder(URI.create(base + "/api/state")).GET().build(), HttpResponse.BodyHandlers.ofString());
                Map<String, Object> root = Json.parseObject(st.body());
                Map<String, Object> stateObj = Json.asObject(root, "state");
                if (stateObj != null && "COMPLETED".equals(Json.asString(stateObj, "status", ""))) {
                    Map<String, Object> rc = Json.asObject(stateObj, "ratingCounts");
                    assertEq(1, Json.asInt(rc, "RISKY", 0), "ratingCounts.RISKY=1");
                    assertEq("ALL_SIGNALS_CLOSED", Json.asString(stateObj, "convergenceReason", ""), "web convergence reason");
                    done = true;
                    break;
                }
                Thread.sleep(50);
            }
            assertTrue(done, "web run completed");

            HttpResponse<String> rep = http.send(HttpRequest.newBuilder(URI.create(base + "/api/report")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertTrue(Json.asString(Json.parseObject(rep.body()), "markdown", "").contains("Risky clause flagged."), "report served");

            HttpResponse<String> dlRep = http.send(HttpRequest.newBuilder(URI.create(base + "/api/report/download")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEq(200, dlRep.statusCode(), "report download 200");
            assertTrue(dlRep.headers().firstValue("Content-Disposition").orElse("").contains("report.md"), "report attachment header");

            HttpResponse<String> dlState = http.send(HttpRequest.newBuilder(URI.create(base + "/api/state/download")).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEq(200, dlState.statusCode(), "state download 200");
            assertTrue(dlState.body().contains("Exit Fee"), "state download contains clause");

            HttpResponse<String> rst = http.send(
                HttpRequest.newBuilder(URI.create(base + "/api/reset")).POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString()
            );
            assertEq(200, rst.statusCode(), "reset 200");
            assertEq(false, Files.exists(statePath), "state.json deleted on reset");
            assertEq(false, Files.exists(reportPath), "report.md deleted on reset");
        } finally {
            server.stop();
            Files.deleteIfExists(reportPath);
            store.deleteIfExists();
            Files.deleteIfExists(tmp);
        }
    }

    private static void assertEq(Object expected, Object actual, String label) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(label + " | expected=" + expected + " actual=" + actual);
        }
    }

    private static void assertTrue(boolean cond, String label) {
        if (!cond) {
            throw new AssertionError("Expected true: " + label);
        }
    }
}
