# ModelFlow

A terminal AI assistant that sends each message to the right model: a free, private local model through Ollama for simple requests, and OpenAI or Anthropic (Claude) models for harder ones. You pick the models. It can read and edit files, search the web, read web pages, check Git, run commands with your approval, generate images, and keep chat history.

Runs on macOS, Windows, and Linux.

## Install

```bash
npm install -g modelflow-cli
modelflow
```

The first run asks for an [OpenAI](https://platform.openai.com/api-keys) and/or [Anthropic](https://console.anthropic.com/settings/keys) API key, lets you pick a model for each slot from the providers' current lists, then downloads the app (about 140 MB). If Java 21 or later isn't installed, it downloads a private copy into `~/.modelflow` (about 150 MB). Nothing else is required.

## Commands

| Command | What it does |
| --- | --- |
| `modelflow` | Start chatting |
| `modelflow --browser` | Start the browser companion this time only (setup can turn it on for good) |
| `modelflow setup` | Change API keys, models, the local model, or install the smart router |
| `modelflow models` | Choose the strong, fast and local models from each provider's current list |
| `modelflow models list` | Show every model your keys can use |
| `modelflow config` | Show settings (keys are masked) |
| `modelflow config set KEY VALUE` | Change one setting, for example `modelflow config set ANTHROPIC_API_KEY sk-ant-…` or `modelflow config set MODELFLOW_STRONG_MODEL anthropic:claude-opus-5-5` |
| `modelflow doctor` | Check what is installed and what to fix |
| `modelflow update` | Download the app again |

Inside the chat, type `/help` for chat commands. `/model` and `/models` show and switch models without restarting, for example `/model strong anthropic:claude-opus-5-5` or `/model local llama3.2:3b` (downloads it if needed). `/image` and voice need an OpenAI key.

## Optional extras

- **Local model:** install [Ollama](https://ollama.com), then run `modelflow setup` and answer yes to the local model. Pick any model from the [Ollama library](https://ollama.com/library); ModelFlow downloads it, starts Ollama when needed, and stops it when you exit.
- **Smart router:** `modelflow setup` can install the Laya router, which needs Python 3.9 or later and about 1 GB. Without it, ModelFlow routes with built-in rules.
- **Web search:** add a [Brave Search API key](https://brave.com/search/api/) in `modelflow setup`.

## Browser and phone

`modelflow setup` asks whether to turn on browser & phone access. If you say yes:

- The browser companion starts with every chat at `http://127.0.0.1:8765` on this computer. Enter the PIN shown in the terminal to connect.
- Setup installs [Tailscale](https://tailscale.com) if needed (Homebrew or the official installer on macOS, winget or the official installer on Windows, the official script on Linux) and helps you sign in. Tailscale is a free, private network between your own devices; nothing is opened to the internet.
- On your phone, install the Tailscale app and sign in with the same account. Then type `/phone` in a chat: ModelFlow shows a private `https://…ts.net` address and the PIN. `/phone off` stops sharing, and it also stops when you exit.

After the first visit, the phone keeps an offline page: if ModelFlow isn't running or your computer is asleep, it says what to check and reconnects by itself when the computer is back.

`modelflow doctor` shows whether the browser and Tailscale are ready.

## Your data

Settings, chat history, memory, generated images, and logs are stored in `~/.modelflow` (on Windows, `%USERPROFILE%\.modelflow`). The settings file is readable only by you. Set `MODELFLOW_HOME` to use another folder.

ModelFlow's file tools can use folders under your home folder by default. Overwriting or deleting files, running commands, and sending network requests need your approval. To limit the folders, run `modelflow config set AGENT_ALLOWED_ROOTS ~/projects`.

## Uninstall

```bash
npm uninstall -g modelflow-cli
```

Then delete `~/.modelflow` to remove your settings and history.
