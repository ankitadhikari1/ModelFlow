'use strict';

// Lists the models each provider offers, and lets the user pick one per routing slot.
// Mirrors com.chatbot.models.ModelDirectory in the Java app, which offers the same choice with /model.

const https = require('node:https');
const http = require('node:http');
const { spawnSync } = require('node:child_process');

const runtime = require('./runtime');
const ui = require('./ui');

const SLOTS = {
  strong: { key: 'MODELFLOW_STRONG_MODEL', about: 'hard questions, coding and long tasks' },
  fast: { key: 'MODELFLOW_FAST_MODEL', about: 'quick answers, web research and simple tools' },
  local: { key: 'MODELFLOW_LOCAL_MODEL', about: 'private and free, runs on this computer with Ollama' },
};

const PROVIDERS = {
  openai: { name: 'OpenAI', key: 'OPENAI_API_KEY' },
  anthropic: { name: 'Anthropic', key: 'ANTHROPIC_API_KEY' },
};

/** Suggested when a provider's list cannot be fetched; the user can still type any model name. */
const SUGGESTED = {
  openai: { strong: 'gpt-4.1', fast: 'gpt-4.1-mini' },
  anthropic: { strong: 'claude-sonnet-5-5', fast: 'claude-haiku-5-5' },
  local: 'qwen3.5:4b',
};

const NOT_CHAT = /(embedding|whisper|tts|dall-e|image|audio|realtime|transcribe|moderation|search|instruct|babbage|davinci|computer-use|sora)/;
const OPENAI_CHAT = /^(gpt-|chatgpt-|o\d)/;
const DATED = /-\d{4}-\d{2}-\d{2}$/;

// The providers' standard variables, for proxies and gateways.
const base = (variable, fallback) => (process.env[variable] || fallback).replace(/\/+$/, '').replace(/\/v1$/, '');
const openAiBase = () => base('OPENAI_BASE_URL', 'https://api.openai.com');
const anthropicBase = () => base('ANTHROPIC_BASE_URL', 'https://api.anthropic.com');

function requestJson(url, { headers = {}, method = 'GET', body } = {}) {
  return new Promise((resolve, reject) => {
    const target = new URL(url);
    const client = target.protocol === 'https:' ? https : http;
    const request = client.request(target, { method, headers: { 'User-Agent': 'modelflow-cli', ...headers }, timeout: 20000 },
      (response) => {
        const chunks = [];
        response.on('data', (chunk) => chunks.push(chunk));
        response.on('end', () => {
          const text = Buffer.concat(chunks).toString('utf8');
          let json = null;
          try { json = JSON.parse(text); } catch { /* not JSON */ }
          if (response.statusCode !== 200) {
            const detail = json?.error?.message || (typeof json?.error === 'string' ? json.error : '');
            const error = new Error(response.statusCode === 401 || response.statusCode === 403
              ? 'the API key was rejected' : `HTTP ${response.statusCode}${detail ? `: ${detail}` : ''}`);
            error.status = response.statusCode;
            reject(error);
          } else resolve(json);
        });
      });
    request.on('timeout', () => request.destroy(new Error('timed out')));
    request.on('error', (error) => reject(error.code === 'ECONNREFUSED' ? new Error('not running') : error));
    if (body) request.write(body);
    request.end();
  });
}

/** Chat models for a cloud provider, newest first. Dated snapshots are left out unless `all`. */
async function listCloud(provider, key, all = false) {
  if (provider === 'openai') {
    const body = await requestJson(`${openAiBase()}/v1/models`, { headers: { Authorization: `Bearer ${key}` } });
    return (body.data || [])
      .filter((m) => OPENAI_CHAT.test(m.id.toLowerCase()) && !NOT_CHAT.test(m.id.toLowerCase()) && (all || !DATED.test(m.id)))
      .sort((a, b) => (b.created || 0) - (a.created || 0) || a.id.localeCompare(b.id))
      .map((m) => ({ provider, model: m.id, detail: '' }));
  }
  const body = await requestJson(`${anthropicBase()}/v1/models?limit=1000`,
    { headers: { 'x-api-key': key, 'anthropic-version': '2023-06-01' } });
  return (body.data || [])
    .sort((a, b) => Date.parse(b.created_at || 0) - Date.parse(a.created_at || 0))
    .map((m) => ({ provider, model: m.id, detail: m.display_name || '' }));
}

async function listLocal() {
  const body = await requestJson(`${runtime.OLLAMA_BASE}/api/tags`);
  return (body.models || [])
    .filter((m) => !/embed/i.test(m.name)) // embedding models cannot chat
    .sort((a, b) => Date.parse(b.modified_at || 0) - Date.parse(a.modified_at || 0))
    .map((m) => ({ provider: 'ollama', model: m.name, detail: m.size ? `${(m.size / 1e9).toFixed(1)} GB` : '' }));
}

/** true / false, or null when this Ollama version does not report capabilities. */
async function localSupportsTools(model) {
  try {
    const body = await requestJson(`${runtime.OLLAMA_BASE}/api/show`,
      { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ model }) });
    return Array.isArray(body.capabilities) ? body.capabilities.includes('tools') : null;
  } catch {
    return null;
  }
}

const withTag = (name) => (name.includes(':') ? name : `${name}:latest`);

/** Downloads an Ollama model with Ollama's own progress bar. */
function pullLocal(model) {
  const result = spawnSync(runtime.ollamaPath() || 'ollama', ['pull', model], { stdio: 'inherit' });
  return result.status === 0;
}

function parseChoice(value) {
  if (!value) return null;
  const colon = value.indexOf(':');
  const prefix = colon > 0 ? value.slice(0, colon).toLowerCase() : '';
  if (['openai', 'anthropic', 'ollama'].includes(prefix)) return { provider: prefix, model: value.slice(colon + 1) };
  if (/^claude/i.test(value)) return { provider: 'anthropic', model: value };
  if (/^(gpt-|chatgpt-|o\d)/i.test(value)) return { provider: 'openai', model: value };
  return null;
}

const idOf = (choice) => `${choice.provider}:${choice.model}`;

/** Shows a numbered list and returns the user's pick: a number, a model name, or Enter for the current one. */
async function pick(title, about, options, current, allowAnyName) {
  console.log(`\n  ${ui.bold(title)} ${ui.dim(`— ${about}`)}`);
  options.forEach((option, index) => {
    const marker = current && idOf(option) === idOf(current) ? ui.green('  ← current') : '';
    const provider = ui.dim(`${PROVIDERS[option.provider]?.name || 'Ollama'}`.padEnd(10));
    console.log(`  ${ui.dim(String(index + 1).padStart(4))}  ${provider} ${option.model}${option.detail ? ui.dim(`  ${option.detail}`) : ''}${marker}`);
  });
  const hint = current ? `Enter keeps ${current.model}` : 'Enter for 1';
  for (;;) {
    const answer = await ui.ask(`  Choose a number${allowAnyName ? ' or type a model name' : ''} ${ui.dim(`(${hint})`)}: `);
    if (!answer) return current || options[0] || null;
    if (/^\d+$/.test(answer)) {
      const option = options[Number(answer) - 1];
      if (option) return option;
      console.log(`  ${ui.yellow('!')}  Pick a number from 1 to ${options.length}.`);
      continue;
    }
    if (allowAnyName) return allowAnyName(answer);
    console.log(`  ${ui.yellow('!')}  Type a number from the list.`);
  }
}

/**
 * Asks which model to use for each slot. Cloud slots list the live models of every provider with a key;
 * the local slot lists downloaded Ollama models and accepts any name from https://ollama.com/library.
 * Changes `values` in place and returns it.
 */
async function chooseModels(values, { localWanted }) {
  const keyed = Object.keys(PROVIDERS).filter((p) => values[PROVIDERS[p].key]);
  const cloudOptions = [];
  for (const provider of keyed) {
    try {
      cloudOptions.push(...await listCloud(provider, values[PROVIDERS[provider].key]));
    } catch (error) {
      ui.warn(PROVIDERS[provider].name, `could not list models (${error.message}); showing suggestions`);
      cloudOptions.push({ provider, model: SUGGESTED[provider].strong, detail: '' },
        { provider, model: SUGGESTED[provider].fast, detail: '' });
    }
  }
  const typed = (slot) => (answer) => {
    const choice = parseChoice(answer)
      || (keyed.length === 1 ? { provider: keyed[0], model: answer } : null);
    if (!choice || choice.provider === 'ollama') {
      console.log(`  ${ui.yellow('!')}  Write it as openai:<model> or anthropic:<model>.`);
      return pickAgain(slot);
    }
    return choice;
  };
  // Re-ask through the same prompt when a typed name is unusable.
  const pickAgain = (slot) => pick(`${capitalize(slot)} model`, SLOTS[slot].about, cloudOptions,
    parseChoice(values[SLOTS[slot].key]), typed(slot));

  for (const slot of ['strong', 'fast']) {
    const current = parseChoice(values[SLOTS[slot].key]) || defaultFor(slot, keyed);
    const choice = await pick(`${capitalize(slot)} model`, SLOTS[slot].about, cloudOptions, current, typed(slot));
    if (choice) values[SLOTS[slot].key] = idOf(choice);
  }

  if (localWanted) {
    const chosen = await chooseLocal(values);
    if (!chosen) values.MODELFLOW_LOCAL_ENABLED = 'false';
  }
  return values;
}

/** Picks and, if needed, downloads the local model. Returns false when no local model could be prepared. */
async function chooseLocal(values) {
  const ollama = await runtime.startOllama();
  if (!ollama.running) {
    ui.warn('Ollama', `${ollama.reason}: skipping the local model`);
    return false;
  }
  try {
    let installed = [];
    try { installed = await listLocal(); } catch { /* shown as empty */ }
    const current = parseChoice(values.MODELFLOW_LOCAL_MODEL) || { provider: 'ollama', model: SUGGESTED.local };
    const options = installed.length ? installed : [{ provider: 'ollama', model: SUGGESTED.local, detail: 'not downloaded yet' }];
    console.log(`\n  ${ui.dim('Any model from https://ollama.com/library works, e.g. llama3.2:3b, qwen3:8b, mistral, gpt-oss:20b.')}`);
    const choice = await pick('Local model', SLOTS.local.about, options, current,
      (answer) => ({ provider: 'ollama', model: answer.replace(/^ollama:/, '') }));
    const isInstalled = installed.some((m) => withTag(m.model) === withTag(choice.model));
    if (!isInstalled) {
      console.log(`  ${ui.dim(`Downloading ${choice.model}…`)}`);
      if (!pullLocal(choice.model)) {
        ui.warn('Model', `could not download ${choice.model}. Check the name at https://ollama.com/library`);
        return false;
      }
    }
    if (await localSupportsTools(choice.model) === false) {
      ui.warn('Model', `${choice.model} cannot use tools: it can chat but not read files or search. Saved anyway.`);
    }
    values.MODELFLOW_LOCAL_MODEL = idOf(choice);
    values.MODELFLOW_LOCAL_ENABLED = 'true';
    ui.ok('Model', `${choice.model} ready`);
    return true;
  } finally {
    if (ollama.child) ollama.child.kill();
  }
}

function defaultFor(slot, keyed) {
  const provider = keyed.includes('openai') ? 'openai' : keyed[0];
  return provider ? { provider, model: SUGGESTED[provider][slot] } : null;
}

const capitalize = (text) => text[0].toUpperCase() + text.slice(1);

module.exports = { SLOTS, PROVIDERS, listCloud, listLocal, chooseModels, chooseLocal, parseChoice, idOf, defaultFor };
