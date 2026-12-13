'use strict';

const fs = require('node:fs');
const path = require('node:path');

const { envFile, home } = require('./paths');

/** Settings users may change with `modelflow config set`. Anything else is refused to catch typos. */
const KNOWN_KEYS = {
  OPENAI_API_KEY: { secret: true, about: 'OpenAI API key (OpenAI models, images and voice)' },
  ANTHROPIC_API_KEY: { secret: true, about: 'Anthropic API key (Claude models)' },
  BRAVE_API_KEY: { secret: true, about: 'Brave Search API key, enables web search' },
  MODELFLOW_STRONG_MODEL: { about: 'Strong slot, e.g. anthropic:claude-sonnet-5-5 (modelflow models)' },
  MODELFLOW_FAST_MODEL: { about: 'Fast slot, e.g. openai:gpt-4.1-mini' },
  MODELFLOW_LOCAL_MODEL: { about: 'Local slot, any Ollama model, e.g. ollama:llama3.2:3b' },
  OPENAI_IMAGE_MODEL: { about: 'Image model for /image (OpenAI)' },
  MODELFLOW_LOCAL_ENABLED: { about: 'true to use a local Ollama model' },
  MODELFLOW_ROUTER_ENABLED: { about: 'true to use the Laya smart router' },
  MODELFLOW_BROWSER: { about: 'true to always start the browser companion (and /phone)' },
  MODELFLOW_REMOTE_TOKEN: { secret: true, about: 'Backup token for the browser companion' },
  AGENT_ALLOWED_ROOTS: { about: 'Folders the file tools may use (comma-separated)' },
  AGENT_TRASH_DIR: { about: 'auto, a folder, or empty for permanent deletion' },
  MODELFLOW_MCP_ENABLED: { about: 'true to discover configured MCP servers' },
  // Older names, still honoured when the MODELFLOW_*_MODEL settings are not set.
  OPENAI_MODEL: { legacy: true, about: 'Legacy: strong OpenAI model' },
  OPENAI_FAST_MODEL: { legacy: true, about: 'Legacy: fast OpenAI model' },
};

/** Reads ~/.modelflow/.env (Java properties syntax: KEY=value, # comments). */
function read() {
  const values = {};
  let text;
  try {
    text = fs.readFileSync(envFile, 'utf8');
  } catch {
    return values;
  }
  for (const raw of text.split(/\r?\n/)) {
    const line = raw.trim();
    if (!line || line.startsWith('#') || line.startsWith('!')) continue;
    const match = /^([^=:\s]+)\s*[=:]\s*(.*)$/.exec(line);
    if (match) values[match[1]] = unescape(match[2]);
  }
  return values;
}

/** Writes the file readable only by this user, because it holds API keys. */
function write(values) {
  fs.mkdirSync(home, { recursive: true });
  const lines = ['# ModelFlow settings. Edit with `modelflow config set KEY VALUE` or `modelflow setup`.'];
  for (const [key, value] of Object.entries(values)) {
    if (value !== undefined && value !== null) lines.push(`${key}=${escape(String(value))}`);
  }
  const temporary = `${envFile}.${process.pid}.tmp`;
  fs.writeFileSync(temporary, lines.join('\n') + '\n', { mode: 0o600 });
  fs.renameSync(temporary, envFile);
  try {
    fs.chmodSync(envFile, 0o600);
  } catch {
    // Windows ignores POSIX modes; the file is in the user's profile.
  }
}

function set(key, value) {
  const values = read();
  if (value === undefined) delete values[key];
  else values[key] = value;
  write(values);
}

/** Java properties files treat backslashes as escapes, which matters for Windows paths. */
function escape(value) {
  return value.replace(/\\/g, '\\\\').replace(/\n/g, '\\n');
}

function unescape(value) {
  return value.replace(/\\(.)/g, (_, c) => (c === 'n' ? '\n' : c === 't' ? '\t' : c));
}

function mask(value) {
  if (!value) return '(not set)';
  return value.length <= 8 ? '********' : `${value.slice(0, 4)}…${value.slice(-4)}`;
}

module.exports = { KNOWN_KEYS, read, write, set, mask, envFile, dir: path.dirname(envFile) };
