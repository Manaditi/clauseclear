<p align="center">
  <img src="assets/banner.svg" alt="ClauseClear — Plain-English Student Contract Checker" width="100%">
</p>

<p align="center">
  <a href="https://github.com/Manaditi/clauseclear/actions/workflows/ci.yml"><img src="https://github.com/Manaditi/clauseclear/actions/workflows/ci.yml/badge.svg" alt="ClauseClear CI"></a>
  <img src="https://img.shields.io/badge/Java-21%2B-1d3557" alt="Java 21+">
  <img src="https://img.shields.io/badge/Dependencies-Zero-0f766e" alt="Zero Dependencies">
  <img src="https://img.shields.io/badge/License-MIT-5a6472" alt="MIT License">
</p>

Students sign internship offer letters, hostel agreements, and college forms without understanding risky clauses. ClauseClear turns dense legal text into a **Safe / Check / Risky** traffic-light report, plain-English explanations, and polite questions to ask before signing — powered by a **pure-Java multi-agent swarm** with persistent, resumable shared state.

Built for the **IRYS Prove & Build competition (Hack2skill), Challenge 02 — Build & Contribute** (submission deadline: **1 January 2027**).

---

## The Problem

First-year students often accept one-sided terms — exit penalties larger than the stipend, two-year non-competes, unpaid unilateral termination, and broad clauses claiming ownership of personal or hackathon projects — because legal language is intimidating.

Single-shot AI summaries also fall short:
1. **No self-check:** A single pass can miss a buried trap or invent legal citations.
2. **Fragile runs:** Rate limits (`429`) or network drops lose progress mid-document.
3. **Hidden uncertainty:** Educational guidance gets mixed with claims that need real statutory/case verification.

---

## Architecture

Zero external dependencies — pure JDK (`java.net.http.HttpClient`, `com.sun.net.httpserver.HttpServer`, and a strict RFC 8259 JSON parser/serializer in `src/state/Json.java`).

```text
          Student Offer / Hostel Agreement (.txt / .md / pasted)
                                  |
                                  v
                       +---------------------+
                       |    Orchestrator     |
                       | splits 1-8 clauses  |
                       | with exact excerpts |
                       +----------+----------+
                                  |
                 +----------------v----------------+
                 |   Review Loop (max 3 rounds)    |
                 |                                 |
                 |   +------------------------+    |
                 |   |        Analyst         |    |
                 |   | SAFE / CHECK / RISKY   |    |
                 |   | plain English + Qs     |    |
                 |   +-----------+------------+    |
                 |               |                 |
                 |               v                 |
                 |   +------------------------+    |
                 |   |         Critic         |    |
                 |   | catches missed traps,  |    |
                 |   | PASS / NEEDS_REVISION  |    |
                 |   +-----------+------------+    |
                 |               |                 |
                 |   all APPROVED or round == 3    |
                 +---------------+-----------------+
                                 |
                                 v
                       +---------------------+
                       |     Synthesizer     |
                       | Traffic-light report|
                       +----------+----------+
                                  |
                                  v
                 report.md + Audit Ledger + Irys Checklist

         ==================================================
         Shared Persistence (saved atomically after step):
           state.json  <-->  clauses, analyses, criticNotes,
                             logs, Gemini SHA-256 cache
         ==================================================
                                  |
           +----------------------+----------------------+
           |                                             |
           v                                             v
   Google Gemini REST API                      Embedded Web UI
   (GEMINI_API_KEY, free tier,                 (127.0.0.1:8080:
    Retry-After + backoff)                      paste/upload + live logs)
```

### Package Structure

```text
src/
├── Main.java                       CLI entry point, resume prompt, --web flag
├── state/
│   ├── Json.java                   Zero-dependency RFC 8259 JSON codec
│   ├── ClauseState.java            Shared model (clauses, ratings, cache, logs)
│   └── StateStore.java             Atomic save/load (.tmp + move)
├── llm/
│   ├── LlmClient.java              Model abstraction
│   ├── LlmException.java           HTTP status & retryability metadata
│   └── GeminiClient.java           JDK HttpClient + backoff + state.json cache
├── agents/
│   ├── AgentLogger.java            Visible [Agent] console & UI log feed
│   ├── JsonOutput.java             Defensive JSON extraction (strips fences)
│   ├── OrchestratorAgent.java      Segments document into 1-8 clauses
│   ├── AnalystAgent.java           Plain-English Safe/Check/Risky reviewer
│   ├── CriticAgent.java            Audits ratings for missed traps / caveats
│   ├── SynthesizerAgent.java       Generates report.md + Audit Ledger
│   └── SwarmRunner.java            Exact resume state machine (max 3 rounds)
└── web/
    └── ClauseClearWebServer.java   Live UI with paste, upload, & sample button
samples/
└── sample-internship-offer.txt     Demo offer letter with 4 classic traps
test/
└── ClauseClearTest.java            End-to-end automated test suite
```

---

## How Persistent State Works (Blackboard Architecture)

Inspired by [`dl1683/irys-stateful-swarms`](https://github.com/dl1683/irys-stateful-swarms), ClauseClear treats `state.json` as an auditable **typed blackboard** rather than a throwaway chat log:

- **Source pointers (character-level spans):** `OrchestratorAgent` attaches deterministic `startOffset`/`endOffset` spans pointing back into `documentText` so every finding traces to exact characters in the student's agreement.
- **Typed Signal ledger (defeasible closure):** Every Critic `NEEDS_REVISION` issue opens an `OPERATIONAL` Signal (`OPEN`) that blocks clause approval until resolved. Passing a later round marks it `ADDRESSED`; hitting the 3-round cap explicitly transitions remaining items to `DISCLOSED` — nothing is silently dropped.
- **Explicit convergence reason:** Every run records why it stopped (`ALL_SIGNALS_CLOSED`, `CLOSEOUT_MAX_ROUNDS`, `PAUSED_BY_USER`, or `ERROR`) in `state.json`, `report.md`, and the Web UI's **Blackboard** tab.
- **Atomic step persistence & exact resume:** `state.json` is written atomically via `state.json.tmp` after every step. On restart, ClauseClear offers `Resume this review? [Y/n]` and skips already-completed work.
- **SHA-256 LLM response cache:** `GeminiClient` hashes `(model, jsonMode, role, systemPrompt, userPrompt)` and persists responses inside `state.json` so resumed runs spend zero duplicate API quota.
- **Optional tiered model routing (config, not code):** Set `GEMINI_WORKER_MODEL` for `Orchestrator`/`Analyst` (fast extraction) and `GEMINI_REVIEWER_MODEL` for `Critic`/`Synthesizer` (stronger review). Unset env vars fall back to `GEMINI_MODEL` (default `gemini-3.8-flash`).

---

## How Irys Is Used

ClauseClear pairs its local multi-agent Java swarm with **Irys** (deep research + citation checking):

1. **Before final decisions (Deep Research):** Irys provides clause-by-clause legal research with India-specific legal context and cited primary sources. In testing, Irys flagged all six risky clauses in a sample internship offer letter, including a Rs 50,000 exit penalty and a two-year non-compete.
2. **Closing the free-tier verification gap (Citation Checking):** Gemini's free tier does not include live web grounding, so ClauseClear's Analyst and Critic explicitly avoid fabricating case numbers or URLs and emit a **Citation Verification Checklist (for Irys)** at the bottom of `report.md`. Irys checks **existence**, **format accuracy**, and **substantive/holding alignment** against real legal authorities.

> **Disclaimer:** ClauseClear provides educational explanations only and is **not legal advice**. Always verify legal rights and exact citations in Irys or with a qualified lawyer before signing.

---

## How to Run

### Prerequisites
- **JDK 21+** (built and tested with **JDK 26.0.2**).
- A free **Google Gemini API key** from Google AI Studio set in `GEMINI_API_KEY` (never hardcoded). Optional: `GEMINI_MODEL` (default `gemini-3.8-flash`), `GEMINI_WORKER_MODEL`, and `GEMINI_REVIEWER_MODEL` for tiered routing.
- **No key? No crash:** If `GEMINI_API_KEY` is omitted or Gemini returns an error, ClauseClear automatically switches to **Offline rule-based mode** (local pattern rules for exit penalties, non-competes, IP ownership, termination without pay, delayed stipends, and long hours) and labels the UI and `report.md` honestly.

### 1. Compile

**Windows PowerShell:**
```powershell
New-Item -ItemType Directory -Force out | Out-Null
javac -encoding UTF-8 -d out src\state\*.java src\llm\*.java src\agents\*.java src\web\*.java src\Main.java
```

**macOS / Linux:**
```bash
mkdir -p out
javac -encoding UTF-8 -d out src/state/*.java src/llm/*.java src/agents/*.java src/web/*.java src/Main.java
```

### 2. Set your Gemini API key

**Windows PowerShell:**
```powershell
$env:GEMINI_API_KEY = "your-key-from-google-ai-studio"
```

**macOS / Linux:**
```bash
export GEMINI_API_KEY="your-key-from-google-ai-studio"
```

### 3. Run on the sample internship offer (CLI)

```bash
java -cp out Main --file samples/sample-internship-offer.txt --title "Sample Internship Offer"
```

This prints live `[Orchestrator]`, `[Analyst]`, `[Critic]`, and `[Synthesizer]` logs and writes `report.md` + `state.json`.

Flags: `--file <path>`, `--text <text>`, `--title <text>`, `--resume`, `--new`, `--status`, `--state <path>`, `--report <path>`, `--web`, `--host <address>`, `--port <number>`.

### 4. Launch the Web UI locally

```bash
java -cp out Main --web --port 8080
```

Open `http://127.0.0.1:8080`, click **Try Sample Offer** (or paste/upload any `.txt`/`.md` agreement), and watch the **Safe / Check / Risky** cards, live agent logs, Blackboard signals, and final `report.md` update in real time.

### 5. Deploy Live (Railway / Render / Fly.io)

ClauseClear ships with a multi-stage [`Dockerfile`](Dockerfile) (Eclipse Temurin 21, non-root user, `/health` probe) and GitHub Actions CI ([`.github/workflows/ci.yml`](.github/workflows/ci.yml)):

1. Connect `https://github.com/Manaditi/clauseclear` to **Railway**, **Render**, or **Fly.io** (each detects `Dockerfile` automatically).
2. Add your secret environment variable:
   - `GEMINI_API_KEY` (required — get a free key from Google AI Studio; never commit it).
   - Optional: `GEMINI_MODEL`, `GEMINI_WORKER_MODEL`, `GEMINI_REVIEWER_MODEL`.
3. Optionally mount a persistent volume at `/app/data` so `state.json` and `report.md` survive container restarts.
4. `HOST=0.0.0.0` and `PORT` (injected automatically by the host) bind the server cleanly with health check `GET /health`.

Test the Docker build locally anytime:

```bash
docker build -t clauseclear .
docker run --rm -p 8080:8080 -e GEMINI_API_KEY="your-key" clauseclear
```

### 6. Run Automated Tests (No API Key Needed)

**Windows PowerShell:**
```powershell
New-Item -ItemType Directory -Force test-out | Out-Null
javac -encoding UTF-8 -cp out -d test-out test\ClauseClearTest.java
java -cp "out;test-out" ClauseClearTest
```

---

## References & Author

- Architecture inspired by [`dl1683/irys-stateful-swarms`](https://github.com/dl1683/irys-stateful-swarms) (blackboard index with source spans, typed signal-driven convergence, defeasible closure, and tiered model routing).
- Built by **Manav Rana** — first-year B.Tech CSE (AI & ML), Parul University.
