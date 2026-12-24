package web;

import agents.AgentLogger;
import agents.AnalystAgent;
import agents.CriticAgent;
import agents.OrchestratorAgent;
import agents.SwarmRunner;
import agents.SynthesizerAgent;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import llm.GeminiClient;
import llm.LlmClient;
import state.ClauseState;
import state.Json;
import state.StateStore;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Embedded HTTP server for ClauseClear using com.sun.net.httpserver.HttpServer.
 * Provides paste/upload document input, Safe/Check/Risky traffic-light cards,
 * live multi-agent logs, pause/resume controls, and safe DOM-rendered report.md.
 */
public final class ClauseClearWebServer {

    @FunctionalInterface
    public interface ClientFactory {
        LlmClient create(ClauseState state, StateStore store, AgentLogger logger);
    }

    private static final int MAX_DOC_CHARS = 50_000;

    private final StateStore store;
    private final Path defaultReportPath;
    private final ClientFactory clientFactory;
    private final HttpServer server;
    private final ExecutorService httpExecutor;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean stopRequested = new AtomicBoolean(false);
    private volatile ClauseState activeState;
    private volatile String activeError = "";

    public ClauseClearWebServer(int port, StateStore store, Path defaultReportPath) {
        this(port, store, defaultReportPath, GeminiClient::new);
    }

    public ClauseClearWebServer(int port, StateStore store, Path defaultReportPath, ClientFactory clientFactory) {
        this.store = store;
        this.defaultReportPath = defaultReportPath;
        this.clientFactory = clientFactory;
        try {
            this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to bind web server on port " + port + ": " + e.getMessage(), e);
        }
        this.httpExecutor = Executors.newVirtualThreadPerTaskExecutor();
        this.server.setExecutor(httpExecutor);
        registerRoutes();
    }

    public int getPort() {
        return server.getAddress().getPort();
    }

    public void start() {
        server.start();
    }

    public void stop() {
        stopRequested.set(true);
        server.stop(0);
        httpExecutor.shutdownNow();
    }

    private void registerRoutes() {
        server.createContext("/", this::handleIndex);
        server.createContext("/api/state", this::handleState);
        server.createContext("/api/logs", this::handleLogs);
        server.createContext("/api/report", this::handleReport);
        server.createContext("/api/start", this::handleStart);
        server.createContext("/api/resume", this::handleResume);
        server.createContext("/api/stop", this::handleStop);
    }

    private void handleIndex(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, Map.of("error", "Method not allowed"));
            return;
        }
        if (!"/".equals(exchange.getRequestURI().getPath())) {
            sendJson(exchange, 404, Map.of("error", "Not found"));
            return;
        }
        byte[] bytes = INDEX_HTML.getBytes(StandardCharsets.UTF_8);
        addSecurityHeaders(exchange);
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private void handleState(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, Map.of("error", "Method not allowed"));
            return;
        }
        ClauseState state = currentState();
        Map<String, Object> payload = Json.object();
        payload.put("running", running.get());
        payload.put("stopRequested", stopRequested.get());
        payload.put("activeError", activeError);
        payload.put("hasApiKey", isApiKeyConfigured());
        if (state != null) {
            payload.put("state", state.toMap(false));
            payload.put("unfinished", state.isUnfinished());
        } else {
            payload.put("state", null);
            payload.put("unfinished", false);
        }
        sendJson(exchange, 200, payload);
    }

    private void handleLogs(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, Map.of("error", "Method not allowed"));
            return;
        }
        ClauseState state = currentState();
        Map<String, Object> payload = Json.object();
        payload.put("running", running.get());
        if (state != null) {
            Map<String, Object> snap = state.toMap(false);
            payload.put("status", snap.get("status"));
            payload.put("currentRound", snap.get("currentRound"));
            payload.put("logs", snap.get("logs"));
        } else {
            payload.put("status", "IDLE");
            payload.put("currentRound", 0);
            payload.put("logs", Json.array());
        }
        sendJson(exchange, 200, payload);
    }

    private void handleReport(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, Map.of("error", "Method not allowed"));
            return;
        }
        Path reportPath = resolveReportPath(currentState());
        Map<String, Object> payload = Json.object();
        payload.put("path", reportPath.getFileName().toString());
        if (Files.exists(reportPath)) {
            payload.put("exists", true);
            payload.put("markdown", Files.readString(reportPath, StandardCharsets.UTF_8));
        } else {
            payload.put("exists", false);
            payload.put("markdown", "");
        }
        sendJson(exchange, 200, payload);
    }

    private void handleStart(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, Map.of("error", "Method not allowed"));
            return;
        }
        String rawBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Map<String, Object> req;
        try {
            req = Json.parseObject(rawBody);
        } catch (RuntimeException e) {
            sendJson(exchange, 400, Map.of("error", "Invalid JSON body"));
            return;
        }
        String title = Json.asString(req, "title", "Student Document").trim();
        String text = Json.asString(req, "text", "").trim();
        if (text.isEmpty()) {
            sendJson(exchange, 400, Map.of("error", "Paste or upload a document before analyzing"));
            return;
        }
        if (text.length() > MAX_DOC_CHARS) {
            sendJson(exchange, 400, Map.of("error", "Document exceeds " + MAX_DOC_CHARS + " character limit"));
            return;
        }
        if (!running.compareAndSet(false, true)) {
            sendJson(exchange, 409, Map.of("error", "An analysis is already running"));
            return;
        }

        stopRequested.set(false);
        activeError = "";
        ClauseState state = ClauseState.createNew(title, text);
        state.setReportPath(defaultReportPath.toString());
        activeState = state;
        new AgentLogger(state).system("Web UI started review of \"" + state.getDocumentTitle() + "\" (" + text.length() + " chars)");
        store.save(state);
        launchWorker(state, defaultReportPath);
        sendJson(exchange, 202, Map.of("ok", true, "status", state.getStatus().name()));
    }

    private void handleResume(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, Map.of("error", "Method not allowed"));
            return;
        }
        if (!running.compareAndSet(false, true)) {
            sendJson(exchange, 409, Map.of("error", "An analysis is already running"));
            return;
        }
        Optional<ClauseState> saved = store.load();
        if (saved.isEmpty() || !saved.get().isUnfinished()) {
            running.set(false);
            sendJson(exchange, 400, Map.of("error", "No unfinished review found in state.json"));
            return;
        }
        stopRequested.set(false);
        activeError = "";
        ClauseState state = saved.get();
        activeState = state;
        Path reportPath = resolveReportPath(state);
        new AgentLogger(state).system("Web UI resumed saved review: " + state.formatProgressSummary());
        store.save(state);
        launchWorker(state, reportPath);
        sendJson(exchange, 202, Map.of("ok", true, "status", state.getStatus().name()));
    }

    private void handleStop(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, Map.of("error", "Method not allowed"));
            return;
        }
        stopRequested.set(true);
        sendJson(exchange, 200, Map.of("ok", true, "stopping", running.get()));
    }

    private void launchWorker(ClauseState state, Path reportPath) {
        Thread.ofPlatform().daemon(true).name("clauseclear-worker").start(() -> {
            try {
                AgentLogger logger = new AgentLogger(state);
                LlmClient llm = clientFactory.create(state, store, logger);
                SwarmRunner runner = new SwarmRunner(
                    new OrchestratorAgent(llm, logger, store),
                    new AnalystAgent(llm, logger),
                    new CriticAgent(llm, logger),
                    new SynthesizerAgent(llm, logger, store),
                    store,
                    logger,
                    stopRequested::get
                );
                runner.runAll(state, reportPath);
            } catch (Exception e) {
                activeError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                state.setLastError(activeError);
                try {
                    store.save(state);
                } catch (IOException ignored) {
                    // Best effort
                }
            } finally {
                running.set(false);
            }
        });
    }

    private ClauseState currentState() throws IOException {
        ClauseState mem = activeState;
        return mem != null ? mem : store.load().orElse(null);
    }

    private Path resolveReportPath(ClauseState state) {
        return (state != null && !state.getReportPath().isBlank()) ? Path.of(state.getReportPath()) : defaultReportPath;
    }

    private static boolean isApiKeyConfigured() {
        String key = System.getenv("GEMINI_API_KEY");
        return key != null && !key.isBlank();
    }

    private static void addSecurityHeaders(HttpExchange exchange) {
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set(
            "Content-Security-Policy",
            "default-src 'self'; style-src 'unsafe-inline'; script-src 'unsafe-inline'"
        );
    }

    private static void sendJson(HttpExchange exchange, int status, Map<String, Object> body) throws IOException {
        byte[] bytes = Json.stringifyCompact(body).getBytes(StandardCharsets.UTF_8);
        addSecurityHeaders(exchange);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static final String INDEX_HTML = """
        <!doctype html>
        <html lang="en">
        <head>
          <meta charset="utf-8">
          <meta name="viewport" content="width=device-width, initial-scale=1">
          <title>ClauseClear — Student Document Checker</title>
          <style>
            :root {
              color-scheme: dark;
              --bg: #0b0f14;
              --panel: #121821;
              --panel-alt: #0d121a;
              --border: #233044;
              --text: #e8eef6;
              --muted: #8ea0b8;
              --accent: #60a5fa;
              --safe: #34d399;
              --check: #fbbf24;
              --risky: #f87171;
              --purple: #a78bfa;
              --mono: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
              --sans: system-ui, -apple-system, "Segoe UI", Roboto, sans-serif;
            }
            * { box-sizing: border-box; }
            body { margin: 0; font-family: var(--sans); background: var(--bg); color: var(--text); line-height: 1.5; }
            header {
              display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 12px;
              padding: 16px 24px; border-bottom: 1px solid var(--border); background: var(--panel);
            }
            .brand { display: flex; flex-wrap: wrap; align-items: baseline; gap: 10px; }
            .brand h1 { margin: 0; font-size: 1.25rem; }
            .brand span { color: var(--muted); font-size: 0.85rem; }
            .pill {
              font-family: var(--mono); font-size: 0.78rem; padding: 4px 10px; border-radius: 999px;
              border: 1px solid var(--border); background: var(--panel-alt); color: var(--accent);
            }
            .pill.ok { color: var(--safe); border-color: rgba(52,211,153,.4); }
            .pill.live { color: var(--check); border-color: rgba(251,191,36,.4); }
            .disclaimer {
              font-size: 0.82rem; color: var(--muted); background: #161d29;
              border-bottom: 1px solid var(--border); padding: 8px 24px;
            }
            main { max-width: 1400px; margin: 0 auto; padding: 20px 24px 48px; display: grid; gap: 16px; }
            .panel { background: var(--panel); border: 1px solid var(--border); border-radius: 10px; padding: 16px; }
            .field { display: grid; gap: 6px; margin-bottom: 10px; }
            label { font-size: 0.82rem; color: var(--muted); }
            input[type="text"], textarea {
              width: 100%; background: var(--panel-alt); color: var(--text);
              border: 1px solid var(--border); border-radius: 8px; padding: 10px 12px; font-size: 0.92rem;
              font-family: var(--sans);
            }
            textarea { min-height: 150px; resize: vertical; font-family: var(--mono); font-size: 0.82rem; }
            .actions { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
            button, .file-btn {
              cursor: pointer; border-radius: 8px; border: 1px solid var(--border);
              padding: 9px 14px; font-weight: 600; font-size: 0.86rem; background: var(--panel-alt); color: var(--text);
            }
            button.primary { background: var(--accent); color: #081220; border-color: var(--accent); }
            button.danger { color: var(--risky); border-color: rgba(248,113,113,.35); }
            button:disabled { opacity: 0.45; cursor: not-allowed; }
            .file-btn input { display: none; }
            .error { color: var(--risky); font-family: var(--mono); font-size: 0.83rem; margin-top: 8px; }
            .metrics { display: grid; grid-template-columns: repeat(auto-fit, minmax(145px, 1fr)); gap: 10px; }
            .metric { background: var(--panel); border: 1px solid var(--border); border-radius: 10px; padding: 12px 14px; }
            .metric .label { font-size: 0.72rem; color: var(--muted); text-transform: uppercase; letter-spacing: .05em; }
            .metric .val { font-family: var(--mono); font-size: 1.35rem; font-variant-numeric: tabular-nums; margin-top: 2px; }
            .metric.safe .val { color: var(--safe); }
            .metric.check .val { color: var(--check); }
            .metric.risky .val { color: var(--risky); }
            .grid2 { display: grid; grid-template-columns: minmax(300px, .9fr) minmax(360px, 1.35fr); gap: 16px; }
            @media (max-width: 980px) { .grid2 { grid-template-columns: 1fr; } }
            .card { background: var(--panel); border: 1px solid var(--border); border-radius: 10px; display: flex; flex-direction: column; min-height: 280px; }
            .card h2 { margin: 0; padding: 12px 16px; font-size: 0.88rem; border-bottom: 1px solid var(--border); color: var(--muted); }
            .card-body { padding: 14px 16px; overflow: auto; }
            .logs { font-family: var(--mono); font-size: 0.78rem; max-height: 430px; display: flex; flex-direction: column; gap: 6px; }
            .log-row { display: flex; gap: 8px; align-items: baseline; }
            .log-t { color: var(--muted); flex-shrink: 0; }
            .log-a { font-weight: 700; min-width: 108px; flex-shrink: 0; }
            .a-Orchestrator { color: var(--purple); }
            .a-Analyst { color: var(--accent); }
            .a-Critic { color: var(--check); }
            .a-Synthesizer { color: var(--safe); }
            .a-System { color: var(--muted); }
            .clauses { display: grid; gap: 10px; max-height: 430px; overflow-y: auto; }
            .clause { border: 1px solid var(--border); border-radius: 8px; padding: 12px; background: var(--panel-alt); display: grid; gap: 6px; }
            .clause.RISKY { border-left: 3px solid var(--risky); }
            .clause.CHECK { border-left: 3px solid var(--check); }
            .clause.SAFE { border-left: 3px solid var(--safe); }
            .clause-head { display: flex; justify-content: space-between; gap: 8px; align-items: center; font-weight: 600; font-size: 0.92rem; }
            .badges { display: flex; gap: 6px; flex-shrink: 0; }
            .badge { font-family: var(--mono); font-size: 0.7rem; padding: 2px 7px; border-radius: 4px; border: 1px solid var(--border); }
            .badge.SAFE { color: var(--safe); border-color: rgba(52,211,153,.4); }
            .badge.CHECK { color: var(--check); border-color: rgba(251,191,36,.4); }
            .badge.RISKY { color: var(--risky); border-color: rgba(248,113,113,.4); }
            .clause-plain { font-size: 0.87rem; color: #dbe5f2; }
            .clause-q { margin: 2px 0 0; padding-left: 18px; font-size: 0.82rem; color: var(--muted); }
            .report { font-size: 0.92rem; max-height: 540px; overflow-y: auto; }
            .report h1, .report h2, .report h3 { margin-top: 1.05em; margin-bottom: 0.4em; line-height: 1.25; }
            .report h1 { font-size: 1.35rem; margin-top: 0; }
            .report h2 { font-size: 1.08rem; border-bottom: 1px solid var(--border); padding-bottom: 4px; }
            .report code { font-family: var(--mono); font-size: 0.84em; background: var(--panel-alt); padding: 1px 5px; border-radius: 4px; }
            .report table { width: 100%; border-collapse: collapse; margin: 10px 0; font-size: 0.84rem; }
            .report th, .report td { border: 1px solid var(--border); padding: 6px 8px; text-align: left; }
            .report th { background: var(--panel-alt); color: var(--muted); }
          </style>
        </head>
        <body>
          <header>
            <div class="brand">
              <h1>ClauseClear</h1>
              <span>Student Document Checker · Multi-Agent Swarm (Persistent state.json)</span>
            </div>
            <div id="statusPill" class="pill">IDLE</div>
          </header>
          <div class="disclaimer">
            Educational tool only — not formal legal advice. Always verify India-specific statutory and case-law citations in Irys or with a qualified lawyer before signing.
          </div>

          <main>
            <section class="panel" aria-label="Document input">
              <div class="field">
                <label for="titleInput">Document title</label>
                <input id="titleInput" type="text" placeholder="e.g., Summer Software Internship Offer Letter" />
              </div>
              <div class="field">
                <label for="docInput">Paste your internship offer, hostel agreement, or college form (or upload .txt / .md)</label>
                <textarea id="docInput" placeholder="Paste clauses here..."></textarea>
              </div>
              <div class="actions">
                <button id="startBtn" class="primary" type="button">Analyze Document</button>
                <button id="sampleBtn" type="button">Load Sample Internship Offer</button>
                <label class="file-btn">Upload .txt / .md<input id="fileInput" type="file" accept=".txt,.md,text/plain" /></label>
                <button id="resumeBtn" type="button" hidden>Resume Saved Run</button>
                <button id="stopBtn" class="danger" type="button" disabled>Pause After Step</button>
              </div>
              <div id="errorText" class="error" role="alert"></div>
            </section>

            <section class="metrics" aria-label="Traffic-light summary">
              <div class="metric safe"><div class="label">Safe</div><div id="mSafe" class="val">0</div></div>
              <div class="metric check"><div class="label">Check</div><div id="mCheck" class="val">0</div></div>
              <div class="metric risky"><div class="label">Risky</div><div id="mRisky" class="val">0</div></div>
              <div class="metric"><div class="label">Round</div><div id="mRound" class="val">0 / 3</div></div>
              <div class="metric"><div class="label">Cached Calls</div><div id="mCache" class="val">0</div></div>
            </section>

            <div class="grid2">
              <section class="card">
                <h2>Live Agent Logs</h2>
                <div id="logList" class="card-body logs" aria-live="polite"></div>
              </section>
              <section class="card">
                <h2>Clauses (Safe / Check / Risky)</h2>
                <div id="clauseList" class="card-body clauses"></div>
              </section>
            </div>

            <section class="card">
              <h2>Full Report (report.md)</h2>
              <div id="reportView" class="card-body report">No report generated yet.</div>
            </section>
          </main>

          <script>
            const SAMPLE_TITLE = "Sample Internship Offer Letter (India)";
            const SAMPLE_DOC = [
              "1. Stipend and Duration: The Intern will work for 12 weeks starting 1 June 2027 with a monthly stipend of Rs 15,000 paid by the 5th of the following month.",
              "2. Mentorship and Certificate: The Intern will be paired with a senior mentor, receive a weekly learning check-in, and get a completion certificate upon finishing the internship.",
              "3. Exit Penalty / Training Bond: If the Intern leaves for any reason before completing 12 weeks, including exams or health issues, the Intern must immediately pay Rs 50,000 as liquidated damages.",
              "4. Post-Internship Non-Compete: For two (2) years after leaving the Company, the Intern shall not join, intern with, or freelance for any software, SaaS, or AI company anywhere in India.",
              "5. Ownership of Personal Projects: All code, designs, hackathon submissions, and college projects created by the Intern during the internship period — even on personal laptops and weekends — belong exclusively to the Company.",
              "6. Unilateral Termination Without Pay: The Company may terminate this internship at any time without notice, without giving a reason, and may withhold any unpaid stipend for the completed days."
            ].join("\\n\\n");

            const els = {
              pill: document.getElementById("statusPill"),
              title: document.getElementById("titleInput"),
              doc: document.getElementById("docInput"),
              file: document.getElementById("fileInput"),
              sample: document.getElementById("sampleBtn"),
              start: document.getElementById("startBtn"),
              resume: document.getElementById("resumeBtn"),
              stop: document.getElementById("stopBtn"),
              err: document.getElementById("errorText"),
              mSafe: document.getElementById("mSafe"),
              mCheck: document.getElementById("mCheck"),
              mRisky: document.getElementById("mRisky"),
              mRound: document.getElementById("mRound"),
              mCache: document.getElementById("mCache"),
              logs: document.getElementById("logList"),
              clauses: document.getElementById("clauseList"),
              report: document.getElementById("reportView")
            };

            let lastLogKey = "";
            let lastReportText = null;

            function makeEl(tag, cls, text) {
              const el = document.createElement(tag);
              if (cls) el.className = cls;
              if (text !== undefined) el.textContent = text;
              return el;
            }

            function appendInline(parent, text) {
              const parts = text.split(/(`[^`]+`|\\*\\*[^*]+\\*\\*)/g);
              for (const part of parts) {
                if (part.startsWith("`") && part.endsWith("`") && part.length >= 2) {
                  parent.appendChild(makeEl("code", "", part.slice(1, -1)));
                } else if (part.startsWith("**") && part.endsWith("**") && part.length >= 4) {
                  parent.appendChild(makeEl("strong", "", part.slice(2, -2)));
                } else if (part) {
                  parent.appendChild(document.createTextNode(part));
                }
              }
            }

            function renderMarkdownSafe(container, md) {
              container.textContent = "";
              if (!md || !md.trim()) {
                container.textContent = "No report generated yet.";
                return;
              }
              const lines = md.split(/\\r?\\n/);
              let list = null;
              let table = null;
              for (const raw of lines) {
                const line = raw.trimEnd();
                if (line.startsWith("|") && line.endsWith("|")) {
                  if (/^\\|[\\s\\-:|]+\\|$/.test(line.trim())) continue;
                  list = null;
                  if (!table) { table = makeEl("table"); container.appendChild(table); }
                  const tr = makeEl("tr");
                  const tag = table.children.length === 0 ? "th" : "td";
                  for (const cellText of line.slice(1, -1).split("|")) {
                    const cell = makeEl(tag);
                    appendInline(cell, cellText.trim());
                    tr.appendChild(cell);
                  }
                  table.appendChild(tr);
                  continue;
                }
                table = null;
                if (!line.trim()) { list = null; continue; }
                if (line.startsWith("---")) { list = null; container.appendChild(makeEl("hr")); continue; }
                if (line.startsWith("### ")) { list = null; container.appendChild(makeEl("h3", "", line.slice(4))); continue; }
                if (line.startsWith("## ")) { list = null; container.appendChild(makeEl("h2", "", line.slice(3))); continue; }
                if (line.startsWith("# ")) { list = null; container.appendChild(makeEl("h1", "", line.slice(2))); continue; }
                if (/^[-*] /.test(line) || /^\\d+\\. /.test(line)) {
                  const tag = /^\\d+\\. /.test(line) ? "ol" : "ul";
                  if (!list || list.tagName.toLowerCase() !== tag) { list = makeEl(tag); container.appendChild(list); }
                  const li = makeEl("li");
                  appendInline(li, line.replace(/^([-*]|\\d+\\.) /, ""));
                  list.appendChild(li);
                  continue;
                }
                list = null;
                const p = makeEl("p");
                appendInline(p, line);
                container.appendChild(p);
              }
            }

            async function postJson(url, body) {
              const res = await fetch(url, {
                method: "POST",
                headers: { "Content-Type": "application/json" },
                body: JSON.stringify(body || {})
              });
              const data = await res.json();
              if (!res.ok) throw new Error(data.error || ("HTTP " + res.status));
              return data;
            }

            els.sample.addEventListener("click", () => {
              els.title.value = SAMPLE_TITLE;
              els.doc.value = SAMPLE_DOC;
              els.err.textContent = "";
            });

            els.file.addEventListener("change", () => {
              const file = els.file.files && els.file.files[0];
              if (!file) return;
              els.title.value = file.name.replace(/\\.(txt|md)$/i, "");
              const reader = new FileReader();
              reader.onload = () => { els.doc.value = String(reader.result || ""); };
              reader.readAsText(file);
            });

            els.start.addEventListener("click", async () => {
              els.err.textContent = "";
              try {
                await postJson("/api/start", { title: els.title.value, text: els.doc.value });
                await refresh();
              } catch (e) {
                els.err.textContent = e.message;
              }
            });

            els.resume.addEventListener("click", async () => {
              els.err.textContent = "";
              try { await postJson("/api/resume", {}); await refresh(); }
              catch (e) { els.err.textContent = e.message; }
            });

            els.stop.addEventListener("click", async () => {
              els.err.textContent = "";
              try { await postJson("/api/stop", {}); await refresh(); }
              catch (e) { els.err.textContent = e.message; }
            });

            function latestByClause(items) {
              const map = new Map();
              for (const it of (items || [])) {
                const prev = map.get(it.clauseId);
                if (!prev || it.round >= prev.round) map.set(it.clauseId, it);
              }
              return map;
            }

            async function refresh() {
              try {
                const res = await fetch("/api/state");
                const payload = await res.json();
                const s = payload.state;
                const isRunning = !!payload.running;

                els.start.disabled = isRunning;
                els.stop.disabled = !isRunning;
                els.resume.hidden = isRunning || !payload.unfinished;

                els.pill.textContent = s ? (isRunning ? s.status + " (LIVE)" : s.status) : "IDLE";
                els.pill.className = "pill" + (s && s.status === "COMPLETED" ? " ok" : (isRunning ? " live" : ""));

                const errMsg = payload.activeError || (s && s.lastError) || "";
                if (errMsg) els.err.textContent = errMsg;
                else if (!payload.hasApiKey && !isRunning) els.err.textContent = "Note: GEMINI_API_KEY is not set in the server environment.";

                if (s) {
                  const counts = s.ratingCounts || {};
                  els.mSafe.textContent = String(counts.SAFE || 0);
                  els.mCheck.textContent = String(counts.CHECK || 0);
                  els.mRisky.textContent = String(counts.RISKY || 0);
                  els.mRound.textContent = s.currentRound + " / " + s.maxRounds;
                  els.mCache.textContent = String(s.cacheEntries || 0);

                  const logs = s.logs || [];
                  const lastTs = logs.length ? (logs[logs.length - 1].timestamp || "") : "";
                  const logKey = s.documentTitle + ":" + logs.length + ":" + lastTs;
                  if (logKey !== lastLogKey) {
                    lastLogKey = logKey;
                    els.logs.textContent = "";
                    for (const entry of logs) {
                      const row = makeEl("div", "log-row");
                      row.appendChild(makeEl("span", "log-t", (entry.timestamp || "").slice(11, 19)));
                      row.appendChild(makeEl("span", "log-a a-" + entry.agent, "[" + entry.agent + "]"));
                      row.appendChild(makeEl("span", "", entry.message));
                      els.logs.appendChild(row);
                    }
                    els.logs.scrollTop = els.logs.scrollHeight;
                  }

                  const analyses = latestByClause(s.analyses);
                  const critics = latestByClause(s.criticNotes);
                  els.clauses.textContent = "";
                  for (const c of (s.clauses || [])) {
                    const a = analyses.get(c.id);
                    const n = critics.get(c.id);
                    const rating = a ? a.rating : "";
                    const card = makeEl("div", "clause " + rating);
                    const head = makeEl("div", "clause-head");
                    head.appendChild(makeEl("span", "", c.id + ". " + c.heading));
                    const badges = makeEl("div", "badges");
                    if (rating) badges.appendChild(makeEl("span", "badge " + rating, rating));
                    if (n) badges.appendChild(makeEl("span", "badge", "Critic: " + n.verdict));
                    head.appendChild(badges);
                    card.appendChild(head);
                    if (a) {
                      card.appendChild(makeEl("div", "clause-plain", a.plainExplanation));
                      if (a.questionsToAsk && a.questionsToAsk.length) {
                        const ul = makeEl("ul", "clause-q");
                        for (const q of a.questionsToAsk) ul.appendChild(makeEl("li", "", "Ask: " + q));
                        card.appendChild(ul);
                      }
                    } else {
                      card.appendChild(makeEl("div", "clause-plain", c.excerpt.slice(0, 140) + (c.excerpt.length > 140 ? "..." : "")));
                    }
                    els.clauses.appendChild(card);
                  }
                }

                const repRes = await fetch("/api/report");
                const rep = await repRes.json();
                if (rep.exists && rep.markdown !== lastReportText) {
                  lastReportText = rep.markdown;
                  renderMarkdownSafe(els.report, rep.markdown);
                } else if (!rep.exists && lastReportText !== "") {
                  lastReportText = "";
                  renderMarkdownSafe(els.report, "");
                }
              } catch (e) {
                els.err.textContent = "Polling error: " + e.message;
              }
            }

            refresh();
            setInterval(refresh, 1200);
          </script>
        </body>
        </html>
        """;
}
