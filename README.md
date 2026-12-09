# ModelFlow

ModelFlow is a terminal AI assistant built with Java 21, Spring Boot 4.2, and Spring AI 2.1. It routes requests between a local Ollama model and two OpenAI tiers using Laya, a FastAPI decision service. It streams replies, runs approved desktop actions, and tracks token usage across saved conversations.

[Setup](#setup--installation) · [Commands](#cli-commands) · [Data handling](#data-handling) · [Tests](#testing--evaluation)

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
    Local -->|Eligible automatic fallback| CloudFast
    CloudFast -->|Eligible fallback| Local
    CloudStrong -->|Eligible fallback| Local
```

### Core Components

| Component | Location | Responsibility |
| --- | --- | --- |
| **Main App** | [DecisionDrivenChatbotApplication.java](src/main/java/com/chatbot/DecisionDrivenChatbotApplication.java) | Spring Boot console entry point (`web-application-type: none`). |
| **Terminal** | [TerminalChat.java](src/main/java/com/chatbot/cli/TerminalChat.java), [CommandLineEditor.java](src/main/java/com/chatbot/cli/CommandLineEditor.java) | Streams formatted replies and provides a JLine command picker, history, and approval prompts. |
| **Chat Orchestrator** | [ChatService.java](src/main/java/com/chatbot/service/ChatService.java), [PromptHistory.java](src/main/java/com/chatbot/service/PromptHistory.java) | Builds model-specific context, streams replies, handles fallback, and queues memory updates. |
| **Team Execution** | [TaskOrchestrator.java](src/main/java/com/chatbot/service/TaskOrchestrator.java) | Plans parallel subtasks, runs read-only workers, and returns their findings to the lead. |
| **Session Archive** | [SessionHistory.java](src/main/java/com/chatbot/service/SessionHistory.java), [RequestUsage.java](src/main/java/com/chatbot/service/RequestUsage.java) | Saves completed turns, supports session resume and concurrent windows, and tracks provider-reported token usage. |
| **Model Clients** | [AIConfiguration.java](src/main/java/com/chatbot/config/AIConfiguration.java) | Configures `localChatClient`, `memoryChatClient` (thinking disabled), `cloudFastChatClient`, and `cloudStrongChatClient`. |
| **Routing Engine** | [ModelRouter.java](src/main/java/com/chatbot/router/ModelRouter.java) | Layered 3-tier router (`LOCAL`, `CLOUD_FAST`, `CLOUD_STRONG`) with circuit breaker and JSONL telemetry. |
| **Router Config** | [RouterProperties.java](src/main/java/com/chatbot/router/RouterProperties.java) | `@ConfigurationProperties(prefix = "laya.router")` for rules, thresholds, circuit breaker, and telemetry path. |
| **Laya Client** | [LayaDecisionClient.java](src/main/java/com/chatbot/router/LayaDecisionClient.java) | REST client calling `/decide` and `/decide-memory` on the Python Laya service. |
| **Laya Service** | [app.py](laya-service/app.py) | FastAPI service running `laya.Agent(device="cpu")` with background keep-warm thread. |
| **Memory Service** | [MemoryService.java](src/main/java/com/chatbot/service/MemoryService.java) | Background memory distillation into `memory/memory.md`. |
| **Warm-up** | [ModelWarmUp.java](src/main/java/com/chatbot/service/ModelWarmUp.java) | Async startup warm-up for Laya and Ollama on `ApplicationStartedEvent`. |

---

## Methods & Techniques Used

### 1. Layered 3-Tier Model Routing
[ChatService](src/main/java/com/chatbot/service/ChatService.java) applies manual routing and fallback. [ModelRouter](src/main/java/com/chatbot/router/ModelRouter.java) handles automatic model selection.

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
   - **Fast-path `CLOUD_FAST`** matches web research, live lookups, common scripting requests, and multi-file search.
   - If neither intent rule matched, a combined conversation and request length of at least 12,000 characters selects `CLOUD_STRONG`. This routing heuristic is separate from the history budget applied when building provider prompts.
4. **Follow-up Stickiness (Hysteresis)** (`isStickyCloudFollowUp`):
   - If the previous turn used `CLOUD_FAST` or `CLOUD_STRONG` and the new message is short (`<= 100` chars) with referential cues (`it`, `that`, `why`, `how`, `fix`, `still`, `another`, etc.), the router keeps the exact previous cloud tier when no earlier routing rule applies.
5. **Context-Aware Multi-Question Laya Classification** ([app.py](laya-service/app.py)):
   - Java forwards the latest request and up to four prior messages, each truncated to 300 characters, to `POST /decide`.
   - Laya evaluates two `choice` questions in one forward pass:
     - `model`: `LOCAL` vs `CLOUD` (tool-aware, distinguishing simple lookups/definitions from multi-step coding, web synthesis, and debugging).
     - `complexity`: `SIMPLE` vs `COMPLEX`.
   - Returns a blended probability: `P(CLOUD) = 0.65 * P(model=CLOUD) + 0.35 * P(complexity=COMPLEX)`.
   - Thresholds in [application.yml](src/main/resources/application.yml):
     - `< 0.41` -> `LOCAL` (`qwen3.5:4b`)
     - `>= 0.41` and `< 0.56` -> `CLOUD_FAST` (`gpt-4.1-mini`)
     - `>= 0.56` -> `CLOUD_STRONG` (`gpt-4.1`)
   - If Laya is unavailable or returns no probabilities, falls back to `previousModel` (or `LOCAL` on turn 1).
6. **Pre-Stream Fallback & Escalation** (`ChatService`):
   - Fallback is available before the model streams reasoning or an answer and before any tool that can change state starts.
   - `CLOUD_* -> LOCAL`: tries the local model when the selected cloud model fails.
   - `LOCAL -> CLOUD_FAST`: tries the fast cloud model when routing is automatic and the cloud circuit is closed.
7. **Routing Telemetry**:
   - Automatic routing records the selected route, decision source, probability when available, latency, and a preview of the first 60 characters of the request in `logs/routing.jsonl`.

### 2. Persistent Long-Term Memory
Implemented in [MemoryService.java](src/main/java/com/chatbot/service/MemoryService.java):
- Stored in `memory/memory.md` and included in Ollama's chat system prompt.
- After each turn, `memoryChatClient` checks for a lasting user fact or preference and produces a compact note when it finds one. Temporary requests such as “keep this answer short” belong to the conversation.
- Explicit requests such as “remember that I prefer tabs” save the extracted note directly. Automatic saves also require Laya to approve the original message at the configured cutoff.
- An extraction that yields no usable note skips the write. Existing notes are checked for duplicates before appending.

### 3. Tools & Safety Guards
The local and cloud lead models can call the same Spring AI tools. Team workers receive the read-only file, date, and web search tools.

| Tools | Operations |
| --- | --- |
| [DateTimeTools](src/main/java/com/chatbot/tools/DateTimeTools.java) | `getCurrentDateTime`, `calculateDate` |
| [FileTools](src/main/java/com/chatbot/tools/FileTools.java) | `findFiles`, `listFolder`, `readTextFile`, `createFile`, `editFile`, `deleteFile` |
| [SystemTools](src/main/java/com/chatbot/tools/SystemTools.java) | `getSystemInfo`, `openPath`, `runApplication`, `runCommand` |
| [WebSearchTools](src/main/java/com/chatbot/tools/WebSearchTools.java) | `webSearch` through Brave Search |

File tools check configured roots and protected directories. Creating a file over an existing file, deleting a file, and running a shell command each require interactive approval. An unavailable Trash directory blocks deletion. A blank Trash setting enables a separate permanent-deletion prompt.

Approved shell commands run with the launching user's OS permissions, starting in a validated working directory. ModelFlow keeps up to 4,000 characters of command output and attempts to terminate the shell and its detected descendants after 60 seconds.

### 4. Voice Input & Output
- **[MicrophoneRecorder.java](src/main/java/com/chatbot/voice/MicrophoneRecorder.java)** + **[SpeechToText.java](src/main/java/com/chatbot/voice/SpeechToText.java)**: `/listen` records microphone audio and transcribes via OpenAI (`gpt-transcribe`).
- **[TextToSpeech.java](src/main/java/com/chatbot/voice/TextToSpeech.java)**: `/speak` toggles spoken replies via OpenAI (`gpt-4o-mini-tts`, configurable `voice`).

---

## Setup & Installation

### Prerequisites
- **Java 21+** (project compiles with release `21` via Maven Wrapper `./mvnw`).
- **Python 3.9+** (for `laya-service`).
- **Ollama** installed. The local runtime defaults to `http://localhost:11434`.
- **OpenAI API key** for app configuration, cloud models, and voice features.
- **Brave Search API key** (optional, for `webSearch`).

### 1. Set Up the Laya Virtual Environment
```bash
cd laya-service
python3 -m venv venv
source venv/bin/activate
python -m pip install -r requirements.txt
```

### 2. Configure Environment Variables

Set the API key and any optional overrides from the repository root. See the defaults in [application.yml](src/main/resources/application.yml).
```bash
export OPENAI_API_KEY="sk-..."
export OPENAI_MODEL="gpt-4.1"              # CLOUD_STRONG
export OPENAI_FAST_MODEL="gpt-4.1-mini"    # CLOUD_FAST
export BRAVE_API_KEY="BSA-..."             # Optional: webSearch
export AGENT_ALLOWED_ROOTS="$HOME"         # Optional: allowed tool roots
```

For local development, you can also put `OPENAI_API_KEY=...` and the optional
`BRAVE_API_KEY=...` in the Git-ignored `.env` file at the project root.
ModelFlow loads this file when started from the project root.

### 3. Run ModelFlow

On macOS, run [ModelFlow.command](ModelFlow.command) from the repository root. It starts Ollama and Laya when needed, pulls the default model if missing, and builds the JAR when sources change. On exit it stops the services it started.

```bash
./ModelFlow.command
```

Launcher settings include `NO_COLOR=1` for plain output, `CLEAR_ON_LAUNCH=0` to keep startup output, `FORCE_BUILD=1` to rebuild the JAR, and `CHATBOT_HOME` to select the project directory.

For a manual start, run `ollama serve` in one terminal if Ollama is stopped, then run `ollama pull qwen3.5:4b` in another terminal. From the repository root, start Laya in its own terminal.

```bash
cd laya-service
source venv/bin/activate
uvicorn app:app --host 127.0.0.1 --port 8001
```

From the repository root in the app terminal, check Laya and start ModelFlow.

```bash
curl -f http://127.0.0.1:8001/health
./mvnw spring-boot:run
```

### Remote API

Run the terminal and API in the same ModelFlow process so they share active chats and approvals.
Generate a random bearer token once with `openssl rand -hex 32` and keep it in your password manager or
Git-ignored `.env` as `MODELFLOW_REMOTE_TOKEN`. Start ModelFlow with the profile enabled.

```bash
SPRING_PROFILES_ACTIVE=remote ./ModelFlow.command
```

ModelFlow listens at `http://127.0.0.1:8765`. Open that address on the Mac to use the companion or check the
API from the command line. API clients send the token in the `Authorization: Bearer <token>` header.
If the token is exported in the client shell, check local access with the following command.

```bash
curl -fsS -H "Authorization: Bearer ${MODELFLOW_REMOTE_TOKEN}" http://127.0.0.1:8765/api/sessions
```

| Method and path | Behavior |
| --- | --- |
| `POST /api/sessions` | Create a saved session and return its `id`. |
| `GET /api/sessions` | List sessions in order of most recent activity. |
| `GET /api/sessions/{id}` | Load a session, its completed `turns`, and current or recent run status. |
| `GET /api/sessions/latest` | Get the most recent chat's `id` and short `title` for the Watch. |
| `POST /api/sessions/with-message` | Create a chat and queue its first `message` in a single request. |
| `POST /api/sessions/{id}/messages` | Submit a JSON object with a `message` string and get a run `id`. |
| `GET /api/runs/{id}` | Poll run status and retrieve the completed `reply`. |
| `GET /api/approvals` | List pending approvals with their exact action, expiry, and session and run IDs. |
| `POST /api/approvals/{id}/decision` | Send a JSON object with `decision` set to `approve` or `reject`. |

Messages in the same session run in order. Use `/history` and `/resume <id>` in the terminal to continue a
conversation created through the API. In the remote profile, an interactive terminal shows the request
ID and accepts `approve <id>` or `deny <id>`. The API can answer the same request. Piped terminal input
uses the sequential `[y/N]` prompt for terminal-originated requests.

Approvals expire after five minutes by default. Set `CHATBOT_REMOTE_APPROVAL_TIMEOUT` to change this.
A repeated decision gets `409` while the resolved request is being released or `404` after it leaves the
pending list. Active runs and approvals exist in memory. After a restart, use the saved transcript to
continue the conversation.

### iPhone companion

Use a private HTTPS proxy on the Mac to reach the loopback server from your phone. If you use
Tailscale, sign in on both devices and run the following command on the Mac.

```bash
tailscale serve --bg http://127.0.0.1:8765
```

1. Open the HTTPS address printed by Tailscale Serve in Safari on your iPhone.
2. Tap **Share → Add to Home Screen** and enable **Open as Web App** if Safari offers it.
3. Open ModelFlow and paste the access token from your Mac. Tap **Chats** to start a new chat or open
   a recent one. Tap **Approvals** to review the exact action and choose **Approve once** or **Reject**.

The terminal and browser share the active conversation. When you select a chat or send a message on
either device, the other follows along. Both show replies as they arrive, and either can answer the
same approval request. See the [browser setup guide](mobile%20setup.md) for a device test.

The browser uses an HttpOnly session cookie. It can reconnect to the same chat while ModelFlow is
running. Pair again after restarting the server. Keep the Mac awake and connected when using the companion.
[Tailscale Serve documentation](https://tailscale.com/docs/features/tailscale-serve) ·
[Apple's Home Screen web app guide](https://support.apple.com/en-az/guide/iphone/iphea86e5236/26/ios/26)

### Apple Watch shortcuts

1. Import [New ModelFlow Chat](watch-shortcuts/New%20ModelFlow%20Chat.shortcut) and
   [Continue ModelFlow Chat](watch-shortcuts/Continue%20ModelFlow%20Chat.shortcut) into Shortcuts on
   your iPhone or your synced Mac. The signed files contain placeholders.
2. Edit the first two **Text** actions in each shortcut. Enter your private HTTPS address without a
   trailing slash in the first action and your ModelFlow access token in the second. The shortcuts
   send the token in an authorization header.
3. In each shortcut's **Details**, turn on **Show on Apple Watch**. Run each once on your iPhone to
   allow access to your Mac's address, then try it from Shortcuts on the Watch.

**New ModelFlow Chat** takes a dictated message and starts a fresh conversation. **Continue ModelFlow
Chat** shows the most recent chat's title and sends your dictated follow-up to that chat. The shortcut
confirms when the message is queued. Open the iPhone companion to read the reply and handle approvals.

Check the HTTPS address on the Watch using the networks you expect to use, especially if the iPhone
connects through a VPN.
[Apple's guide to Watch shortcuts](https://support.apple.com/en-euro/guide/watch/apd99050d435/watchos)

To rebuild the placeholder files from source, run
`python3 scripts/build_watch_shortcuts.py /tmp/modelflow-shortcuts --sign` on a Mac.

### Push approvals on iPhone and Apple Watch

The [native iPhone companion](ios/ModelFlow.xcodeproj) adds approval alerts through Apple Push
Notification service (APNs). It uses the same private HTTPS address and access token as the web app.
The paired iPhone can submit a background decision tapped on a forwarded Watch notification. Apple
routes the alert according to which device is active and its notification settings.
[Apple's watchOS notification actions guide](https://developer.apple.com/documentation/watchos-apps/adding-actions-to-notifications-on-watchos)

1. Install Xcode and sign in with an Apple Developer team that can provision Push Notifications.
   Set `MODELFLOW_BUNDLE_ID` and `DEVELOPMENT_TEAM` in [ModelFlow.xcconfig](ios/ModelFlow.xcconfig).
   Use a unique bundle ID. Set `MODELFLOW_APP_ID_PREFIX` if your team uses an App ID prefix that differs
   from its team ID. Open the project, select the **ModelFlow** scheme and a physical iPhone, and run
   the Debug build. The app target needs Push Notifications and both targets need the shared Keychain group.
2. Create an APNs signing key for the app in your Apple Developer account. Keep the downloaded `.p8`
   outside the repository, and add these settings to the Git-ignored `.env` on the Mac.
   [Apple's guide to APNs provider tokens](https://developer.apple.com/documentation/usernotifications/establishing-a-token-based-connection-to-apns)

   ```properties
   MODELFLOW_APNS_ENABLED=true
   MODELFLOW_APNS_TEAM_ID=YOURTEAMID
   MODELFLOW_APNS_KEY_ID=YOURAPNSKEY
   MODELFLOW_APNS_KEY_FILE=/path/to/AuthKey_YOURAPNSKEY.p8
   MODELFLOW_APNS_TOPIC=com.yourname.modelflow
   MODELFLOW_APNS_ENVIRONMENT=sandbox
   ```

   The APNs topic matches the iPhone app bundle ID. Use `sandbox` for a development-signed Debug build
   and `production` for a TestFlight or distribution build with the production push entitlement.
3. Restart ModelFlow with the `remote` profile. Open the native app on your iPhone, connect to the
   private HTTPS address, and tap **Enable or retry alerts**. Allow notifications, then check that
   ModelFlow notifications are mirrored in the Watch app on your iPhone.
4. Ask ModelFlow to overwrite a disposable test file. Try **Reject** on the phone and then **Approve Once**
   on the Watch for a fresh request. The paired iPhone must be able to reach the Mac to send the decision.

APNs carries a generic alert and encrypted previews for short, single-line actions. The iPhone
notification extension decrypts the exact preview before exposing **Approve Once**. Open the iPhone
approval inbox to review longer actions or alerts with unavailable previews. Every decision is tied
to its original request ID and expires with that request.
[Apple's notification service extension guide](https://developer.apple.com/documentation/usernotifications/modifying-content-in-newly-delivered-notifications)

---

## CLI Commands

In an interactive terminal, type `/` at the chat prompt to open the command picker. Keep typing to filter, use ↑ and ↓ to select, and press Enter to run. Tab fills the selected command and Esc closes the picker. For `/team` and `/resume`, Enter fills the command and leaves the prompt ready for its argument.

| Command | Action |
| --- | --- |
| `/local` | Pin chat to Ollama (`qwen3.5:4b`) and disable automatic cloud fallback. |
| `/fast` | Pin routing to the fast cloud model (`gpt-4.1-mini`). |
| `/cloud` | Pin routing to the strong cloud model (`gpt-4.1`). |
| `/auto` | Restore automatic `ModelRouter` selection. |
| `/listen` | Record audio, send it to OpenAI for transcription, and use the transcript as the chat message. |
| `/speak` | Toggle OpenAI text-to-speech for replies. Playback uses macOS `afplay`. |
| `/team <task>` | Split a task across up to four parallel subagents and combine their findings. |
| `/usage all` | Show total token usage across saved sessions, with a breakdown by model. |
| `/usage` | Show the current session's input, output, and total tokens by model. |
| `/history` | List locally saved conversations with their IDs and last update times. |
| `/resume <id>` | Show a previous conversation and restore its context. Use the full ID or its first eight characters. |
| `/new` / `/clear` | Start a new conversation. |
| `/help` | Display available commands. |
| `/exit` / `/quit` | Exit the application. |

### While a reply is running

The interactive composer stays at the bottom. Streaming replies and thinking follow the last conversation entry. Scroll the transcript with the mouse wheel, ↑/↓, or Page Up and Page Down. Use Ctrl+P and Ctrl+N to recall previous prompts. Drag across terminal text and release to copy it to the clipboard. A preview and character count appear for five seconds. The composer and replies use the terminal's default colors. With color enabled, activity is animated.

- Press **Ctrl+C** or enter **stop** to stop the current reply. The partial reply stays visible. Only completed turns are saved.
- Enter a correction such as **Actually, use SQLite instead** to redirect the current task. ModelFlow restarts the request with your correction and keeps the model already selected for that task. If a tool that can change state already started, it sends just the new instruction so the prior action is not replayed automatically.
- Send a separate request to queue it. Use **Next:** to make an ambiguous request queue explicitly. **show queue** lists waiting requests, and **clear queue** removes them. Queued requests run in order after the current task completes or stops.
- When ModelFlow asks for tool approval, enter **approve** or **deny**. Other messages can still queue or redirect work. Piped input uses sequential execution and the `[y/N]` approval prompt.

For example, enter `/team Compare SQLite and PostgreSQL for a small desktop app. Cover setup, concurrency, and backups.`
The planner assigns independent subtasks to workers using the selected model tier. Workers can use ModelFlow's
read-only file, date, and web search tools. The lead model streams the combined answer and can use the usual
tools and approval prompts. If a worker fails, the lead uses any completed findings. If planning fails or no
workers return findings, the lead answers directly. The backend may queue concurrent requests, particularly
with a local Ollama model.

ModelFlow saves completed user messages and assistant replies in `history/sessions/`.
The archive survives restarts, and a new conversation leaves previous sessions available through `/history`.
If two terminal windows update the same session, the second window saves its conversation under a new ID.
The new session retains the shared context, and `/usage all` counts those shared requests once.
Model prompts include the most recent eligible complete turns that fit the provider's history budget.

Each completed reply shows provider-reported input, output, and total tokens. `/usage` adds up the current
session's requests by model, including requests restored with `/resume`. Use `/usage all` to see totals across
the saved archive. Counts include reported chat tool rounds, team planning and workers, and fallback attempts.
Partial totals reflect incomplete streams or missing provider counts. Older sessions may have requests without recorded usage. Chat usage excludes background memory, startup warm-up, and voice processing.

## Data Handling

| Destination | Data sent by ModelFlow |
| --- | --- |
| **Ollama** | The latest local request, recent saved turns within the local history budget, and saved memory for local chat. |
| **Laya** | The current request and recent history for automatic routing. Memory classification can also receive the original message. Laya defaults to localhost. |
| **OpenAI chat** | The latest request when selected by `/fast`, `/cloud`, or `/auto`, plus eligible prior cloud turns within the history budget. Cloud tool calls can send their results to the model. |
| **OpenAI voice** | Recording audio from `/listen` and reply text when read-aloud is enabled, including replies generated by Ollama. |
| **Brave Search** | The search query when the web search tool runs. |

Automatic OpenAI chat context excludes saved memory, local turns, and archived turns from before cloud eligibility was recorded. Cloud `/team` planning follows the same history rule. If a local team request escalates to the cloud, the latest request and eligible cloud turns are used and the local findings stay local.

Conversation transcripts live in `history/sessions/`, long-term notes in `memory/memory.md`, and routing telemetry in `logs/routing.jsonl` by default. `/new` starts a fresh conversation and leaves saved sessions and long-term memory on disk.

## Configuration Reference

These properties are defined in [application.yml](src/main/resources/application.yml) or have defaults in the app.

- `spring.ai.ollama.chat.options.model`: local model (`qwen3.5:4b`), `keep-alive: 30m`, `num-ctx: 8192`.
- `spring.ai.openai.chat.options.model`: `CLOUD_STRONG` model (`gpt-4.1`).
- `agent.cloud.fast-model`: `CLOUD_FAST` model (`gpt-4.1-mini`).
- `agent.local.thinking`: enable/disable local reasoning stream (`true`/`false`).
- `agent.memory.file` and `chatbot.memory.enabled` select the memory file (`memory/memory.md`) and toggle memory (enabled by default).
- `agent.tools.allowed-roots` defaults to the user's home directory. `agent.tools.trash-dir` defaults to `~/.Trash`.
- `chatbot.history.directory` selects the session archive (`history/sessions`).
- `chatbot.warmup.enabled` toggles background startup warm-up (enabled by default).
- `voice.transcription-model`, `voice.speech-model`, `voice.voice`, and `voice.auto-speak` configure voice behavior.
- `laya.base-url`: Laya service URL (`http://localhost:8001`).
- `laya.cloud-probability-threshold`: `CLOUD_FAST` cutoff (`0.41`).
- `laya.cloud-strong-probability-threshold`: `CLOUD_STRONG` cutoff (`0.56`).
- `laya.memory-save-threshold`: Laya `P(SAVE)` cutoff (`0.5`).
- `laya.router.*`: pre-router thresholds (`cloud-min-char-length`, `cloud-min-line-count`, `history-cloud-char-budget`), `sticky-followup-max-chars`, circuit breaker (`cloud-circuit-failure-threshold`, `cloud-circuit-cooldown-seconds`), and `telemetry-file` (`logs/routing.jsonl`).

---

## Testing & Evaluation

Run the Java suite from the repository root.

```bash
./mvnw test
```

Run just the tests that do not depend on the live Laya service.

```bash
./mvnw -Dgroups='!integration' test
```

- [ModelRouterTest.java](src/test/java/com/chatbot/router/ModelRouterTest.java) tests pre-rules, history budget, stickiness, tier splitting, fallback, circuit breaker, and JSONL telemetry.
- [ModelRouterLiveEvalTest.java](src/test/java/com/chatbot/router/ModelRouterLiveEvalTest.java) (`@Tag("integration")`) evaluates `ModelRouter` against a live `laya-service` on `http://localhost:8001` and skips automatically if the service is not running.

- [ChatPrivacyTest.java](src/test/java/com/chatbot/service/ChatPrivacyTest.java) checks the context sent by local chat, OpenAI chat, team planning, and fallback.
- [SessionHistoryTest.java](src/test/java/com/chatbot/service/SessionHistoryTest.java), [FileToolsTest.java](src/test/java/com/chatbot/tools/FileToolsTest.java), and [SystemToolsTest.java](src/test/java/com/chatbot/tools/SystemToolsTest.java) cover session recovery, deletion approval, and bounded command output.

### Run the 36-Prompt Laya Calibration Eval
```bash
./laya-service/venv/bin/python laya-service/eval_routing.py
```
Reports `Local-vs-Cloud` and `Exact 3-tier` accuracy across 36 labeled prompts (`LOCAL`, `CLOUD_FAST`, `CLOUD_STRONG`) to validate threshold or prompt changes in [app.py](laya-service/app.py).
