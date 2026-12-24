import agents.AgentLogger;
import agents.AnalystAgent;
import agents.CriticAgent;
import agents.OrchestratorAgent;
import agents.SwarmRunner;
import agents.SynthesizerAgent;
import llm.FallbackLlmClient;
import llm.LlmException;
import state.ClauseState;
import state.StateStore;
import web.ClauseClearWebServer;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ClauseClear entry point: CLI student document checker and embedded live HTTP web UI.
 */
public final class Main {

    public static void main(String[] args) {
        try {
            run(args);
        } catch (LlmException e) {
            System.err.println("\n[Error] " + e.getMessage());
            System.exit(1);
        } catch (IOException | InterruptedException e) {
            System.err.println("\n[IO Error] " + e.getMessage());
            System.exit(1);
        }
    }

    private static void run(String[] args) throws IOException, InterruptedException {
        Path statePath = Path.of("state.json");
        Path reportPath = Path.of("report.md");
        Path inputFile = null;
        String docTitle = null;
        String inlineText = null;
        boolean forceNew = false;
        boolean autoResume = false;
        boolean statusOnly = false;
        boolean webMode = false;
        String host = resolveDefaultHost();
        int port = resolveDefaultPort();

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--file", "-f" -> inputFile = Path.of(requireArg(args, ++i, "--file"));
                case "--title" -> docTitle = requireArg(args, ++i, "--title");
                case "--text", "-t" -> inlineText = requireArg(args, ++i, "--text");
                case "--state" -> statePath = Path.of(requireArg(args, ++i, "--state"));
                case "--report" -> reportPath = Path.of(requireArg(args, ++i, "--report"));
                case "--new", "--reset" -> forceNew = true;
                case "--resume" -> autoResume = true;
                case "--status" -> statusOnly = true;
                case "--web" -> webMode = true;
                case "--host" -> host = requireArg(args, ++i, "--host");
                case "--port" -> port = Integer.parseInt(requireArg(args, ++i, "--port"));
                case "--help", "-h" -> {
                    printHelp();
                    return;
                }
                default -> {
                    System.err.println("Unknown option: " + args[i]);
                    printHelp();
                    return;
                }
            }
        }

        StateStore store = new StateStore(statePath);

        if (webMode) {
            runWeb(host, port, store, reportPath);
            return;
        }

        Optional<ClauseState> existingOpt = store.load();
        if (statusOnly) {
            if (existingOpt.isEmpty()) {
                System.out.println("No state file found at " + store.getStatePath());
            } else {
                ClauseState existing = existingOpt.get();
                System.out.println("Document: " + existing.getDocumentTitle());
                System.out.println(existing.formatProgressSummary());
                if (!existing.getLastError().isBlank()) {
                    System.out.println("Last error: " + existing.getLastError());
                }
            }
            return;
        }

        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        ClauseState state = null;

        if (!forceNew && existingOpt.isPresent() && existingOpt.get().isUnfinished()) {
            ClauseState existing = existingOpt.get();
            if (autoResume || promptResume(reader, existing)) {
                state = existing;
            }
        }

        if (state == null) {
            String title = docTitle;
            String text = inlineText;
            if (inputFile != null) {
                text = Files.readString(inputFile, StandardCharsets.UTF_8);
                if (title == null || title.isBlank()) {
                    title = inputFile.getFileName().toString();
                }
            } else if (text == null || text.isBlank()) {
                text = promptMultilineDocument(reader);
            }
            if (text == null || text.isBlank()) {
                System.err.println("No document text provided. Pass --file <path> or paste text.");
                return;
            }
            state = ClauseState.createNew(title, text);
            state.setReportPath(reportPath.toString());
            new AgentLogger(state).system("Initialized review of \"" + state.getDocumentTitle() + "\" (" + text.length() + " chars)");
            store.save(state);
        } else {
            reportPath = Path.of(state.getReportPath().isBlank() ? reportPath.toString() : state.getReportPath());
            new AgentLogger(state).system("Resuming saved review: " + state.formatProgressSummary());
            store.save(state);
        }

        AgentLogger logger = new AgentLogger(state);
        AtomicBoolean stopRequested = new AtomicBoolean(false);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> stopRequested.set(true)));

        FallbackLlmClient client = new FallbackLlmClient(state, store, logger);
        logger.system("Active engine: " + client.modelName()
            + ("OFFLINE_RULE_BASED".equals(state.getAnalysisMode()) ? " (Offline rule-based mode)" : " (Gemini AI swarm)")
            + ", max " + state.getMaxRounds() + " rounds");
        store.save(state);

        SwarmRunner runner = new SwarmRunner(
            new OrchestratorAgent(client, logger, store),
            new AnalystAgent(client, logger),
            new CriticAgent(client, logger),
            new SynthesizerAgent(client, logger, store),
            store,
            logger,
            stopRequested::get
        );

        runner.runAll(state, reportPath);
    }

    private static void runWeb(String host, int port, StateStore store, Path reportPath) throws InterruptedException {
        ClauseClearWebServer server = new ClauseClearWebServer(host, port, store, reportPath);
        CountDownLatch shutdown = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop();
            shutdown.countDown();
        }));
        server.start();
        boolean keyPresent = isGeminiKeyPresent();
        System.out.println("ClauseClear Web UI running at http://" + server.getHost() + ":" + server.getPort());
        System.out.println("State file : " + store.getStatePath());
        System.out.println("Report out : " + reportPath.toAbsolutePath().normalize());
        if (!keyPresent) {
            System.err.println("[Server] GEMINI_API_KEY is not set; defaulting to Offline rule-based mode.");
        } else {
            System.out.println("Mode       : Gemini AI swarm (rule-based fallback enabled)");
        }
        System.out.println("Press Ctrl+C to stop.");
        shutdown.await();
    }

    private static boolean isGeminiKeyPresent() {
        String key = System.getenv("GEMINI_API_KEY");
        return key != null && !key.isBlank();
    }

    private static String resolveDefaultHost() {
        String env = System.getenv("HOST");
        return (env == null || env.isBlank()) ? "127.0.0.1" : env.trim();
    }

    private static int resolveDefaultPort() {
        String env = System.getenv("PORT");
        if (env == null || env.isBlank()) {
            return 8080;
        }
        try {
            return Integer.parseInt(env.trim());
        } catch (NumberFormatException e) {
            return 8080;
        }
    }

    private static String promptMultilineDocument(BufferedReader reader) throws IOException {
        System.out.println("Paste your document text below, then type END on its own line:");
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            if ("END".equals(line.trim())) {
                break;
            }
            sb.append(line).append('\n');
        }
        return sb.toString().trim();
    }

    private static boolean promptResume(BufferedReader reader, ClauseState existing) throws IOException {
        System.out.println();
        System.out.println("=== Unfinished ClauseClear review detected ===");
        System.out.println("Document : " + existing.getDocumentTitle());
        System.out.println("Progress : " + existing.formatProgressSummary());
        if (!existing.getLastError().isBlank()) {
            System.out.println("Last err : " + existing.getLastError());
        }
        System.out.print("Resume this review? [Y/n]: ");
        String answer = reader.readLine();
        if (answer == null) {
            return true;
        }
        String trimmed = answer.trim().toLowerCase();
        return trimmed.isEmpty() || trimmed.equals("y") || trimmed.equals("yes");
    }

    private static String requireArg(String[] args, int index, String flag) {
        if (index >= args.length) {
            throw new IllegalArgumentException("Missing value for " + flag);
        }
        return args[index];
    }

    private static void printHelp() {
        System.out.println("""
            ClauseClear - Student Document Checker (Multi-Agent Java Engine)

            Environment variables:
              GEMINI_API_KEY          Required for Gemini API calls (free tier supported)
              GEMINI_MODEL            Optional model override (default: gemini-3.8-flash)

            Usage:
              java -cp out Main [options]

            Options:
              -f, --file <path>       Path to a .txt or .md offer/agreement to review
              -t, --text <text>       Inline document text to review
              --title <text>          Custom document title
              --resume                Automatically resume an unfinished state.json
              --new, --reset          Start a fresh review (overwrite state.json)
              --status                Show current state.json progress and exit
              --web                   Launch live web UI (default 127.0.0.1:8080)
              --host <address>        Bind host for --web (or HOST env; default: 127.0.0.1)
              --port <number>         Custom port for --web (or PORT env; default: 8080)
              --state <path>          Custom state JSON path (default: state.json)
              --report <path>         Custom Markdown report path (default: report.md)
              -h, --help              Show this help message
            """);
    }
}
