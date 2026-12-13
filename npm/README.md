# ModelFlow

A terminal AI assistant that sends each message to the right model: a free, private local model through Ollama for simple requests, and OpenAI for harder ones. It can read and edit files, search the web, read web pages, check Git, run commands with your approval, generate images, and keep chat history.

Runs on macOS, Windows, and Linux.

## Install

```bash
npm install -g modelflow-cli
modelflow
```

The first run asks for your OpenAI API key ([create one](https://platform.openai.com/api-keys)), then downloads the app (about 140 MB). If Java 21 or later isn't installed, it downloads a private copy into `~/.modelflow` (about 150 MB). Nothing else is required.

## Commands

| Command | What it does |
| --- | --- |
| `modelflow` | Start chatting |
| `modelflow --browser` | Also open the browser companion at http://127.0.0.1:8765 |
| `modelflow setup` | Change API keys, turn on the local model, or install the smart router |
| `modelflow config` | Show settings (keys are masked) |
| `modelflow config set KEY VALUE` | Change one setting, for example `modelflow config set OPENAI_MODEL gpt-4.1` |
| `modelflow doctor` | Check what is installed and what to fix |
| `modelflow update` | Download the app again |

Inside the chat, type `/help` for chat commands such as `/image`, `/team`, `/history`, and `/usage`.

## Optional extras

- **Local model:** install [Ollama](https://ollama.com), then run `modelflow setup` and answer yes to the local model. ModelFlow starts Ollama when needed and stops it when you exit.
- **Smart router:** `modelflow setup` can install the Laya router, which needs Python 3.9 or later and about 1 GB. Without it, ModelFlow routes with built-in rules.
- **Web search:** add a [Brave Search API key](https://brave.com/search/api/) in `modelflow setup`.

## Your data

Settings, chat history, memory, generated images, and logs are stored in `~/.modelflow` (on Windows, `%USERPROFILE%\.modelflow`). The settings file is readable only by you. Set `MODELFLOW_HOME` to use another folder.

ModelFlow's file tools can use folders under your home folder by default. Overwriting or deleting files, running commands, and sending network requests need your approval. To limit the folders, run `modelflow config set AGENT_ALLOWED_ROOTS ~/projects`.

## Uninstall

```bash
npm uninstall -g modelflow-cli
```

Then delete `~/.modelflow` to remove your settings and history.
