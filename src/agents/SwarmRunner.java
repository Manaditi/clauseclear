package agents;

import state.ClauseState;
import state.ClauseState.ClauseAnalysis;
import state.ClauseState.ClauseItem;
import state.ClauseState.ClauseStatus;
import state.ClauseState.CriticNote;
import state.ClauseState.Status;
import state.StateStore;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Coordinates ClauseClear's multi-agent pipeline with save-after-every-step persistence,
 * exact resume across restarts, cooperative stop, and a hard cap of MAX_ROUNDS = 3.
 */
public final class SwarmRunner {

    private final OrchestratorAgent orchestrator;
    private final AnalystAgent analyst;
    private final CriticAgent critic;
    private final SynthesizerAgent synthesizer;
    private final StateStore store;
    private final AgentLogger logger;
    private final BooleanSupplier shouldStop;

    public SwarmRunner(
        OrchestratorAgent orchestrator,
        AnalystAgent analyst,
        CriticAgent critic,
        SynthesizerAgent synthesizer,
        StateStore store,
        AgentLogger logger,
        BooleanSupplier shouldStop
    ) {
        this.orchestrator = orchestrator;
        this.analyst = analyst;
        this.critic = critic;
        this.synthesizer = synthesizer;
        this.store = store;
        this.logger = logger;
        this.shouldStop = shouldStop == null ? () -> false : shouldStop;
    }

    public boolean runAll(ClauseState state, Path reportPath) throws IOException {
        try {
            if (!runReviewLoop(state)) {
                return false;
            }
            if (checkStop(state)) {
                return false;
            }
            if (state.getStatus() == Status.COMPLETED) {
                logger.system("Review already completed; report at " + reportPath.toAbsolutePath().normalize());
                return true;
            }
            synthesizer.synthesize(state, reportPath);
            logger.system("ClauseClear review complete! Output: " + reportPath.toAbsolutePath().normalize());
            return true;
        } catch (RuntimeException | IOException e) {
            state.setLastError(e.getMessage());
            state.setConvergenceReason("ERROR");
            logger.system("Run paused due to error: " + e.getMessage());
            try {
                store.save(state);
            } catch (IOException ignored) {
                // Keep original exception
            }
            throw e;
        }
    }

    public boolean runReviewLoop(ClauseState state) throws IOException {
        if (checkStop(state)) {
            return false;
        }
        state.setLastError("");
        List<ClauseItem> clauses = orchestrator.splitClauses(state);

        if (state.getStatus() == Status.SYNTHESIZING || state.getStatus() == Status.COMPLETED) {
            logger.system("Clause review already finished; proceeding to synthesis.");
            return true;
        }

        int maxRounds = Math.min(state.getMaxRounds(), ClauseState.MAX_ROUNDS);
        int startRound = Math.min(Math.max(1, state.getCurrentRound()), maxRounds);

        for (int round = startRound; round <= maxRounds; round++) {
            state.setCurrentRound(round);
            state.setStatus(Status.ANALYZING);
            logger.system("=== Starting Round " + round + " of " + maxRounds + " ===");
            store.save(state);

            for (ClauseItem clause : state.getClauses()) {
                if (checkStop(state)) {
                    return false;
                }
                if (clause.statusEnum() == ClauseStatus.APPROVED) {
                    continue;
                }
                if (state.hasAnalysisFor(clause.id(), round)) {
                    logger.analyst("Skipping clause " + clause.id() + " (round " + round + " already saved).");
                    continue;
                }
                ClauseAnalysis prev = state.getLatestAnalysis(clause.id());
                CriticNote prevNote = state.getLatestCriticNote(clause.id());
                ClauseAnalysis analysis = analyst.analyze(state, clause, round, prev, prevNote);
                state.addAnalysis(analysis);
                state.updateClauseStatus(clause.id(), ClauseStatus.ANALYZED);
                store.save(state);
            }

            state.setStatus(Status.CRITIQUING);
            store.save(state);

            int pending = 0;
            for (ClauseItem clause : state.getClauses()) {
                if (checkStop(state)) {
                    return false;
                }
                if (clause.statusEnum() == ClauseStatus.APPROVED) {
                    continue;
                }
                CriticNote note;
                if (state.hasCriticNoteFor(clause.id(), round)) {
                    logger.critic("Skipping clause " + clause.id() + " audit (round " + round + " already saved).");
                    note = state.getLatestCriticNote(clause.id());
                } else {
                    ClauseAnalysis latest = state.getLatestAnalysis(clause.id());
                    note = critic.review(state, clause, round, latest);
                    state.addCriticNote(note);
                }

                if (note != null && note.needsRevision()) {
                    pending++;
                    state.updateClauseStatus(clause.id(), ClauseStatus.NEEDS_REVISION);
                    int existingForRound = 0;
                    for (ClauseState.Signal s : state.getSignals()) {
                        if (s.clauseId() == clause.id() && s.roundOpened() == round) {
                            existingForRound++;
                        }
                    }
                    if (existingForRound == 0) {
                        if (note.flaggedIssues().isEmpty()) {
                            state.openSignal(clause.id(), round, "OPERATIONAL", note.rationale());
                        } else {
                            for (String issue : note.flaggedIssues()) {
                                state.openSignal(clause.id(), round, "OPERATIONAL", issue);
                            }
                        }
                    }
                } else {
                    int closed = state.resolveSignalsForClause(clause.id(), "ADDRESSED", "round-" + round + "-pass");
                    if (closed > 0) {
                        logger.critic("Resolved " + closed + " open signal(s) on clause " + clause.id() + ".");
                    }
                    state.updateClauseStatus(clause.id(), ClauseStatus.APPROVED);
                }
                store.save(state);
            }

            if (pending == 0) {
                state.setConvergenceReason("ALL_SIGNALS_CLOSED");
                logger.system("Converged (ALL_SIGNALS_CLOSED): all " + clauses.size() + " clause(s) passed audit in round " + round + ".");
                break;
            }
            if (round == maxRounds) {
                int disclosed = 0;
                for (ClauseItem c : state.getClauses()) {
                    disclosed += state.resolveSignalsForClause(c.id(), "DISCLOSED", "closeout-max-rounds");
                }
                state.setConvergenceReason("CLOSEOUT_MAX_ROUNDS");
                logger.system("Closeout (CLOSEOUT_MAX_ROUNDS): reached hard limit of " + maxRounds + " rounds with "
                    + pending + " clause(s) carrying caveats (" + disclosed + " signal(s) disclosed). Proceeding to synthesis.");
                break;
            }
            state.setCurrentRound(round + 1);
            store.save(state);
        }

        state.setStatus(Status.SYNTHESIZING);
        store.save(state);
        return true;
    }

    private boolean checkStop(ClauseState state) throws IOException {
        if (shouldStop.getAsBoolean()) {
            state.setConvergenceReason("PAUSED_BY_USER");
            logger.system("Stop requested (PAUSED_BY_USER). Saved progress to " + store.getStatePath().getFileName() + " for safe resume.");
            store.save(state);
            return true;
        }
        return false;
    }
}
