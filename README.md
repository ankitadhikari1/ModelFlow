# ModelFlow

ModelFlow is a desktop AI assistant for the terminal and browser. It routes each request to one of three model slots (a local Ollama model, a fast cloud model, and a strong cloud model), with one conversation history shared across models. You choose the model in each slot from OpenAI, Anthropic (Claude), or any Ollama model, and can change it at any time. The browser companion connects to the same running application, so you can continue a chat or respond to a tool approval from either interface.

[Install](#install) · [Quick start](#quick-start-from-source) · [Using ModelFlow](#using-modelflow) · [Privacy and data](#privacy-and-data) · [Configuration](#configuration) · [Development](#development)

## Install

```bash
npm install -g modelflow-cli
modelflow
```

The first run asks for an OpenAI and/or Anthropic API key, lets you pick models from each provider's current list, and downloads everything else it needs, including Java if you don't have it. Settings and chats live in `~/.modelflow`; you never need to edit project files. Run `modelflow setup` to change keys, `modelflow models` to change models, and `modelflow doctor` to check your setup. [CLI details](npm/README.md)

## Quick start (from source)

ModelFlow runs on macOS, Windows, and Linux. You’ll need Java 21 or later ([Adoptium](https://adoptium.net)), Python 3.9 or later, [Ollama](https://ollama.com), and an OpenAI API key. ModelFlow uses Maven Wrapper, so Maven doesn’t need to be installed. It reads a Git-ignored `.env` file from the repository root.

1. From the repository root, install the Laya routing service dependencies.

   macOS and Linux:

   ```bash
   python3 -m venv laya-service/venv
   ./laya-service/venv/bin/python -m pip install -r laya-service/requirements.txt
   ```

   Windows (PowerShell or Command Prompt):

   ```bat
   py -3 -m venv laya-service\venv
   laya-service\venv\Scripts\python -m pip install -r laya-service\requirements.txt
   ```

2. Add your API key to `.env`.

   ```properties
   OPENAI_API_KEY=your-openai-api-key
   ```

3. Start ModelFlow.

   | OS | Command |
   | --- | --- |
   | macOS | Double-click `ModelFlow.command`, or run `./ModelFlow.command` |
   | Linux | `./ModelFlow.command` (or `bash ModelFlow.command`) |
   | Windows | Double-click `ModelFlow.cmd`, or run `.\ModelFlow.cmd` |

   The launcher starts Ollama and Laya when needed, pulls the default Ollama model, and builds the application JAR. It stops the services it started when you exit.

### Platform notes

| Feature | macOS | Windows | Linux |
| --- | --- | --- | --- |
| Shell commands (`runCommand`) | zsh | cmd.exe | bash |
| Deleted files | Trash | Recycle Bin | `~/.local/share/Trash` (restorable from the file manager) |
| Clipboard tools and terminal copy | Built in | Built in (PowerShell) | Install `wl-clipboard` (Wayland), `xclip`, or `xsel` |
| Desktop notifications and reminders | Built in | Built in (PowerShell) | `notify-send` (package `libnotify-bin` or `libnotify`). Without it, they show in the ModelFlow console. |
| Read-aloud and dictation (`/speak`, `/listen`) | Built in | Built in | Needs a working sound device (PulseAudio, PipeWire, or ALSA) |
| Opening files, links and apps | `open` | Default app association | `xdg-open` |

Set `AGENT_TRASH_DIR` to use a different Trash folder, or set it to an empty value to allow permanent deletion with approval.

### Enable the browser companion

Start ModelFlow with the remote profile.

```bash
SPRING_PROFILES_ACTIVE=remote ./ModelFlow.command
```

Open [http://127.0.0.1:8765](http://127.0.0.1:8765) on the host and enter the four-digit PIN shown for 30 seconds in the interactive terminal. Run `/browser-connect` to show the current PIN again, or `/browser-connect refresh` to generate a new one. Each PIN works for one sign-in and allows up to five failed attempts.

To configure a backup token, generate one with `openssl rand -hex 32` and save the output as `MODELFLOW_REMOTE_TOKEN` in `.env`. The server listens on loopback by default. For access from a phone or another device, use a private HTTPS connection to the host. [Browser setup guide](browser-setup.md)

## Using ModelFlow

- **Start or resume a chat.** Select **+** or open a conversation from **Recent chats** in the browser. In the terminal, use `/new`, `/history`, and `/resume <id>`.
- **Switch models.** Use the browser’s model picker or the terminal routing commands. Each model receives the eligible user and assistant exchanges from the same session.
- **Review tool activity.** Open the tool group to see what ran. Expand **Show details** on file changes to inspect the patch. Pending approvals can be answered from either interface and expire after five minutes by default.
- **Manage saved chats.** Use the trash icon beside a browser chat or `/delete [id]` in the terminal. Deleting requires confirmation and opens a fresh conversation if you delete the active chat.
- **Check usage.** Open **Usage** in the browser or use `/usage` and `/usage all` to review provider-reported token counts.
- **Verify changes.** In the browser workspace menu, choose **Verify changes** to run the host project's Maven tests. The report shows the command, Git changes, test counts, and Maven output for recent runs. Run the check again after editing source or Maven build files.

Requests in the same chat run in order. Select **Stop** in the browser or press **Ctrl+C** in the interactive terminal to stop the active request. Only completed exchanges are saved. In the browser, **⌘+Enter** or **Ctrl+Enter** sends the draft. Type `/` in either interface to discover commands.

### Model routing

| Slot | Default model | Pin with | Can use |
| --- | --- | --- | --- |
| Local | Ollama `qwen3.5:4b` | `/local` | Any [Ollama model](https://ollama.com/library) |
| Fast | OpenAI `gpt-4.1-mini` | `/fast` | Any OpenAI or Anthropic chat model |
| Strong | OpenAI `gpt-4.1` | `/cloud` | Any OpenAI or Anthropic chat model |

With only an Anthropic key, the fast and strong defaults are `claude-haiku-5-5` and `claude-sonnet-5-5`.

### Choosing models

Choices are saved in `.env` as `provider:model` and apply from the next message, with no restart.

| Where | How |
| --- | --- |
| In the chat | `/model` shows each slot. `/models` lists what your keys can use, newest first (`/models all` adds dated versions). Pick with `/model strong 3` or by name: `/model fast anthropic:claude-haiku-5-5`, `/model local llama3.2:3b`. A local model that isn't downloaded yet is pulled from Ollama first. |
| Before starting | `modelflow models` walks through each slot with numbered lists. `modelflow models list` prints everything your keys can use. |
| Directly | `modelflow config set MODELFLOW_STRONG_MODEL anthropic:claude-opus-5-5` (also `MODELFLOW_FAST_MODEL`, `MODELFLOW_LOCAL_MODEL`). |

ModelFlow's tools need a model that supports tool calling. If you pick a local model without it (for example `gemma3`), ModelFlow warns you and that model answers without tools: it can chat but can't read files, search, or run commands. `/team` then runs on the fast model.

`/auto` restores automatic routing. ModelFlow applies routing rules first and consults Laya when classification is needed. It can retry eligible requests on another tier before a reply starts streaming or a state-changing tool starts. Pinning to `/local` disables automatic cloud fallback.

### Terminal commands

| Command | Action |
| --- | --- |
| `/new`, `/clear` | Start a fresh conversation. |
| `/history`, `/resume <id>` | List or reopen saved chats. Use a full ID or its first eight characters. |
| `/delete [id]` | Delete the current or specified chat after confirmation. |
| `/private`, `/public` | Exclude upcoming exchanges from shared context or resume sharing. |
| `/privacy <message>`, `/privacy` | Exclude one exchange or the latest completed exchange from future context. |
| `/diff` | Show the latest file changes in the current chat. |
| `/usage`, `/usage all` | Show token usage for this chat or across saved chats. |
| `/image <prompt>` | Generate a PNG and save it under `generated_image/` in the project root. |
| `/team <task>` | Split a task across up to four read-only workers and combine their findings. |
| `/listen`, `/speak` | Dictate a message or toggle read-aloud. Works on every OS through Java’s built-in audio. |
| `/model`, `/models` | Show or change the model in each slot (see [Choosing models](#choosing-models)). Terminal only. |
| `/phone`, `/phone off` | Share the browser companion with your phone over Tailscale, or stop sharing. Terminal only. See [browser-setup.md](browser-setup.md). |
| `/help`, `/exit`, `/quit` | Show available commands or exit. |

### Tools and approvals

ModelFlow can search and edit files, run commands, make HTTP requests, schedule reminders, and discover tools from configured Model Context Protocol (MCP) servers. Web search requires a Brave Search API key. After a search, `fetchWebPage` reads a result as plain text. It needs one approval per site and refuses local or private network addresses. `gitInfo` reads Git status, diffs, logs, branches and commits without approval. It runs with repository hooks and external diff programs turned off. File tools enforce configured roots and protect sensitive paths. Operations such as overwriting files, running shell commands, and sending HTTP requests require approval. Approved shell commands run with the host user’s permissions.

## Privacy and data

`/private` excludes upcoming exchanges from future routing and model context, and skips long-term memory extraction for those exchanges. The current request still goes to the selected model for its reply. Private exchanges remain visible in the local transcript, and private mode persists when you resume the session. `/public` resumes sharing new exchanges while earlier private exchanges stay excluded.

| Destination | Data |
| --- | --- |
| Local archive | Completed turns and associated file changes in `history/sessions/`, long-term memory in `memory/memory.md`, reminders in `history/reminders/`, and routing telemetry in `logs/routing.jsonl`. |
| Ollama | The current local request, eligible session history, and saved long-term memory. |
| Laya | The current request and a recent excerpt of eligible session history when automatic routing calls for classification. |
| OpenAI or Anthropic | Whichever provider runs the selected fast or strong model receives the current request, eligible session history, and any tool results used in its reply. Voice transcription (OpenAI) also sends microphone audio, and terminal read-aloud sends reply text. |
| Connected services | Search queries to Brave Search and the inputs required by approved HTTP and MCP calls. |

Browser read-aloud uses the browser’s speech synthesis. Long-term memory is stored separately from the session archive and is included in Ollama prompts.

## Configuration

Set environment variables in the shell or in the project’s `.env` file.

| Variable | Purpose |
| --- | --- |
| `OPENAI_IMAGE_MODEL` | OpenAI image model for `/image`. Defaults to `gpt-image-2.5-flare`. |
| `OPENAI_API_KEY` | OpenAI models, plus `/image`, voice input and read-aloud. Set this, `ANTHROPIC_API_KEY`, or both. |
| `ANTHROPIC_API_KEY` | Anthropic (Claude) models. |
| `MODELFLOW_STRONG_MODEL`, `MODELFLOW_FAST_MODEL`, `MODELFLOW_LOCAL_MODEL` | Model for each slot as `provider:model`, for example `anthropic:claude-sonnet-5-5` or `ollama:llama3.2:3b`. Usually set with `/model` or `modelflow models`. |
| `MODELFLOW_REMOTE_TOKEN` | Optional backup for browser sign-in and bearer token for direct API requests when the remote profile is enabled. |
| `OPENAI_FAST_MODEL`, `OPENAI_MODEL` | Older names for the fast and strong OpenAI models, used when the `MODELFLOW_*_MODEL` settings are not set. |
| `AGENT_TRASH_DIR` | `auto` (default) uses the system Trash or Recycle Bin. A folder path uses that folder, and an empty value allows permanent deletion with approval. |
| `AGENT_ALLOWED_ROOTS` | Comma-separated roots for file and system tools. Defaults to the host user’s home directory. |
| `BRAVE_API_KEY` | Enable Brave web search. |
| `MODELFLOW_MCP_ENABLED` | Enable discovery for configured MCP servers. |
| `CHATBOT_REMOTE_APPROVAL_TIMEOUT` | Set the approval timeout as a duration, such as `5m`. |

Model settings, voice options, memory, and routing thresholds are in [application.yml](src/main/resources/application.yml). The browser server and approval defaults are in [application-remote.yml](src/main/resources/application-remote.yml).

For a Streamable HTTP MCP server, add a named connection and substitute the server URL and endpoint. Each invocation uses the same approval flow.

```properties
MODELFLOW_MCP_ENABLED=true
spring.ai.mcp.client.streamable-http.connections.docs.url=http://127.0.0.1:8080
spring.ai.mcp.client.streamable-http.connections.docs.endpoint=/mcp
```

## Architecture

Both interfaces use the same Spring Boot chat service. It builds context from the session archive, selects a model through the router or a user override, and streams the reply. The Python Laya service handles routing classification when requested.

```mermaid
flowchart LR
    Terminal --> Chat["Chat service"]
    Browser --> Chat
    Chat <--> Sessions[("Session archive")]
    Chat --> Router["Model router"]
    Router -.-> Laya["Laya"]
    Chat --> Ollama
    Chat --> OpenAI
```

| Component | Source |
| --- | --- |
| Terminal interface and command picker | [CLI package](src/main/java/com/chatbot/cli) |
| Browser UI and HTTP API | [Static assets](src/main/resources/static) · [Remote controller](src/main/java/com/chatbot/remote/RemoteChatController.java) |
| Streaming, context, and persistence | [ChatService.java](src/main/java/com/chatbot/service/ChatService.java) · [SessionHistory.java](src/main/java/com/chatbot/service/SessionHistory.java) |
| Model selection and classification | [ModelRouter.java](src/main/java/com/chatbot/router/ModelRouter.java) · [Laya service](laya-service/app.py) |

## Development

### Run services manually

Start Ollama with `ollama serve` if it is stopped, then run `ollama pull qwen3.5:4b`. Start Laya in a separate terminal from the repository root.

```bash
cd laya-service
./venv/bin/python -m uvicorn app:app --host 127.0.0.1 --port 8001      # macOS and Linux
venv\Scripts\python -m uvicorn app:app --host 127.0.0.1 --port 8001   # Windows
```

Return to the repository root in the app terminal. Check the routing service and run the Java app.

```bash
curl -fsS http://127.0.0.1:8001/health
./mvnw spring-boot:run
```

To start the browser companion as well, run the Maven command with `SPRING_PROFILES_ACTIVE=remote`.

### Publish a release

1. Set `version` in [npm/package.json](npm/package.json) and commit.
2. Tag and push: `git tag v0.2.0 && git push origin v0.2.0`.

The [release workflow](.github/workflows/release.yml) builds and tests the app, attaches the JAR and its SHA-256 checksum to a GitHub release, publishes `modelflow-cli` to npm, and then installs it from npm on macOS, Windows, and Linux to check it. It needs an `NPM_TOKEN` repository secret.

When run from the repository, `ModelFlow.command` and `ModelFlow.cmd` keep data in the project folder. The installed `modelflow` command uses `~/.modelflow`. `./mvnw spring-boot:run` also uses `~/.modelflow` unless you set `MODELFLOW_HOME`.

### Build and test

```bash
./mvnw -Dgroups='!integration' test
./mvnw -Dgroups='!integration' package
```

On Windows, use `mvnw.cmd` in place of `./mvnw`, and in PowerShell quote the whole option: `"-Dgroups=!integration"`. The first command runs the suite without the live Laya evaluation. The second also builds `target/modelflow-0.0.1-SNAPSHOT.jar`. With Laya running, use `./mvnw test` to include the live routing tests. Run the calibration script to report local-versus-cloud and exact three-tier accuracy. [Laya evaluation script](laya-service/eval_routing.py)

```bash
./laya-service/venv/bin/python laya-service/eval_routing.py
```

### HTTP API

Configure `MODELFLOW_REMOTE_TOKEN` and send it as a bearer token in the `Authorization` header for direct API requests. Browser sign-in with the PIN or backup token creates an HttpOnly session cookie. [Remote API implementation](src/main/java/com/chatbot/remote/RemoteChatController.java)

| Endpoint | Operation |
| --- | --- |
| `GET /api/sessions` | List saved chats. |
| `POST /api/sessions` | Create a chat. |
| `GET /api/sessions/{id}` | Read the transcript and run status. |
| `DELETE /api/sessions/{id}` | Delete an idle chat. |
| `POST /api/sessions/{id}/messages` | Queue a message and return its run ID. |
| `GET /api/runs/{id}` | Read the current status or completed reply. |
| `GET /api/approvals` | List pending approvals. |
| `POST /api/approvals/{id}/decision` | Submit an `approve` or `reject` decision. |
