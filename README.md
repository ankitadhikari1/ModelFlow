# ModelFlow

A terminal-based personal AI assistant built with **Spring Boot 4.2**, **Spring AI 2.1**, **Ollama** (local LLM), **OpenAI** (cloud LLMs), and a **Laya** FastAPI decision microservice that routes each request to the right model tier and manages persistent long-term memory.

---

## Architecture Overview

```mermaid
flowchart TD
    User["User Input (CLI / Voice)"] --> Override{"CLI Override?\n(/local /fast /cloud)"}
    Override -->|Yes| ClientSelect["Select Forced Client"]
    Override -->|No /auto| Circuit{"Cloud Circuit\nOpen?"}
    Circuit -->|Yes| Local["LOCAL\n(Ollama qwen3.5:4b)"]
    Circuit -->|No| PreRule{"Deterministic\nPre-Router"}
    PreRule -->|Greeting / Ack| Local
    PreRule -->|Web Search / Script| CloudFast["CLOUD_FAST\n(gpt-4.1-mini)"]
    PreRule -->|Code / Stack Trace /\nComplex / Large History| CloudStrong["CLOUD_STRONG\n(gpt-4.1)"]
    PreRule -->|No Match| Sticky{"Sticky Cloud\nFollow-up?"}
    Sticky -->|Yes| PrevTier["Keep Previous\nCloud Tier"]
    Sticky -->|No| Laya["Laya /decide\n(model + complexity\n+ recent history)"]
    Laya -->|"P(CLOUD) < 0.41"| Local
    Laya -->|"0.41 <= P(CLOUD) < 0.56"| CloudFast
    Laya -->|"P(CLOUD) >= 0.56"| CloudStrong
    Local -->|Pre-stream Error| CloudFast
    CloudFast -->|Pre-stream Error| Local
    CloudStrong -->|Pre-stream Error| Local
```

### Core Components

| Component | Location | Responsibility |
| --- | --- | --- |
| **Main App** | [DecisionDrivenChatbotApplication.java](file:///Users/ankit/Desktop/DecisionDrivenChatbot/src/main/java/com/chatbot/DecisionDrivenChatbotApplication.java) | Spring Boot console entry point (`web-application-type: none`). |
| **CLI Loop** | [TerminalChat.java](file:///Users/ankit/Desktop/DecisionDrivenChatbot/src/main/java/com/chatbot/cli/TerminalChat.java) | Terminal UI, markdown formatting, streaming display, slash commands, and approval prompts. |
| **Chat Orchestrator** | [ChatService.java](file:///Users/ankit/Desktop/DecisionDrivenChatbot/src/main/java/com/chatbot/service/ChatService.java) | Manages conversation `history`, system prompt + memory injection, streaming, fallback/escalation, and background memory updates. |
| **Model Clients** | [AIConfiguration.java](file:///Users/ankit/Desktop/DecisionDrivenChatbot/src/main/java/com/chatbot/config/AIConfiguration.java) | Configures `localChatClient`, `memoryChatClient` (thinking disabled), `cloudFastChatClient`, and `cloudStrongChatClient`. |
| **Routing Engine** | [ModelRouter.java](file:///Users/ankit/Desktop/DecisionDrivenChatbot/src/main/java/com/chatbot/router/ModelRouter.java) | Layered 3-tier router (`LOCAL`, `CLOUD_FAST`, `CLOUD_STRONG`) with circuit breaker and JSONL telemetry. |
| **Router Config** | [RouterProperties.java](file:///Users/ankit/Desktop/DecisionDrivenChatbot/src/main/java/com/chatbot/router/RouterProperties.java) | `@ConfigurationProperties(prefix = "laya.router")` for rules, thresholds, circuit breaker, and telemetry path. |
| **Laya Client** | [LayaDecisionClient.java](file:///Users/ankit/Desktop/DecisionDrivenChatbot/src/main/java/com/chatbot/router/LayaDecisionClient.java) | REST client calling `/decide` and `/decide-memory` on the Python Laya service. |
| **Laya Service** | [app.py](file:///Users/ankit/Desktop/DecisionDrivenChatbot/laya-service/app.py) | FastAPI service running `laya.Agent(device="cpu")` with background keep-warm thread. |
| **Memory Service** | [MemoryService.java](file:///Users/ankit/Desktop/DecisionDrivenChatbot/src/main/java/com/chatbot/service/MemoryService.java) | Background memory distillation into `memory/memory.md`. |
| **Warm-up** | [ModelWarmUp.java](file:///Users/ankit/Desktop/DecisionDrivenChatbot/src/main/java/com/chatbot/service/ModelWarmUp.java) | Async startup warm-up for Laya and Ollama on `ApplicationStartedEvent`. |

---

## Methods & Techniques Used

### 1. Layered 3-Tier Model Routing
Routing runs in stages inside [`ModelRouter.route(message, history, previousModel)`](file:///Users/ankit/Desktop/DecisionDrivenChatbot/src/main/java/com/chatbot/router/ModelRouter.java):

1. **CLI Override Check** (`ChatService`):
   - Users can pin the session to `LOCAL`, `CLOUD_FAST`, or `CLOUD_STRONG` via `/local`, `/fast`, `/cloud`, or return to automatic routing with `/auto`.
2. **Cloud Circuit Breaker** (`ModelRouter`):
   - Tracks consecutive cloud failures (`recordCloudFailure()` / `recordCloudSuccess()`).
   - After `cloud-circuit-failure-threshold` failures (default `2`), opens the circuit for `cloud-circuit-cooldown-seconds` (default `60s`), routing directly to `LOCAL` without paying failed cloud request latency.
3. **Deterministic Pre-Router** (`preRoute`):
   - **Fast-path `LOCAL`**: trivial greetings and acknowledgements (`hi`, `hello`, `thanks`, `ok`, `good morning`, etc.).
   - **Fast-path `CLOUD_STRONG`**:
     - Long inputs (`>= 500` chars or `>= 8` lines).
     - Code fences (` ``` `) or stack-trace markers (`Exception`, `Traceback`, `Caused by:`, `at ...(`).
     - Complex intent keywords (`architect`, `refactor`, `debug`, `root cause`, `stack trace`, `trade-off`, `system design`, `security audit`, `multi-file`, `investigate`, `diagnose`).
     - Context-window pressure (`totalHistoryChars + message.length() >= 12000`), protecting `qwen3.5:4b`'s `8192`-token `num-ctx` window.
   - **Fast-path `CLOUD_FAST`**:
     - Web research / live lookup / script writing / multi-file search intents (`search the web`, `look up`, `cite sources`, `current ... price`, `today's ... news`, `find all ... files`, `write a python/java/bash/sql/...`, `convert ... into ...`).
4. **Follow-up Stickiness (Hysteresis)** (`isStickyCloudFollowUp`):
   - If the previous turn used `CLOUD_FAST` or `CLOUD_STRONG` and the new message is short (`<= 100` chars) with referential cues (`it`, `that`, `why`, `how`, `fix`, `still`, `another`, etc.), the router keeps the exact previous cloud tier so multi-turn debugging/research never drops mid-task to `LOCAL`.
5. **Context-Aware Multi-Question Laya Classification** ([app.py](file:///Users/ankit/Desktop/DecisionDrivenChatbot/laya-service/app.py)):
   - Java forwards up to the last `4` turns (truncated to `300` chars each) to `POST /decide`.
   - Laya evaluates two `choice` questions in one forward pass:
     - `model`: `LOCAL` vs `CLOUD` (tool-aware, distinguishing simple lookups/definitions from multi-step coding, web synthesis, and debugging).
     - `complexity`: `SIMPLE` vs `COMPLEX`.
   - Returns a blended probability: `P(CLOUD) = 0.65 * P(model=CLOUD) + 0.35 * P(complexity=COMPLEX)`.
   - Thresholds in [application.yml](file:///Users/ankit/Desktop/DecisionDrivenChatbot/src/main/resources/application.yml):
     - `< 0.41` -> `LOCAL` (`qwen3.5:4b`)
     - `>= 0.41` and `< 0.56` -> `CLOUD_FAST` (`gpt-4.1-mini`)
     - `>= 0.56` -> `CLOUD_STRONG` (`gpt-4.1`)
   - If Laya is unavailable or returns no probabilities, falls back to `previousModel` (or `LOCAL` on turn 1).
6. **Pre-Stream Fallback & Escalation** (`ChatService`):
   - `CLOUD_* -> LOCAL`: if a cloud stream fails before any reasoning/answer token is shown, falls back to `localClient`.
   - `LOCAL -> CLOUD_FAST`: if `localClient` fails before any token is shown (and not pinned to `/local` with circuit closed), escalates to `cloudFastClient`.
7. **Routing Telemetry**:
   - Every decision appends a JSONL line (`ts`, `route`, `source`, `pCloud`, `latencyMs`, `msg`) to `logs/routing.jsonl`.

### 2. Persistent Long-Term Memory
Implemented in [MemoryService.java](file:///Users/ankit/Desktop/DecisionDrivenChatbot/src/main/java/com/chatbot/service/MemoryService.java):
- Stored in `memory/memory.md` and injected into the system prompt on every turn.
- After each turn, `memoryChatClient` checks for a lasting user fact or preference and produces a compact note when it finds one. Temporary requests such as “keep this answer short” belong to the conversation.
- Explicit requests such as “remember that I prefer tabs” save the extracted note directly. Automatic saves also require Laya to approve the original message at the configured cutoff.
- An extraction that yields no usable note skips the write. Existing notes are checked for duplicates before appending.

### 3. Tools & Safety Guards
Both local and cloud models receive the same Spring AI `@Tool` beans:
- **[DateTimeTools.java](file:///Users/ankit/Desktop/DecisionDrivenChatbot/src/main/java/com/chatbot/tools/DateTimeTools.java)**: `getCurrentDateTime`, `addDaysToDate`.
- **[FileTools.java](file:///Users/ankit/Desktop/DecisionDrivenChatbot/src/main/java/com/chatbot/tools/FileTools.java)**: `findFiles`, `listFolder`, `readTextFile`, `writeTextFile`, `editTextFile`, `deleteFile` (moves to Trash).
- **[SystemTools.java](file:///Users/ankit/Desktop/DecisionDrivenChatbot/src/main/java/com/chatbot/tools/SystemTools.java)**: `getSystemInfo`, `openPath`, `runApplication`, `runShellCommand`.
- **[WebSearchTools.java](file:///Users/ankit/Desktop/DecisionDrivenChatbot/src/main/java/com/chatbot/tools/WebSearchTools.java)**: `webSearch` via Brave Search API.
- **Safety**: `PathGuard` restricts file/system access to `agent.tools.allowed-roots` (refusing protected folders like `~/.ssh`), and `ActionConfirmer` prompts for interactive `[y/N]` approval before overwrites, deletions, and shell commands.

### 4. Voice Input & Output
- **[MicrophoneRecorder.java](file:///Users/ankit/Desktop/DecisionDrivenChatbot/src/main/java/com/chatbot/voice/MicrophoneRecorder.java)** + **[SpeechToText.java](file:///Users/ankit/Desktop/DecisionDrivenChatbot/src/main/java/com/chatbot/voice/SpeechToText.java)**: `/listen` records microphone audio and transcribes via OpenAI (`gpt-transcribe`).
- **[TextToSpeech.java](file:///Users/ankit/Desktop/DecisionDrivenChatbot/src/main/java/com/chatbot/voice/TextToSpeech.java)**: `/speak` toggles spoken replies via OpenAI (`gpt-4o-mini-tts`, configurable `voice`).

---

## Setup & Installation

### Prerequisites
- **Java 21+** (project compiles with release `21` via Maven Wrapper `./mvnw`).
- **Python 3.9+** (for `laya-service`).
- **Ollama** running locally on `http://localhost:11434`.
- **OpenAI API key** (for `CLOUD_FAST`, `CLOUD_STRONG`, and voice features).
- **Brave Search API key** (optional, for `webSearch`).

### 1. Pull the Local Model (Ollama)
```bash
ollama serve
ollama pull qwen3.5:4b
```

### 2. Set Up and Start the Laya Decision Service
```bash
cd laya-service
python3 -m venv venv
source venv/bin/activate
pip install -r requirements.txt
uvicorn app:app --host 127.0.0.1 --port 8001
```
Verify it is healthy:
```bash
curl http://127.0.0.1:8001/health
# {"status":"UP"}
```

### 3. Configure Environment Variables
Defaults exist in [application.yml](file:///Users/ankit/Desktop/DecisionDrivenChatbot/src/main/resources/application.yml), and can be overridden with environment variables:
```bash
export OPENAI_API_KEY="sk-..."
export OPENAI_MODEL="gpt-4.1"              # CLOUD_STRONG
export OPENAI_FAST_MODEL="gpt-4.1-mini"    # CLOUD_FAST
export BRAVE_API_KEY="BSA-..."             # Optional: webSearch
export AGENT_ALLOWED_ROOTS="$HOME"         # Optional: tool sandbox roots
```

For local development, you can also put `OPENAI_API_KEY=...` and the optional
`BRAVE_API_KEY=...` in the Git-ignored `.env` file at the project root.
ModelFlow loads this file when started from the project root.

### 4. Run ModelFlow
From the repository root:
```bash
./mvnw spring-boot:run
```

---

## CLI Commands

| Command | Action |
| --- | --- |
| `/local` | Pin routing to the local model (`qwen3.5:4b`). |
| `/fast` | Pin routing to the fast cloud model (`gpt-4.1-mini`). |
| `/cloud` | Pin routing to the strong cloud model (`gpt-4.1`). |
| `/auto` | Restore automatic `ModelRouter` selection. |
| `/listen` | Record audio from the microphone and send as a message. |
| `/speak` | Toggle automatic text-to-speech on replies. |
| `/team <task>` | Split a task across up to four parallel subagents and combine their findings. |
| `/usage` | Show the current session's input, output, and total tokens by model. |
| `/history` | List locally saved conversations with their IDs and last update times. |
| `/resume <id>` | Show a previous conversation and restore its context. Use the full ID or its first eight characters. |
| `/new` / `/clear` | Start a new conversation. |
| `/help` | Display available commands. |
| `/exit` / `/quit` | Exit the application. |

For example, enter `/team Compare SQLite and PostgreSQL for a small desktop app. Cover setup, concurrency, and backups.`
The planner assigns independent subtasks to workers using the selected model tier. Workers can use ModelFlow's
read-only file, date, and web search tools. The lead model streams the combined answer and can use the usual
tools and approval prompts. If a worker fails, the lead uses any completed findings. If planning fails or no
workers return findings, the lead answers directly. The backend may queue concurrent requests, particularly
with a local Ollama model.

ModelFlow saves completed user messages and assistant replies in `history/sessions/`.
The archive survives restarts, and a new conversation leaves previous sessions available through `/history`.

Each completed reply shows provider-reported input, output, and total tokens. `/usage` adds up the current
session's saved requests by model, including requests restored with `/resume`. Counts include reported chat
tool rounds, team planning and workers, and fallback attempts. Partial totals reflect incomplete streams
or missing provider counts. Older sessions may have requests without recorded usage. Usage covers chat
requests and excludes background memory, startup warm-up, and voice processing.

---

## Configuration Reference

Key properties in [application.yml](file:///Users/ankit/Desktop/DecisionDrivenChatbot/src/main/resources/application.yml):

- `spring.ai.ollama.chat.options.model`: local model (`qwen3.5:4b`), `keep-alive: 30m`, `num-ctx: 8192`.
- `spring.ai.openai.chat.options.model`: `CLOUD_STRONG` model (`gpt-4.1`).
- `agent.cloud.fast-model`: `CLOUD_FAST` model (`gpt-4.1-mini`).
- `agent.local.thinking`: enable/disable local reasoning stream (`true`/`false`).
- `agent.memory.file`: path to persistent memory markdown (`memory/memory.md`).
- `chatbot.history.directory`: path to the local session archive (`history/sessions`).
- `laya.base-url`: Laya service URL (`http://localhost:8001`).
- `laya.cloud-probability-threshold`: `CLOUD_FAST` cutoff (`0.41`).
- `laya.cloud-strong-probability-threshold`: `CLOUD_STRONG` cutoff (`0.56`).
- `laya.memory-save-threshold`: Laya `P(SAVE)` cutoff (`0.5`).
- `laya.router.*`: pre-router thresholds (`cloud-min-char-length`, `cloud-min-line-count`, `history-cloud-char-budget`), `sticky-followup-max-chars`, circuit breaker (`cloud-circuit-failure-threshold`, `cloud-circuit-cooldown-seconds`), and `telemetry-file` (`logs/routing.jsonl`).

---

## Testing & Evaluation

### Run Java Unit Tests
```bash
./mvnw test
```
- [ModelRouterTest.java](file:///Users/ankit/Desktop/DecisionDrivenChatbot/src/test/java/com/chatbot/router/ModelRouterTest.java) tests pre-rules, history budget, stickiness, tier splitting, fallback, circuit breaker, and JSONL telemetry.
- [ModelRouterLiveEvalTest.java](file:///Users/ankit/Desktop/DecisionDrivenChatbot/src/test/java/com/chatbot/router/ModelRouterLiveEvalTest.java) (`@Tag("integration")`) evaluates `ModelRouter` against a live `laya-service` on `http://localhost:8001` and skips automatically if the service is not running.

### Run the 36-Prompt Laya Calibration Eval
```bash
./laya-service/venv/bin/python laya-service/eval_routing.py
```
Reports `Local-vs-Cloud` and `Exact 3-tier` accuracy across 36 labeled prompts (`LOCAL`, `CLOUD_FAST`, `CLOUD_STRONG`) to validate threshold or prompt changes in [app.py](file:///Users/ankit/Desktop/DecisionDrivenChatbot/laya-service/app.py).
