package agents;

import state.ClauseState;
import state.ClauseState.LogEntry;

import java.time.Instant;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Visible per-agent console logger backed by ClauseState logs and optional live listeners.
 */
public final class AgentLogger {

    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final ClauseState state;
    private final List<Consumer<LogEntry>> listeners = new CopyOnWriteArrayList<>();

    public AgentLogger(ClauseState state) {
        this.state = state;
    }

    public void addListener(Consumer<LogEntry> listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    public void log(String agent, String message) {
        LogEntry entry = new LogEntry(Instant.now().toString(), agent, message);
        state.addLog(entry);
        System.out.println(LocalTime.now().format(CLOCK) + " [" + agent + "] " + message);
        for (Consumer<LogEntry> listener : listeners) {
            listener.accept(entry);
        }
    }

    public void system(String message) { log("System", message); }
    public void orchestrator(String message) { log("Orchestrator", message); }
    public void analyst(String message) { log("Analyst", message); }
    public void critic(String message) { log("Critic", message); }
    public void synthesizer(String message) { log("Synthesizer", message); }
}
