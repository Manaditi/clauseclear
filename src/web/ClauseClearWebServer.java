package web;

import agents.AgentLogger;
import agents.AnalystAgent;
import agents.CriticAgent;
import agents.OrchestratorAgent;
import agents.SwarmRunner;
import agents.SynthesizerAgent;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import llm.FallbackLlmClient;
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
 * Serves an editorial, traffic-light student document checker UI with:
 * - Drag-and-drop / file upload / paste / one-click sample internship offer
 * - Live pipeline stepper, Safe/Check/Risky stacked risk bar, and filterable clause cards
 * - Copyable negotiation questions, Critic audit drawers, and Irys verification checklists
 * - Filterable live agent log stream, formatted report.md viewer, and state.json download
 * - Safe Start, Resume, Pause After Step, and Reset controls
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
        this("127.0.0.1", port, store, defaultReportPath, FallbackLlmClient::new);
    }

    public ClauseClearWebServer(String host, int port, StateStore store, Path defaultReportPath) {
        this(host, port, store, defaultReportPath, FallbackLlmClient::new);
    }

    public ClauseClearWebServer(int port, StateStore store, Path defaultReportPath, ClientFactory clientFactory) {
        this("127.0.0.1", port, store, defaultReportPath, clientFactory);
    }

    public ClauseClearWebServer(String host, int port, StateStore store, Path defaultReportPath, ClientFactory clientFactory) {
        this.store = store;
        this.defaultReportPath = defaultReportPath;
        this.clientFactory = clientFactory;
        String bindHost = (host == null || host.isBlank()) ? "127.0.0.1" : host.trim();
        try {
            this.server = HttpServer.create(new InetSocketAddress(bindHost, port), 0);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to bind web server on " + bindHost + ":" + port + ": " + e.getMessage(), e);
        }
        this.httpExecutor = Executors.newVirtualThreadPerTaskExecutor();
        this.server.setExecutor(httpExecutor);
        registerRoutes();
    }

    public String getHost() {
        return server.getAddress().getHostString();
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
        server.createContext("/health", this::handleHealth);
        server.createContext("/api/state", this::handleState);
        server.createContext("/api/state/download", this::handleStateDownload);
        server.createContext("/api/logs", this::handleLogs);
        server.createContext("/api/report", this::handleReport);
        server.createContext("/api/report/download", this::handleReportDownload);
        server.createContext("/api/start", this::handleStart);
        server.createContext("/api/resume", this::handleResume);
        server.createContext("/api/stop", this::handleStop);
        server.createContext("/api/reset", this::handleReset);
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, Map.of("error", "Method not allowed"));
            return;
        }
        Map<String, Object> body = Json.object();
        body.put("status", "ok");
        body.put("geminiKeyPresent", isApiKeyConfigured());
        sendJson(exchange, 200, body);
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
        payload.put("activeError", sanitizeVisitorError(activeError));
        payload.put("geminiKeyPresent", isApiKeyConfigured());
        payload.put("defaultMode", isApiKeyConfigured() ? FallbackLlmClient.MODE_GEMINI : FallbackLlmClient.MODE_OFFLINE);
        payload.put("stateFile", store.getStatePath().getFileName().toString());
        if (state != null) {
            Map<String, Object> snap = state.toMap(false);
            snap.put("lastError", sanitizeVisitorError(Json.asString(snap, "lastError", "")));
            payload.put("state", snap);
            payload.put("unfinished", state.isUnfinished());
        } else {
            payload.put("state", null);
            payload.put("unfinished", false);
        }
        sendJson(exchange, 200, payload);
    }

    private void handleStateDownload(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, Map.of("error", "Method not allowed"));
            return;
        }
        if (!store.exists()) {
            sendJson(exchange, 404, Map.of("error", "No state.json file yet"));
            return;
        }
        byte[] bytes = Files.readAllBytes(store.getStatePath());
        addSecurityHeaders(exchange);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"state.json\"");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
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

    private void handleReportDownload(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, Map.of("error", "Method not allowed"));
            return;
        }
        Path reportPath = resolveReportPath(currentState());
        if (!Files.exists(reportPath)) {
            sendJson(exchange, 404, Map.of("error", "No report.md file yet"));
            return;
        }
        byte[] bytes = Files.readAllBytes(reportPath);
        addSecurityHeaders(exchange);
        exchange.getResponseHeaders().set("Content-Type", "text/markdown; charset=utf-8");
        exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"report.md\"");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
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
        Files.deleteIfExists(defaultReportPath);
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

    private void handleReset(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, Map.of("error", "Method not allowed"));
            return;
        }
        if (running.get()) {
            sendJson(exchange, 409, Map.of("error", "Pause the running review before resetting"));
            return;
        }
        Path reportPath = resolveReportPath(currentState());
        activeState = null;
        activeError = "";
        stopRequested.set(false);
        store.deleteIfExists();
        Files.deleteIfExists(reportPath);
        Files.deleteIfExists(defaultReportPath);
        sendJson(exchange, 200, Map.of("ok", true));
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
                String raw = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                System.err.println("[Server] Analysis error: " + raw);
                activeError = sanitizeVisitorError(raw);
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

    private static String sanitizeVisitorError(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String lower = raw.toLowerCase();
        if (lower.contains("gemini_api_key") || lower.contains("api key") || lower.contains("api_key")) {
            return "";
        }
        return raw;
    }

    private static void addSecurityHeaders(HttpExchange exchange) {
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set(
            "Content-Security-Policy",
            "default-src 'self'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src 'self' data:"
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
        <html lang="en" data-theme="light">
        <head>
          <meta charset="utf-8">
          <meta name="viewport" content="width=device-width, initial-scale=1">
          <link rel="icon" type="image/svg+xml" href="data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 128 128'%3E%3Crect x='4' y='4' width='120' height='120' rx='28' fill='%231d3557'/%3E%3Cpath d='M64 24 34 36v26c0 20.5 12.8 38.6 30 43.2 17.2-4.6 30-22.7 30-43.2V36L64 24z' fill='none' stroke='%23fff' stroke-width='6.5' stroke-linejoin='round'/%3E%3Cpath d='m49 62 11 11 21-22' fill='none' stroke='%2334d399' stroke-width='7.5' stroke-linecap='round' stroke-linejoin='round'/%3E%3Ccircle cx='52' cy='86' r='3.6' fill='%2334d399'/%3E%3Ccircle cx='64' cy='86' r='3.6' fill='%23fbbf24'/%3E%3Ccircle cx='76' cy='86' r='3.6' fill='%23f87171'/%3E%3C/svg%3E">
          <title>ClauseClear — Student Document Checker</title>
          <style>
            :root {
              color-scheme: light;
              --bg: #f6f4ef;
              --surface: #ffffff;
              --surface-2: #f1eee7;
              --border: #e1dbd0;
              --border-strong: #cfc7b8;
              --ink: #161b22;
              --muted: #5a6472;
              --subtle: #788292;
              --primary: #1d3557;
              --primary-hover: #162943;
              --primary-ink: #ffffff;
              --accent-soft: #eaf0f8;
              --safe: #0f766e;
              --safe-bg: #ecfdf5;
              --safe-border: #a7f3d0;
              --check: #b45309;
              --check-bg: #fffbeb;
              --check-border: #fde68a;
              --risky: #b91c1c;
              --risky-bg: #fef2f2;
              --risky-border: #fecaca;
              --purple: #6d28d9;
              --blue: #1d4ed8;
              --shadow: 0 1px 2px rgba(20, 24, 31, 0.04), 0 6px 20px rgba(20, 24, 31, 0.03);
              --radius: 14px;
              --radius-sm: 9px;
              --sans: system-ui, -apple-system, "Segoe UI", Roboto, "Helvetica Neue", Arial, sans-serif;
              --serif: Georgia, "Iowan Old Style", "Palatino Linotype", serif;
              --mono: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
            }
            html[data-theme="dark"] {
              color-scheme: dark;
              --bg: #0c1016;
              --surface: #131923;
              --surface-2: #0f141d;
              --border: #253143;
              --border-strong: #36455d;
              --ink: #e8eef6;
              --muted: #98a6ba;
              --subtle: #74839a;
              --primary: #60a5fa;
              --primary-hover: #7db7fb;
              --primary-ink: #071322;
              --accent-soft: rgba(96, 165, 250, 0.14);
              --safe: #34d399;
              --safe-bg: rgba(52, 211, 153, 0.11);
              --safe-border: rgba(52, 211, 153, 0.35);
              --check: #fbbf24;
              --check-bg: rgba(251, 191, 36, 0.11);
              --check-border: rgba(251, 191, 36, 0.35);
              --risky: #f87171;
              --risky-bg: rgba(248, 113, 113, 0.11);
              --risky-border: rgba(248, 113, 113, 0.35);
              --purple: #c4b5fd;
              --blue: #93c5fd;
              --shadow: 0 2px 10px rgba(0, 0, 0, 0.32);
            }
            * { box-sizing: border-box; }
            html, body { margin: 0; padding: 0; }
            body {
              font-family: var(--sans);
              background: var(--bg);
              color: var(--ink);
              line-height: 1.5;
              -webkit-font-smoothing: antialiased;
            }
            .topbar {
              position: sticky;
              top: 0;
              z-index: 20;
              background: var(--surface);
              border-bottom: 1px solid var(--border);
              backdrop-filter: blur(8px);
            }
            .topbar-inner {
              max-width: 1460px;
              margin: 0 auto;
              padding: 12px 24px;
              display: flex;
              flex-wrap: wrap;
              align-items: center;
              justify-content: space-between;
              gap: 12px;
            }
            .brand {
              display: flex;
              align-items: center;
              gap: 12px;
            }
            .brand-mark {
              width: 36px;
              height: 36px;
              border-radius: 10px;
              background: var(--primary);
              color: var(--primary-ink);
              display: grid;
              place-items: center;
              flex-shrink: 0;
            }
            .brand-title {
              font-family: var(--serif);
              font-size: 1.28rem;
              font-weight: 700;
              letter-spacing: -0.02em;
              line-height: 1.1;
            }
            .brand-sub {
              font-size: 0.78rem;
              color: var(--muted);
              margin-top: 2px;
            }
            .topbar-right {
              display: flex;
              align-items: center;
              gap: 10px;
            }
            .status-pill {
              display: inline-flex;
              align-items: center;
              gap: 7px;
              font-family: var(--mono);
              font-size: 0.74rem;
              font-weight: 600;
              padding: 5px 11px;
              border-radius: 999px;
              border: 1px solid var(--border);
              background: var(--surface-2);
              color: var(--muted);
            }
            .status-dot {
              width: 7px;
              height: 7px;
              border-radius: 50%;
              background: var(--subtle);
            }
            .status-pill.live {
              color: var(--check);
              background: var(--check-bg);
              border-color: var(--check-border);
            }
            .status-pill.live .status-dot {
              background: var(--check);
              animation: pulse 1.3s ease-in-out infinite;
            }
            .status-pill.done {
              color: var(--safe);
              background: var(--safe-bg);
              border-color: var(--safe-border);
            }
            .status-pill.done .status-dot { background: var(--safe); }
            @keyframes pulse {
              0%, 100% { opacity: 1; transform: scale(1); }
              50% { opacity: 0.45; transform: scale(0.85); }
            }
            .disclaimer-strip {
              background: var(--surface-2);
              border-bottom: 1px solid var(--border);
              font-size: 0.78rem;
              color: var(--muted);
            }
            .disclaimer-inner {
              max-width: 1460px;
              margin: 0 auto;
              padding: 7px 24px;
              display: flex;
              flex-wrap: wrap;
              align-items: center;
              justify-content: space-between;
              gap: 8px;
            }
            .shell {
              max-width: 1460px;
              margin: 0 auto;
              padding: 20px 24px 48px;
              display: grid;
              grid-template-columns: minmax(320px, 400px) minmax(0, 1fr);
              gap: 20px;
              align-items: start;
            }
            @media (max-width: 1020px) {
              .shell { grid-template-columns: 1fr; padding: 16px; }
              .topbar-inner, .disclaimer-inner { padding-left: 16px; padding-right: 16px; }
            }
            .card {
              background: var(--surface);
              border: 1px solid var(--border);
              border-radius: var(--radius);
              box-shadow: var(--shadow);
            }
            .input-panel {
              position: sticky;
              top: 78px;
              padding: 18px;
              display: grid;
              gap: 14px;
            }
            @media (max-width: 1020px) { .input-panel { position: static; } }
            .panel-head {
              display: flex;
              align-items: center;
              justify-content: space-between;
              gap: 8px;
            }
            .panel-title {
              font-size: 0.92rem;
              font-weight: 700;
              margin: 0;
            }
            .field { display: grid; gap: 5px; }
            .field-row {
              display: flex;
              justify-content: space-between;
              align-items: center;
              gap: 8px;
            }
            label { font-size: 0.78rem; font-weight: 600; color: var(--muted); }
            .char-count { font-family: var(--mono); font-size: 0.72rem; color: var(--subtle); }
            input[type="text"], textarea {
              width: 100%;
              border: 1px solid var(--border);
              border-radius: var(--radius-sm);
              background: var(--surface-2);
              color: var(--ink);
              padding: 9px 11px;
              font-family: var(--sans);
              font-size: 0.88rem;
              transition: border-color 0.15s, box-shadow 0.15s;
            }
            textarea {
              min-height: 210px;
              resize: vertical;
              font-family: var(--mono);
              font-size: 0.77rem;
              line-height: 1.5;
            }
            input[type="text"]:focus, textarea:focus {
              outline: none;
              border-color: var(--primary);
              box-shadow: 0 0 0 3px var(--accent-soft);
            }
            .dropzone {
              border: 1.5px dashed var(--border-strong);
              border-radius: var(--radius-sm);
              padding: 12px;
              background: var(--surface-2);
              display: flex;
              align-items: center;
              justify-content: space-between;
              gap: 10px;
              font-size: 0.8rem;
              color: var(--muted);
              cursor: pointer;
              transition: border-color 0.15s, background 0.15s;
            }
            .dropzone:hover, .dropzone.drag {
              border-color: var(--primary);
              background: var(--accent-soft);
              color: var(--ink);
            }
            .dropzone input { display: none; }
            .dropzone strong { color: var(--ink); font-weight: 600; }
            .btn-stack { display: grid; gap: 8px; }
            .btn-row { display: flex; flex-wrap: wrap; gap: 8px; }
            button {
              font-family: var(--sans);
              cursor: pointer;
              border-radius: var(--radius-sm);
              border: 1px solid var(--border);
              background: var(--surface);
              color: var(--ink);
              font-size: 0.83rem;
              font-weight: 600;
              padding: 9px 13px;
              transition: background 0.15s, border-color 0.15s, opacity 0.15s;
            }
            button:hover:not(:disabled) { background: var(--surface-2); border-color: var(--border-strong); }
            button:disabled { opacity: 0.45; cursor: not-allowed; }
            button.primary {
              background: var(--primary);
              border-color: var(--primary);
              color: var(--primary-ink);
              padding: 11px 14px;
              font-size: 0.88rem;
            }
            button.primary:hover:not(:disabled) { background: var(--primary-hover); }
            button.ghost { padding: 5px 10px; font-size: 0.76rem; color: var(--muted); }
            button.warn { color: var(--check); border-color: var(--check-border); background: var(--check-bg); }
            button.danger { color: var(--risky); border-color: var(--risky-border); background: var(--risky-bg); }
            .alert {
              font-size: 0.8rem;
              padding: 9px 11px;
              border-radius: var(--radius-sm);
              border: 1px solid var(--risky-border);
              background: var(--risky-bg);
              color: var(--risky);
              font-family: var(--mono);
              word-break: break-word;
            }
            .alert.info {
              border-color: var(--check-border);
              background: var(--check-bg);
              color: var(--check);
              font-family: var(--sans);
            }
            .main-col { display: grid; gap: 16px; min-width: 0; }
            .stepper {
              padding: 14px 18px;
              display: grid;
              grid-template-columns: repeat(4, 1fr);
              gap: 10px;
            }
            @media (max-width: 640px) { .stepper { grid-template-columns: repeat(2, 1fr); } }
            .step {
              display: flex;
              align-items: center;
              gap: 9px;
              padding: 8px 10px;
              border-radius: var(--radius-sm);
              border: 1px solid var(--border);
              background: var(--surface-2);
              font-size: 0.79rem;
              color: var(--muted);
            }
            .step-num {
              width: 22px;
              height: 22px;
              border-radius: 50%;
              display: grid;
              place-items: center;
              font-family: var(--mono);
              font-size: 0.72rem;
              font-weight: 700;
              border: 1px solid var(--border-strong);
              background: var(--surface);
              flex-shrink: 0;
            }
            .step.active {
              border-color: var(--primary);
              background: var(--accent-soft);
              color: var(--ink);
              font-weight: 600;
            }
            .step.active .step-num {
              border-color: var(--primary);
              background: var(--primary);
              color: var(--primary-ink);
            }
            .step.done {
              border-color: var(--safe-border);
              background: var(--safe-bg);
              color: var(--safe);
            }
            .step.done .step-num {
              border-color: var(--safe);
              background: var(--safe);
              color: #ffffff;
            }
            .summary-card { padding: 16px 18px; display: grid; gap: 14px; }
            .metrics {
              display: grid;
              grid-template-columns: repeat(5, minmax(0, 1fr));
              gap: 10px;
            }
            @media (max-width: 720px) { .metrics { grid-template-columns: repeat(2, 1fr); } }
            .metric {
              border: 1px solid var(--border);
              border-radius: var(--radius-sm);
              padding: 11px 13px;
              background: var(--surface-2);
            }
            .metric .label {
              font-size: 0.7rem;
              font-weight: 700;
              text-transform: uppercase;
              letter-spacing: 0.06em;
              color: var(--muted);
            }
            .metric .val {
              font-family: var(--mono);
              font-size: 1.5rem;
              font-weight: 700;
              font-variant-numeric: tabular-nums;
              margin-top: 2px;
              line-height: 1.15;
            }
            .metric.safe { background: var(--safe-bg); border-color: var(--safe-border); }
            .metric.safe .val, .metric.safe .label { color: var(--safe); }
            .metric.check { background: var(--check-bg); border-color: var(--check-border); }
            .metric.check .val, .metric.check .label { color: var(--check); }
            .metric.risky { background: var(--risky-bg); border-color: var(--risky-border); }
            .metric.risky .val, .metric.risky .label { color: var(--risky); }
            .risk-bar-wrap { display: grid; gap: 5px; }
            .risk-bar-meta {
              display: flex;
              justify-content: space-between;
              font-size: 0.75rem;
              color: var(--muted);
            }
            .risk-bar {
              height: 10px;
              border-radius: 999px;
              background: var(--surface-2);
              border: 1px solid var(--border);
              overflow: hidden;
              display: flex;
            }
            .seg-safe { background: var(--safe); transition: width 0.3s ease; }
            .seg-check { background: var(--check); transition: width 0.3s ease; }
            .seg-risky { background: var(--risky); transition: width 0.3s ease; }
            .workspace { overflow: hidden; }
            .tabs {
              display: flex;
              flex-wrap: wrap;
              align-items: center;
              justify-content: space-between;
              gap: 8px;
              padding: 0 18px;
              border-bottom: 1px solid var(--border);
              background: var(--surface);
            }
            .tablist { display: flex; gap: 4px; overflow-x: auto; }
            .tab {
              border: none;
              border-radius: 0;
              background: transparent;
              color: var(--muted);
              padding: 13px 13px;
              font-size: 0.83rem;
              font-weight: 600;
              white-space: nowrap;
              flex-shrink: 0;
              border-bottom: 2px solid transparent;
            }
            .tab:hover:not(:disabled) { background: transparent; color: var(--ink); border-color: transparent; }
            .tab[aria-selected="true"] {
              color: var(--primary);
              border-bottom-color: var(--primary);
            }
            .tab-count {
              font-family: var(--mono);
              font-size: 0.71rem;
              margin-left: 5px;
              padding: 1px 6px;
              border-radius: 999px;
              background: var(--surface-2);
              color: var(--muted);
            }
            .tab-body { padding: 18px; min-height: 360px; }
            .toolbar {
              display: flex;
              flex-wrap: wrap;
              align-items: center;
              justify-content: space-between;
              gap: 8px;
              margin-bottom: 14px;
            }
            .filter-group { display: flex; flex-wrap: wrap; gap: 6px; }
            .chip {
              font-size: 0.76rem;
              padding: 5px 11px;
              border-radius: 999px;
              border: 1px solid var(--border);
              background: var(--surface-2);
              color: var(--muted);
            }
            .chip.active {
              background: var(--primary);
              border-color: var(--primary);
              color: var(--primary-ink);
            }
            .chip.active.f-RISKY { background: var(--risky); border-color: var(--risky); color: #fff; }
            .chip.active.f-CHECK { background: var(--check); border-color: var(--check); color: #fff; }
            .chip.active.f-SAFE { background: var(--safe); border-color: var(--safe); color: #fff; }
            .clause-list { display: grid; gap: 12px; }
            .clause-card {
              border: 1px solid var(--border);
              border-left-width: 4px;
              border-radius: var(--radius-sm);
              background: var(--surface);
              padding: 14px 16px;
              display: grid;
              gap: 10px;
            }
            .clause-card.RISKY { border-left-color: var(--risky); }
            .clause-card.CHECK { border-left-color: var(--check); }
            .clause-card.SAFE { border-left-color: var(--safe); }
            .clause-top {
              display: flex;
              flex-wrap: wrap;
              align-items: flex-start;
              justify-content: space-between;
              gap: 8px;
            }
            .clause-heading {
              font-family: var(--serif);
              font-size: 1.04rem;
              font-weight: 700;
              margin: 0;
            }
            .badge-row { display: flex; flex-wrap: wrap; gap: 6px; }
            .badge {
              font-family: var(--mono);
              font-size: 0.69rem;
              font-weight: 700;
              padding: 2px 8px;
              border-radius: 999px;
              border: 1px solid var(--border);
              background: var(--surface-2);
              color: var(--muted);
            }
            .badge.SAFE { color: var(--safe); background: var(--safe-bg); border-color: var(--safe-border); }
            .badge.CHECK { color: var(--check); background: var(--check-bg); border-color: var(--check-border); }
            .badge.RISKY { color: var(--risky); background: var(--risky-bg); border-color: var(--risky-border); }
            .badge.PASS { color: var(--safe); background: var(--safe-bg); border-color: var(--safe-border); }
            .badge.NEEDS_REVISION { color: var(--check); background: var(--check-bg); border-color: var(--check-border); }
            .clause-plain { font-size: 0.92rem; color: var(--ink); margin: 0; }
            .clause-why { font-size: 0.84rem; color: var(--muted); margin: 0; }
            .india-note {
              font-size: 0.8rem;
              padding: 8px 10px;
              border-radius: var(--radius-sm);
              background: var(--accent-soft);
              color: var(--ink);
              border: 1px solid var(--border);
            }
            .q-list { display: grid; gap: 6px; }
            .q-item {
              display: flex;
              align-items: flex-start;
              justify-content: space-between;
              gap: 10px;
              font-size: 0.83rem;
              padding: 7px 10px;
              border-radius: var(--radius-sm);
              background: var(--surface-2);
              border: 1px solid var(--border);
            }
            .q-item button { padding: 3px 8px; font-size: 0.72rem; flex-shrink: 0; }
            .irys-tags { display: flex; flex-wrap: wrap; gap: 6px; }
            .irys-tag {
              font-size: 0.74rem;
              padding: 3px 9px;
              border-radius: 6px;
              border: 1px solid var(--border-strong);
              color: var(--muted);
              background: var(--surface);
            }
            details {
              border-top: 1px dashed var(--border);
              padding-top: 8px;
              font-size: 0.8rem;
              color: var(--muted);
            }
            details summary {
              cursor: pointer;
              font-weight: 600;
              color: var(--muted);
              user-select: none;
            }
            .excerpt {
              margin: 8px 0 0;
              padding: 9px 11px;
              border-radius: var(--radius-sm);
              background: var(--surface-2);
              border-left: 3px solid var(--border-strong);
              font-family: var(--mono);
              font-size: 0.76rem;
              white-space: pre-wrap;
              color: var(--ink);
            }
            .critic-box {
              margin-top: 8px;
              padding: 8px 10px;
              border-radius: var(--radius-sm);
              background: var(--check-bg);
              border: 1px solid var(--check-border);
              color: var(--ink);
            }
            .log-feed {
              font-family: var(--mono);
              font-size: 0.78rem;
              max-height: 500px;
              overflow-y: auto;
              border: 1px solid var(--border);
              border-radius: var(--radius-sm);
              background: var(--surface-2);
              padding: 10px 12px;
              display: grid;
              gap: 6px;
            }
            .log-line {
              display: grid;
              grid-template-columns: 64px 112px minmax(0, 1fr);
              gap: 8px;
              align-items: baseline;
            }
            @media (max-width: 640px) {
              .log-line { grid-template-columns: 1fr; gap: 1px; padding-bottom: 6px; border-bottom: 1px dashed var(--border); }
            }
            .log-t { color: var(--subtle); }
            .log-a { font-weight: 700; }
            .a-Orchestrator { color: var(--purple); }
            .a-Analyst { color: var(--blue); }
            .a-Critic { color: var(--check); }
            .a-Synthesizer { color: var(--safe); }
            .a-System { color: var(--subtle); }
            .report-doc {
              max-width: 820px;
              font-size: 0.94rem;
              line-height: 1.65;
            }
            .report-doc h1 { font-family: var(--serif); font-size: 1.55rem; margin: 0 0 0.6em; }
            .report-doc h2 {
              font-family: var(--serif);
              font-size: 1.2rem;
              margin: 1.4em 0 0.5em;
              padding-bottom: 5px;
              border-bottom: 1px solid var(--border);
            }
            .report-doc h3 { font-size: 1rem; margin: 1.1em 0 0.35em; }
            .report-doc blockquote {
              margin: 12px 0;
              padding: 10px 14px;
              border-left: 3px solid var(--primary);
              background: var(--accent-soft);
              border-radius: 0 var(--radius-sm) var(--radius-sm) 0;
              color: var(--ink);
            }
            .report-doc code {
              font-family: var(--mono);
              font-size: 0.84em;
              padding: 1px 5px;
              border-radius: 4px;
              background: var(--surface-2);
              border: 1px solid var(--border);
            }
            .report-doc table {
              width: 100%;
              border-collapse: collapse;
              margin: 12px 0;
              font-size: 0.83rem;
            }
            .report-doc th, .report-doc td {
              border: 1px solid var(--border);
              padding: 8px 10px;
              text-align: left;
            }
            .report-doc th { background: var(--surface-2); color: var(--muted); font-weight: 700; }
            .state-pre {
              margin: 0;
              max-height: 420px;
              overflow: auto;
              border: 1px solid var(--border);
              border-radius: var(--radius-sm);
              background: var(--surface-2);
              padding: 14px;
              font-family: var(--mono);
              font-size: 0.76rem;
              line-height: 1.5;
              white-space: pre;
            }
            .bb-grid {
              display: grid;
              grid-template-columns: repeat(4, minmax(0, 1fr));
              gap: 10px;
              margin-bottom: 14px;
            }
            @media (max-width: 720px) { .bb-grid { grid-template-columns: repeat(2, 1fr); } }
            .bb-stat {
              border: 1px solid var(--border);
              border-radius: var(--radius-sm);
              background: var(--surface-2);
              padding: 10px 12px;
            }
            .bb-stat .k { font-size: 0.69rem; font-weight: 700; text-transform: uppercase; letter-spacing: 0.05em; color: var(--muted); }
            .bb-stat .v { font-family: var(--mono); font-size: 1.05rem; font-weight: 700; margin-top: 2px; word-break: break-word; }
            .sig-table {
              width: 100%;
              border-collapse: collapse;
              font-size: 0.78rem;
              margin: 0 0 14px;
            }
            .sig-table th, .sig-table td {
              border: 1px solid var(--border);
              padding: 7px 9px;
              text-align: left;
              vertical-align: top;
            }
            .sig-table th { background: var(--surface-2); color: var(--muted); font-weight: 700; }
            .span-chip {
              font-family: var(--mono);
              font-size: 0.68rem;
              color: var(--subtle);
              border: 1px solid var(--border);
              background: var(--surface-2);
              border-radius: 5px;
              padding: 1px 6px;
            }
            .conv-bar { height: 7px; border-radius: 999px; background: var(--surface-2); border: 1px solid var(--border); overflow: hidden; margin-bottom: 14px; display: flex; }
            .conv-addressed { background: var(--safe); transition: width 0.3s ease; }
            .conv-disclosed { background: var(--check); transition: width 0.3s ease; }
            .conv-open { background: var(--risky); transition: width 0.3s ease; }
            .bb-subtitle { font-size: 0.78rem; font-weight: 700; color: var(--muted); text-transform: uppercase; letter-spacing: 0.05em; margin: 12px 0 6px; }
            .empty {
              border: 1.5px dashed var(--border);
              border-radius: var(--radius-sm);
              padding: 38px 20px;
              text-align: center;
              color: var(--muted);
              display: grid;
              gap: 8px;
              justify-items: center;
            }
            .empty strong { color: var(--ink); font-size: 0.96rem; }
            .toast {
              position: fixed;
              right: 20px;
              bottom: 20px;
              z-index: 40;
              background: var(--ink);
              color: var(--surface);
              padding: 9px 14px;
              border-radius: var(--radius-sm);
              font-size: 0.82rem;
              font-weight: 600;
              box-shadow: var(--shadow);
            }
            [hidden] { display: none !important; }
          </style>
        </head>
        <body>
          <header class="topbar">
            <div class="topbar-inner">
              <div class="brand">
                <div class="brand-mark" aria-hidden="true">
                  <svg width="24" height="24" viewBox="0 0 128 128" fill="none">
                    <path d="M64 20 32 33v28c0 22 13.8 41.2 32 46 18.2-4.8 32-24 32-46V33L64 20z" stroke="#ffffff" stroke-width="7.5" stroke-linejoin="round"/>
                    <path d="m48 60 11 11 22-22" stroke="#34d399" stroke-width="8.5" stroke-linecap="round" stroke-linejoin="round"/>
                    <circle cx="51" cy="86" r="4" fill="#34d399"/>
                    <circle cx="64" cy="86" r="4" fill="#fbbf24"/>
                    <circle cx="77" cy="86" r="4" fill="#f87171"/>
                  </svg>
                </div>
                <div>
                  <div class="brand-title">ClauseClear</div>
                  <div class="brand-sub">Plain-English Student Contract Checker · Multi-Agent Swarm</div>
                </div>
              </div>
              <div class="topbar-right">
                <span id="modePill" class="status-pill">Offline rule-based mode</span>
                <span id="statusPill" class="status-pill"><span class="status-dot"></span><span id="statusLabel">IDLE</span></span>
                <button id="themeBtn" class="ghost" type="button" aria-label="Toggle color theme">Dark Mode</button>
              </div>
            </div>
          </header>

          <div class="disclaimer-strip">
            <div class="disclaimer-inner">
              <span>Educational guidance only — <strong>not legal advice</strong>. Verify India-specific laws and case citations in <strong>Irys</strong> or with a qualified lawyer before signing.</span>
              <span id="persistLabel" class="char-count">Persistent state: state.json</span>
            </div>
          </div>

          <div class="shell">
            <aside class="card input-panel" aria-label="Document input">
              <div class="panel-head">
                <h2 class="panel-title">Document to Check</h2>
                <button id="sampleBtn" class="ghost" type="button">Try Sample Offer</button>
              </div>

              <div class="field">
                <label for="titleInput">Document title</label>
                <input id="titleInput" type="text" placeholder="e.g., Summer Internship Offer Letter" />
              </div>

              <label id="dropzone" class="dropzone" for="fileInput">
                <span><strong>Upload .txt / .md</strong> or drag &amp; drop here</span>
                <span id="fileName" class="char-count">No file</span>
                <input id="fileInput" type="file" accept=".txt,.md,text/plain" />
              </label>

              <div class="field">
                <div class="field-row">
                  <label for="docInput">Clause text</label>
                  <span id="charCount" class="char-count">0 / 50,000 chars</span>
                </div>
                <textarea id="docInput" placeholder="Paste your internship offer letter, hostel agreement, or college form here..."></textarea>
              </div>

              <div class="btn-stack">
                <button id="startBtn" class="primary" type="button">Analyze Document</button>
                <div class="btn-row">
                  <button id="resumeBtn" class="warn" type="button" hidden>Resume Saved Run</button>
                  <button id="stopBtn" class="danger" type="button" disabled>Pause After Step</button>
                  <button id="resetBtn" class="ghost" type="button">Reset</button>
                </div>
              </div>

              <div id="errorText" class="alert" role="alert" hidden></div>
            </aside>

            <section class="main-col" aria-label="Analysis results">
              <div class="card stepper" aria-label="Agent pipeline progress">
                <div id="stepSplit" class="step"><span class="step-num">1</span><span>Split Clauses</span></div>
                <div id="stepAnalyze" class="step"><span class="step-num">2</span><span>Analyst Review</span></div>
                <div id="stepCritique" class="step"><span class="step-num">3</span><span>Critic Audit</span></div>
                <div id="stepSynth" class="step"><span class="step-num">4</span><span>Final Report</span></div>
              </div>

              <div class="card summary-card">
                <div class="metrics">
                  <div class="metric safe"><div class="label">Safe</div><div id="mSafe" class="val">0</div></div>
                  <div class="metric check"><div class="label">Check</div><div id="mCheck" class="val">0</div></div>
                  <div class="metric risky"><div class="label">Risky</div><div id="mRisky" class="val">0</div></div>
                  <div class="metric"><div class="label">Round</div><div id="mRound" class="val">0 / 3</div></div>
                  <div class="metric"><div class="label">Cache Hits</div><div id="mCache" class="val">0</div></div>
                </div>
                <div class="risk-bar-wrap">
                  <div class="risk-bar-meta">
                    <span id="riskSummaryText">No clauses reviewed yet</span>
                    <span id="docMetaText"></span>
                  </div>
                  <div class="risk-bar" aria-label="Risk distribution bar">
                    <div id="segRisky" class="seg-risky" style="width:0%"></div>
                    <div id="segCheck" class="seg-check" style="width:0%"></div>
                    <div id="segSafe" class="seg-safe" style="width:0%"></div>
                  </div>
                </div>
              </div>

              <div class="card workspace">
                <div class="tabs">
                  <div class="tablist" role="tablist" aria-label="Views">
                    <button class="tab" role="tab" data-tab="clauses" aria-selected="true" type="button">Clauses<span id="tcClauses" class="tab-count">0</span></button>
                    <button class="tab" role="tab" data-tab="logs" aria-selected="false" type="button">Live Agent Feed<span id="tcLogs" class="tab-count">0</span></button>
                    <button class="tab" role="tab" data-tab="report" aria-selected="false" type="button">Report (report.md)</button>
                    <button class="tab" role="tab" data-tab="state" aria-selected="false" type="button">Blackboard (state.json)<span id="tcSignals" class="tab-count">0</span></button>
                  </div>
                </div>

                <div id="pane-clauses" class="tab-body" role="tabpanel">
                  <div class="toolbar">
                    <div class="filter-group" aria-label="Filter clauses by rating">
                      <button class="chip active" data-rating="ALL" type="button">All</button>
                      <button class="chip f-RISKY" data-rating="RISKY" type="button">Risky</button>
                      <button class="chip f-CHECK" data-rating="CHECK" type="button">Check</button>
                      <button class="chip f-SAFE" data-rating="SAFE" type="button">Safe</button>
                    </div>
                  </div>
                  <div id="clauseList" class="clause-list"></div>
                </div>

                <div id="pane-logs" class="tab-body" role="tabpanel" hidden>
                  <div class="toolbar">
                    <div class="filter-group" aria-label="Filter logs by agent">
                      <button class="chip active" data-agent="ALL" type="button">All</button>
                      <button class="chip" data-agent="Orchestrator" type="button">Orchestrator</button>
                      <button class="chip" data-agent="Analyst" type="button">Analyst</button>
                      <button class="chip" data-agent="Critic" type="button">Critic</button>
                      <button class="chip" data-agent="Synthesizer" type="button">Synthesizer</button>
                    </div>
                    <button id="scrollBtn" class="ghost" type="button">Auto-scroll: ON</button>
                  </div>
                  <div id="logList" class="log-feed" aria-live="polite"></div>
                </div>

                <div id="pane-report" class="tab-body" role="tabpanel" hidden>
                  <div class="toolbar">
                    <span class="char-count">Rendered safely from report.md</span>
                    <div class="btn-row">
                      <button id="copyReportBtn" class="ghost" type="button" disabled>Copy Markdown</button>
                      <button id="dlReportBtn" class="ghost" type="button" disabled>Download report.md</button>
                    </div>
                  </div>
                  <div id="reportView" class="report-doc"></div>
                </div>

                <div id="pane-state" class="tab-body" role="tabpanel" hidden>
                  <div class="toolbar">
                    <span class="char-count">Shared Blackboard · Span pointers, typed Signals, defeasible closure &amp; atomic state.json</span>
                    <button id="dlStateBtn" class="ghost" type="button" disabled>Download state.json</button>
                  </div>
                  <div class="bb-grid">
                    <div class="bb-stat"><div class="k">Analysis Mode</div><div id="bbMode" class="v">-</div></div>
                    <div class="bb-stat"><div class="k">Convergence</div><div id="bbReason" class="v">-</div></div>
                    <div class="bb-stat"><div class="k">Open Signals</div><div id="bbOpen" class="v">0</div></div>
                    <div class="bb-stat"><div class="k">Closed Signals</div><div id="bbClosed" class="v">0</div></div>
                  </div>
                  <div class="conv-bar" aria-label="Signal convergence bar">
                    <div id="cAddressed" class="conv-addressed" style="width:0%"></div>
                    <div id="cDisclosed" class="conv-disclosed" style="width:0%"></div>
                    <div id="cOpen" class="conv-open" style="width:0%"></div>
                  </div>
                  <div class="bb-subtitle">Typed Signal Ledger</div>
                  <div id="signalWrap"></div>
                  <div class="bb-subtitle">Raw state.json Snapshot</div>
                  <pre id="stateView" class="state-pre">No state.json yet.</pre>
                </div>
              </div>
            </section>
          </div>

          <div id="toast" class="toast" hidden></div>

          <script>
            const SAMPLE_TITLE = "Sample Internship Offer Letter (India)";
            const SAMPLE_DOC = [
              "1. Stipend and Duration: The Intern will work for 12 weeks starting 1 June 2027 with a monthly stipend of Rs 15,000 paid by the 5th of the following month by bank transfer.",
              "2. Mentorship and Certificate: The Intern will be paired with a senior mentor, receive a weekly learning check-in, and get a completion certificate upon finishing the 12-week internship.",
              "3. Exit Penalty / Training Bond: If the Intern leaves for any reason before completing 12 weeks, including college exams or health issues, the Intern must immediately pay Rs 50,000 as liquidated damages.",
              "4. Post-Internship Non-Compete: For two (2) years after leaving the Company, the Intern shall not join, intern with, or freelance for any software, SaaS, or AI company anywhere in India.",
              "5. Ownership of Personal Projects: All code, designs, hackathon submissions, and college projects created by the Intern during the internship period — even on personal laptops and weekends — belong exclusively to the Company.",
              "6. Unilateral Termination Without Pay: The Company may terminate this internship at any time without notice, without giving any reason, and may withhold any unpaid stipend for completed days."
            ].join("\\n\\n");

            const els = {
              themeBtn: document.getElementById("themeBtn"),
              modePill: document.getElementById("modePill"),
              pill: document.getElementById("statusPill"),
              pillLabel: document.getElementById("statusLabel"),
              persistLabel: document.getElementById("persistLabel"),
              title: document.getElementById("titleInput"),
              doc: document.getElementById("docInput"),
              file: document.getElementById("fileInput"),
              fileName: document.getElementById("fileName"),
              dropzone: document.getElementById("dropzone"),
              charCount: document.getElementById("charCount"),
              sample: document.getElementById("sampleBtn"),
              start: document.getElementById("startBtn"),
              resume: document.getElementById("resumeBtn"),
              stop: document.getElementById("stopBtn"),
              reset: document.getElementById("resetBtn"),
              err: document.getElementById("errorText"),
              stepSplit: document.getElementById("stepSplit"),
              stepAnalyze: document.getElementById("stepAnalyze"),
              stepCritique: document.getElementById("stepCritique"),
              stepSynth: document.getElementById("stepSynth"),
              mSafe: document.getElementById("mSafe"),
              mCheck: document.getElementById("mCheck"),
              mRisky: document.getElementById("mRisky"),
              mRound: document.getElementById("mRound"),
              mCache: document.getElementById("mCache"),
              riskSummary: document.getElementById("riskSummaryText"),
              docMeta: document.getElementById("docMetaText"),
              segRisky: document.getElementById("segRisky"),
              segCheck: document.getElementById("segCheck"),
              segSafe: document.getElementById("segSafe"),
              tcClauses: document.getElementById("tcClauses"),
              tcLogs: document.getElementById("tcLogs"),
              tcSignals: document.getElementById("tcSignals"),
              bbMode: document.getElementById("bbMode"),
              bbReason: document.getElementById("bbReason"),
              bbOpen: document.getElementById("bbOpen"),
              bbClosed: document.getElementById("bbClosed"),
              cAddressed: document.getElementById("cAddressed"),
              cDisclosed: document.getElementById("cDisclosed"),
              cOpen: document.getElementById("cOpen"),
              signalWrap: document.getElementById("signalWrap"),
              clauses: document.getElementById("clauseList"),
              logs: document.getElementById("logList"),
              scrollBtn: document.getElementById("scrollBtn"),
              report: document.getElementById("reportView"),
              copyReport: document.getElementById("copyReportBtn"),
              dlReport: document.getElementById("dlReportBtn"),
              stateView: document.getElementById("stateView"),
              dlState: document.getElementById("dlStateBtn"),
              toast: document.getElementById("toast")
            };

            let ratingFilter = "ALL";
            let agentFilter = "ALL";
            let autoScroll = true;
            let lastPayload = null;
            let lastReportMd = "";
            let lastReportRendered = null;
            let lastClauseSig = "";
            let lastLogSig = "";
            let toastTimer = null;

            function showToast(msg) {
              els.toast.textContent = msg;
              els.toast.hidden = false;
              clearTimeout(toastTimer);
              toastTimer = setTimeout(() => { els.toast.hidden = true; }, 1900);
            }

            function applyTheme(theme) {
              document.documentElement.setAttribute("data-theme", theme);
              els.themeBtn.textContent = theme === "dark" ? "Light Mode" : "Dark Mode";
              try { localStorage.setItem("clauseclear-theme", theme); } catch (_) {}
            }
            try {
              const savedTheme = localStorage.getItem("clauseclear-theme");
              if (savedTheme === "dark" || savedTheme === "light") applyTheme(savedTheme);
            } catch (_) {}

            els.themeBtn.addEventListener("click", () => {
              const cur = document.documentElement.getAttribute("data-theme");
              applyTheme(cur === "dark" ? "light" : "dark");
            });

            function updateCharCount() {
              const len = els.doc.value.length;
              els.charCount.textContent = len.toLocaleString() + " / 50,000 chars";
            }
            els.doc.addEventListener("input", updateCharCount);

            function makeEl(tag, cls, text) {
              const el = document.createElement(tag);
              if (cls) el.className = cls;
              if (text !== undefined) el.textContent = text;
              return el;
            }

            async function copyText(text, label) {
              try {
                await navigator.clipboard.writeText(text);
                showToast(label || "Copied to clipboard");
              } catch (_) {
                showToast("Copy unavailable in this browser");
              }
            }

            function switchTab(name) {
              for (const tab of document.querySelectorAll(".tab")) {
                const active = tab.dataset.tab === name;
                tab.setAttribute("aria-selected", active ? "true" : "false");
              }
              for (const pane of ["clauses", "logs", "report", "state"]) {
                document.getElementById("pane-" + pane).hidden = pane !== name;
              }
            }
            for (const tab of document.querySelectorAll(".tab")) {
              tab.addEventListener("click", () => switchTab(tab.dataset.tab));
            }

            for (const btn of document.querySelectorAll("[data-rating]")) {
              btn.addEventListener("click", () => {
                ratingFilter = btn.dataset.rating;
                for (const b of document.querySelectorAll("[data-rating]")) b.classList.toggle("active", b === btn);
                lastClauseSig = "";
                if (lastPayload) renderClauses(lastPayload.state);
              });
            }

            for (const btn of document.querySelectorAll("[data-agent]")) {
              btn.addEventListener("click", () => {
                agentFilter = btn.dataset.agent;
                for (const b of document.querySelectorAll("[data-agent]")) b.classList.toggle("active", b === btn);
                lastLogSig = "";
                if (lastPayload) renderLogs(lastPayload.state);
              });
            }

            els.scrollBtn.addEventListener("click", () => {
              autoScroll = !autoScroll;
              els.scrollBtn.textContent = "Auto-scroll: " + (autoScroll ? "ON" : "OFF");
            });

            function loadFile(file) {
              if (!file) return;
              els.fileName.textContent = file.name;
              els.title.value = file.name.replace(/\\.(txt|md)$/i, "");
              const reader = new FileReader();
              reader.onload = () => {
                els.doc.value = String(reader.result || "");
                updateCharCount();
                showToast("Loaded " + file.name);
              };
              reader.readAsText(file);
            }

            els.file.addEventListener("change", () => loadFile(els.file.files && els.file.files[0]));
            els.dropzone.addEventListener("dragover", (e) => { e.preventDefault(); els.dropzone.classList.add("drag"); });
            els.dropzone.addEventListener("dragleave", () => els.dropzone.classList.remove("drag"));
            els.dropzone.addEventListener("drop", (e) => {
              e.preventDefault();
              els.dropzone.classList.remove("drag");
              loadFile(e.dataTransfer && e.dataTransfer.files && e.dataTransfer.files[0]);
            });

            els.sample.addEventListener("click", () => {
              els.title.value = SAMPLE_TITLE;
              els.doc.value = SAMPLE_DOC;
              els.fileName.textContent = "sample-internship-offer.txt";
              updateCharCount();
              els.err.hidden = true;
              showToast("Sample offer loaded");
            });

            els.copyReport.addEventListener("click", () => copyText(lastReportMd, "Markdown report copied"));
            els.dlReport.addEventListener("click", () => { window.location.href = "/api/report/download"; });
            els.dlState.addEventListener("click", () => { window.location.href = "/api/state/download"; });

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

            els.start.addEventListener("click", async () => {
              els.err.hidden = true;
              try {
                await postJson("/api/start", { title: els.title.value, text: els.doc.value });
                lastClauseSig = "";
                lastLogSig = "";
                lastReportRendered = null;
                switchTab("clauses");
                await refresh();
              } catch (e) {
                els.err.textContent = e.message;
                els.err.hidden = false;
              }
            });

            els.resume.addEventListener("click", async () => {
              els.err.hidden = true;
              try { await postJson("/api/resume", {}); await refresh(); }
              catch (e) { els.err.textContent = e.message; els.err.hidden = false; }
            });

            els.stop.addEventListener("click", async () => {
              els.err.hidden = true;
              try { await postJson("/api/stop", {}); showToast("Pausing after current step..."); await refresh(); }
              catch (e) { els.err.textContent = e.message; els.err.hidden = false; }
            });

            els.reset.addEventListener("click", async () => {
              els.err.hidden = true;
              try {
                await postJson("/api/reset", {});
                lastPayload = null;
                lastReportMd = "";
                lastReportRendered = null;
                lastClauseSig = "";
                lastLogSig = "";
                showToast("Cleared saved state");
                await refresh();
              } catch (e) {
                els.err.textContent = e.message;
                els.err.hidden = false;
              }
            });

            function latestByClause(items) {
              const map = new Map();
              for (const it of (items || [])) {
                const prev = map.get(it.clauseId);
                if (!prev || it.round >= prev.round) map.set(it.clauseId, it);
              }
              return map;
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
                const empty = makeEl("div", "empty");
                empty.appendChild(makeEl("strong", "", "No report yet"));
                empty.appendChild(makeEl("span", "", "Run an analysis to generate a plain-English report.md with an Audit Ledger and Irys checklist."));
                container.appendChild(empty);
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
                if (line.startsWith("> ")) {
                  list = null;
                  const bq = makeEl("blockquote");
                  appendInline(bq, line.slice(2));
                  container.appendChild(bq);
                  continue;
                }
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

            function renderStepper(status) {
              const order = { CREATED: 0, SPLITTING: 1, ANALYZING: 2, CRITIQUING: 3, SYNTHESIZING: 4, COMPLETED: 5 };
              const idx = order[status] || 0;
              const steps = [
                [els.stepSplit, 1],
                [els.stepAnalyze, 2],
                [els.stepCritique, 3],
                [els.stepSynth, 4]
              ];
              for (const [el, n] of steps) {
                el.classList.remove("active", "done");
                if (idx > n || idx === 5) el.classList.add("done");
                else if (idx === n) el.classList.add("active");
              }
            }

            function renderClauses(s) {
              const clauses = (s && s.clauses) || [];
              const analyses = latestByClause(s && s.analyses);
              const critics = latestByClause(s && s.criticNotes);
              const sig = ratingFilter + "|" + ((s && s.signals) ? s.signals.map(sg => sg.id + sg.status).join("") : "") + "|" + clauses.map(c => {
                const a = analyses.get(c.id);
                const n = critics.get(c.id);
                return c.id + ":" + c.status + ":" + (a ? a.round + a.rating : "-") + ":" + (n ? n.round + n.verdict : "-");
              }).join(",");
              if (sig === lastClauseSig) return;
              lastClauseSig = sig;

              els.clauses.textContent = "";
              if (!clauses.length) {
                const empty = makeEl("div", "empty");
                empty.appendChild(makeEl("strong", "", "Ready to inspect your document"));
                empty.appendChild(makeEl("span", "", "Click 'Try Sample Offer' or paste an internship/hostel agreement on the left to see Safe / Check / Risky clause breakdowns."));
                els.clauses.appendChild(empty);
                return;
              }

              let shown = 0;
              for (const c of clauses) {
                const a = analyses.get(c.id);
                const n = critics.get(c.id);
                const rating = a ? a.rating : "";
                if (ratingFilter !== "ALL" && rating !== ratingFilter) continue;
                shown++;

                const card = makeEl("article", "clause-card " + rating);
                const top = makeEl("div", "clause-top");
                top.appendChild(makeEl("h3", "clause-heading", c.id + ". " + c.heading));

                const badges = makeEl("div", "badge-row");
                if (rating) badges.appendChild(makeEl("span", "badge " + rating, rating));
                else badges.appendChild(makeEl("span", "badge", "PENDING"));
                if (c.startOffset >= 0 && c.endOffset > c.startOffset) {
                  badges.appendChild(makeEl("span", "span-chip", "chars " + c.startOffset + "-" + c.endOffset));
                }
                const cSignals = ((s && s.signals) || []).filter(sg => sg.clauseId === c.id);
                if (cSignals.length) {
                  const openCnt = cSignals.filter(sg => sg.status === "OPEN").length;
                  badges.appendChild(makeEl("span", "badge " + (openCnt > 0 ? "NEEDS_REVISION" : "PASS"),
                    openCnt > 0 ? openCnt + " open signal" : cSignals.length + " signal" + (cSignals.length > 1 ? "s" : "") + " closed"));
                }
                if (a && a.confidence) badges.appendChild(makeEl("span", "badge", a.confidence + " conf"));
                if (n) badges.appendChild(makeEl("span", "badge " + n.verdict, "Critic: " + n.verdict));
                top.appendChild(badges);
                card.appendChild(top);

                if (a) {
                  card.appendChild(makeEl("p", "clause-plain", a.plainExplanation));
                  if (a.whyItMatters) card.appendChild(makeEl("p", "clause-why", "Why it matters: " + a.whyItMatters));
                  if (a.indiaContext) card.appendChild(makeEl("div", "india-note", "India context: " + a.indiaContext));

                  if (a.questionsToAsk && a.questionsToAsk.length) {
                    const ql = makeEl("div", "q-list");
                    for (const q of a.questionsToAsk) {
                      const item = makeEl("div", "q-item");
                      item.appendChild(makeEl("span", "", "Ask before signing: " + q));
                      const cp = makeEl("button", "", "Copy");
                      cp.type = "button";
                      cp.addEventListener("click", () => copyText(q, "Question copied"));
                      item.appendChild(cp);
                      ql.appendChild(item);
                    }
                    card.appendChild(ql);
                  }

                  if (a.verifyWithIrys && a.verifyWithIrys.length) {
                    const tags = makeEl("div", "irys-tags");
                    for (const v of a.verifyWithIrys) tags.appendChild(makeEl("span", "irys-tag", "Verify in Irys: " + v));
                    card.appendChild(tags);
                  }
                } else {
                  card.appendChild(makeEl("p", "clause-why", "Waiting for Analyst review..."));
                }

                const details = makeEl("details");
                details.appendChild(makeEl("summary", "", n ? "Original text & Critic audit notes" : "Original clause text"));
                details.appendChild(makeEl("div", "excerpt", c.excerpt));
                if (n) {
                  const cb = makeEl("div", "critic-box");
                  cb.appendChild(makeEl("strong", "", "Critic (" + n.verdict + ", round " + n.round + "): "));
                  cb.appendChild(document.createTextNode(n.rationale));
                  if (n.flaggedIssues && n.flaggedIssues.length) {
                    const ul = makeEl("ul");
                    for (const iss of n.flaggedIssues) ul.appendChild(makeEl("li", "", iss));
                    cb.appendChild(ul);
                  }
                  details.appendChild(cb);
                }
                card.appendChild(details);
                els.clauses.appendChild(card);
              }

              if (!shown) {
                const empty = makeEl("div", "empty");
                empty.appendChild(makeEl("strong", "", "No " + ratingFilter + " clauses"));
                empty.appendChild(makeEl("span", "", "Try switching the filter back to All."));
                els.clauses.appendChild(empty);
              }
            }

            function renderLogs(s) {
              const allLogs = (s && s.logs) || [];
              const filtered = agentFilter === "ALL" ? allLogs : allLogs.filter(l => l.agent === agentFilter);
              const lastTs = filtered.length ? (filtered[filtered.length - 1].timestamp || "") : "";
              const sig = agentFilter + "|" + (s ? s.documentTitle : "") + "|" + filtered.length + "|" + lastTs;
              if (sig === lastLogSig) return;
              lastLogSig = sig;

              els.logs.textContent = "";
              if (!filtered.length) {
                els.logs.appendChild(makeEl("span", "char-count", "No agent logs yet."));
                return;
              }
              for (const entry of filtered) {
                const row = makeEl("div", "log-line");
                row.appendChild(makeEl("span", "log-t", (entry.timestamp || "").slice(11, 19)));
                row.appendChild(makeEl("span", "log-a a-" + entry.agent, "[" + entry.agent + "]"));
                row.appendChild(makeEl("span", "", entry.message));
                els.logs.appendChild(row);
              }
              if (autoScroll) els.logs.scrollTop = els.logs.scrollHeight;
            }

            function renderSignals(signals) {
              els.signalWrap.textContent = "";
              if (!signals.length) {
                els.signalWrap.appendChild(makeEl("p", "char-count", "No gap signals opened — either review has not started or every clause passed Critic audit on round 1."));
                return;
              }
              const table = makeEl("table", "sig-table");
              const head = makeEl("tr");
              for (const h of ["ID", "Clause", "Round", "Severity", "Status", "Issue", "Resolution"]) {
                head.appendChild(makeEl("th", "", h));
              }
              table.appendChild(head);
              for (const sg of signals) {
                const tr = makeEl("tr");
                tr.appendChild(makeEl("td", "", sg.id));
                tr.appendChild(makeEl("td", "", "#" + sg.clauseId));
                tr.appendChild(makeEl("td", "", String(sg.roundOpened)));
                tr.appendChild(makeEl("td", "", sg.severity));
                const stTd = makeEl("td");
                const cls = sg.status === "ADDRESSED" ? "PASS" : (sg.status === "OPEN" ? "RISKY" : "CHECK");
                stTd.appendChild(makeEl("span", "badge " + cls, sg.status));
                tr.appendChild(stTd);
                tr.appendChild(makeEl("td", "", sg.message));
                tr.appendChild(makeEl("td", "", sg.resolution || "-"));
                table.appendChild(tr);
              }
              els.signalWrap.appendChild(table);
            }

            async function refresh() {
              try {
                const res = await fetch("/api/state");
                const payload = await res.json();
                lastPayload = payload;
                const s = payload.state;
                const isRunning = !!payload.running;

                els.persistLabel.textContent = "Persistent state: " + (payload.stateFile || "state.json");
                els.start.disabled = isRunning;
                els.stop.disabled = !isRunning;
                els.reset.disabled = isRunning;
                els.resume.hidden = isRunning || !payload.unfinished;
                els.dlState.disabled = !s;

                const statusText = s ? (isRunning ? s.status + " · LIVE" : s.status) : "IDLE";
                els.pillLabel.textContent = statusText;
                els.pill.className = "status-pill" + (isRunning ? " live" : (s && s.status === "COMPLETED" ? " done" : ""));
                renderStepper(s ? s.status : "CREATED");

                const activeMode = (s && s.analysisMode) ? s.analysisMode : (payload.defaultMode || "OFFLINE_RULE_BASED");
                const isOffline = activeMode === "OFFLINE_RULE_BASED";
                els.modePill.textContent = isOffline ? "Offline rule-based mode" : "Gemini AI mode";
                els.modePill.className = "status-pill" + (isOffline ? " live" : " done");

                const errMsg = payload.activeError || (s && s.lastError) || "";
                if (errMsg) { els.err.textContent = errMsg; els.err.hidden = false; }
                else { els.err.hidden = true; }

                if (s) {
                  const counts = s.ratingCounts || {};
                  const safe = counts.SAFE || 0;
                  const check = counts.CHECK || 0;
                  const risky = counts.RISKY || 0;
                  const totalRated = safe + check + risky;

                  els.mSafe.textContent = String(safe);
                  els.mCheck.textContent = String(check);
                  els.mRisky.textContent = String(risky);
                  els.mRound.textContent = s.currentRound + " / " + s.maxRounds;
                  els.mCache.textContent = String(s.cacheEntries || 0);
                  els.tcClauses.textContent = String((s.clauses || []).length);
                  els.tcLogs.textContent = String((s.logs || []).length);
                  els.docMeta.textContent = s.documentTitle || "";

                  const sc = s.signalCounts || {};
                  const openS = sc.OPEN || 0;
                  const addrS = sc.ADDRESSED || 0;
                  const discS = sc.DISCLOSED || 0;
                  const totS = openS + addrS + discS;
                  els.tcSignals.textContent = String(totS);
                  els.bbMode.textContent = isOffline ? "Offline rule-based" : "Gemini AI";
                  els.bbReason.textContent = s.convergenceReason || (isRunning ? "IN_PROGRESS" : "IDLE");
                  els.bbOpen.textContent = String(openS);
                  els.bbClosed.textContent = String(addrS + discS);
                  els.cAddressed.style.width = totS ? ((addrS / totS) * 100) + "%" : "0%";
                  els.cDisclosed.style.width = totS ? ((discS / totS) * 100) + "%" : "0%";
                  els.cOpen.style.width = totS ? ((openS / totS) * 100) + "%" : "0%";
                  renderSignals(s.signals || []);

                  if (totalRated > 0) {
                    els.segRisky.style.width = ((risky / totalRated) * 100) + "%";
                    els.segCheck.style.width = ((check / totalRated) * 100) + "%";
                    els.segSafe.style.width = ((safe / totalRated) * 100) + "%";
                    els.riskSummary.textContent = risky > 0
                      ? risky + " risky clause(s) flagged — read before signing"
                      : (check > 0 ? check + " clause(s) need clarification" : "All reviewed clauses look balanced");
                  } else {
                    els.segRisky.style.width = "0%";
                    els.segCheck.style.width = "0%";
                    els.segSafe.style.width = "0%";
                    els.riskSummary.textContent = (s.clauses || []).length
                      ? (s.clauses || []).length + " clause(s) queued for review"
                      : "Starting analysis...";
                  }
                  els.stateView.textContent = JSON.stringify(s, null, 2);
                } else {
                  els.mSafe.textContent = "0";
                  els.mCheck.textContent = "0";
                  els.mRisky.textContent = "0";
                  els.mRound.textContent = "0 / 3";
                  els.mCache.textContent = "0";
                  els.tcClauses.textContent = "0";
                  els.tcLogs.textContent = "0";
                  els.tcSignals.textContent = "0";
                  els.bbMode.textContent = isOffline ? "Offline rule-based" : "Gemini AI";
                  els.bbReason.textContent = "-";
                  els.bbOpen.textContent = "0";
                  els.bbClosed.textContent = "0";
                  els.cAddressed.style.width = "0%";
                  els.cDisclosed.style.width = "0%";
                  els.cOpen.style.width = "0%";
                  renderSignals([]);
                  els.docMeta.textContent = "";
                  els.riskSummary.textContent = "No clauses reviewed yet";
                  els.segRisky.style.width = "0%";
                  els.segCheck.style.width = "0%";
                  els.segSafe.style.width = "0%";
                  els.stateView.textContent = "No state.json yet.";
                }

                renderClauses(s);
                renderLogs(s);

                const repRes = await fetch("/api/report");
                const rep = await repRes.json();
                lastReportMd = rep.exists ? rep.markdown : "";
                els.copyReport.disabled = !rep.exists;
                els.dlReport.disabled = !rep.exists;
                if (lastReportRendered !== lastReportMd) {
                  lastReportRendered = lastReportMd;
                  renderMarkdownSafe(els.report, lastReportMd);
                }
              } catch (e) {
                els.err.textContent = "Connection error: " + e.message;
                els.err.hidden = false;
              }
            }

            refresh();
            setInterval(refresh, 1100);
          </script>
        </body>
        </html>
        """;
}
