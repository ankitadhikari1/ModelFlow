#!/usr/bin/env node
'use strict';

const fs = require('node:fs');
const { spawn, spawnSync } = require('node:child_process');

const [major] = process.versions.node.split('.').map(Number);
if (major < 18) {
  console.error(`ModelFlow needs Node.js 18 or later (you have ${process.versions.node}).`);
  process.exit(1);
}

const paths = require('../lib/paths');
const config = require('../lib/config');
const runtime = require('../lib/runtime');
const download = require('../lib/download');
const ui = require('../lib/ui');
const models = require('../lib/models');
const tailscale = require('../lib/tailscale');

const HELP = `
${ui.bold('ModelFlow')} ${ui.dim(`v${paths.version}`)} — terminal AI assistant with local and cloud models

${ui.bold('Usage')}
  modelflow                 Start chatting (runs setup the first time)
  modelflow --browser       Also start the browser companion this time (setup can turn it on for good)
  modelflow setup           Set API keys (OpenAI and/or Anthropic), models, local model and router
  modelflow models          Choose the model for each slot from each provider's latest list
  modelflow models list     Show every model your keys can use
  modelflow config          Show settings
  modelflow config set KEY VALUE
  modelflow config unset KEY
  modelflow config path     Print the settings file location
  modelflow doctor          Check that everything is installed and reachable
  modelflow update          Download the app again (after a failed or corrupted download)
  modelflow --version

${ui.bold('Data')}  ${paths.home}  ${ui.dim('(set MODELFLOW_HOME to move it)')}
`;

async function main(argv) {
  const [command, ...rest] = argv;
  switch (command) {
    case undefined:
      return start([]);
    case '--browser':
    case '--remote':
      return start(['--browser']);
    case 'setup':
      return setup();
    case 'models':
    case 'model':
      return modelsCommand(rest);
    case 'config':
      return configCommand(rest);
    case 'doctor':
      return doctor();
    case 'update':
      await download.ensureJar({ force: true });
      ui.ok('ModelFlow', `v${paths.version} downloaded`);
      return 0;
    case '-v':
    case '--version':
    case 'version':
      console.log(paths.version);
      return 0;
    case '-h':
    case '--help':
    case 'help':
      console.log(HELP);
      return 0;
    default:
      console.error(`Unknown command: ${command}\n${HELP}`);
      return 1;
  }
}

// ------------------------------------------------------------------ setup and config

async function setup() {
  if (!process.stdin.isTTY) {
    console.error('Run `modelflow setup` in an interactive terminal, or use `modelflow config set OPENAI_API_KEY <key>`'
      + ' (or ANTHROPIC_API_KEY).');
    return 1;
  }
  const values = config.read();
  console.log(`\n  ${ui.bold('ModelFlow setup')}  ${ui.dim(`settings are saved in ${config.envFile}`)}\n`);

  console.log(`  ${ui.dim('Add a key for OpenAI, Anthropic, or both. Press Enter to skip one or keep the saved key.')}\n`);
  await askKey(values, 'OPENAI_API_KEY', 'OpenAI API key', 'https://platform.openai.com/api-keys', /^sk-/);
  await askKey(values, 'ANTHROPIC_API_KEY', 'Anthropic API key', 'https://console.anthropic.com/settings/keys', /^sk-ant-/);
  if (!values.OPENAI_API_KEY && !values.ANTHROPIC_API_KEY) {
    ui.fail('Setup', 'add at least one API key (OpenAI or Anthropic)');
    return 1;
  }
  if (!values.OPENAI_API_KEY) {
    ui.hint('Without an OpenAI key, /image and voice are unavailable; chat uses Claude models.');
  }

  const brave = await ui.askSecret(`  Brave Search API key for web search ${ui.dim(values.BRAVE_API_KEY
    ? `[${config.mask(values.BRAVE_API_KEY)}, Enter to keep]` : '(optional, Enter to skip)')}: `);
  if (brave) values.BRAVE_API_KEY = brave;

  const hasOllama = Boolean(runtime.ollamaPath());
  console.log(`\n  ${ui.dim('A local model answers simple requests privately and for free on this computer, using Ollama.')}`);
  if (!hasOllama) console.log(`  ${ui.dim('Ollama is not installed. Get it from https://ollama.com, then run `modelflow setup` again.')}`);
  const localWanted = hasOllama
    && await ui.confirm('  Use a local model?', values.MODELFLOW_LOCAL_ENABLED !== 'false');
  values.MODELFLOW_LOCAL_ENABLED = String(localWanted);

  console.log(`\n  ${ui.bold('Models')} ${ui.dim('— ModelFlow sends each message to the strong, fast or local slot. Change these anytime with `modelflow models` or /model in the chat.')}`);
  await models.chooseModels(values, { localWanted });

  console.log(`\n  ${ui.bold('Browser & phone')} ${ui.dim('— use ModelFlow from a browser on this computer, or privately from your phone with Tailscale.')}`);
  const browser = await ui.confirm('  Turn on browser & phone access?', values.MODELFLOW_BROWSER === 'true');
  values.MODELFLOW_BROWSER = String(browser);
  if (browser) {
    config.write(values); // keep the keys and models chosen so far if the Tailscale step is interrupted
    await tailscale.setup();
  }

  console.log(`\n  ${ui.dim('The smart router picks local or cloud per message. It needs Python 3.9+ and about 1 GB.')}`);
  if (runtime.routerInstalled()) {
    values.MODELFLOW_ROUTER_ENABLED = String(await ui.confirm('  Use the smart router?', true));
  } else if (await ui.confirm('  Install the smart router now?', false)) {
    try {
      runtime.installRouter();
      values.MODELFLOW_ROUTER_ENABLED = 'true';
      ui.ok('Router', 'installed');
    } catch (error) {
      ui.warn('Router', error.message);
      values.MODELFLOW_ROUTER_ENABLED = 'false';
    }
  } else {
    values.MODELFLOW_ROUTER_ENABLED = 'false';
  }

  config.write(values);
  console.log('');
  ui.ok('Saved', config.envFile);
  ui.hint('Start chatting with: modelflow');
  console.log('');
  return 0;
}

async function askKey(values, name, label, url, shape) {
  const current = values[name];
  const prompt = current ? `  ${label} ${ui.dim(`[${config.mask(current)}, Enter to keep]`)}: `
    : `  ${label} ${ui.dim(`(${url}, Enter to skip)`)}: `;
  const key = await ui.askSecret(prompt);
  if (!key) return;
  values[name] = key;
  if (!shape.test(key)) ui.warn('Key', `this does not look like an ${label.replace(' API key', '')} key. Saved anyway.`);
}

/** `modelflow models` picks a model per slot; `modelflow models list [all]` shows what the keys can use. */
async function modelsCommand([action, flag]) {
  const values = config.read();
  const keyed = Object.keys(models.PROVIDERS).filter((p) => values[models.PROVIDERS[p].key] || process.env[models.PROVIDERS[p].key]);
  if (action === 'list') {
    for (const provider of keyed) {
      console.log(`\n  ${ui.bold(models.PROVIDERS[provider].name)}`);
      try {
        for (const m of await models.listCloud(provider, values[models.PROVIDERS[provider].key] || process.env[models.PROVIDERS[provider].key], flag === 'all')) {
          console.log(`    ${m.model}${m.detail ? ui.dim(`  ${m.detail}`) : ''}`);
        }
      } catch (error) {
        ui.warn(models.PROVIDERS[provider].name, error.message);
      }
    }
    console.log(`\n  ${ui.bold('Ollama')} ${ui.dim('(downloaded)')}`);
    try {
      const local = await models.listLocal();
      if (!local.length) console.log(`    ${ui.dim('none yet')}`);
      for (const m of local) console.log(`    ${m.model}${ui.dim(`  ${m.detail}`)}`);
    } catch (error) {
      console.log(`    ${ui.dim(`Ollama ${error.message}`)}`);
    }
    console.log('');
    return 0;
  }
  if (action) return usage('modelflow models [list [all]]');
  if (!process.stdin.isTTY) {
    console.error('Run `modelflow models` in an interactive terminal, or use `modelflow config set MODELFLOW_STRONG_MODEL anthropic:<model>`.');
    return 1;
  }
  if (!keyed.length) {
    ui.fail('Models', 'no API key yet. Run: modelflow setup');
    return 1;
  }
  for (const provider of keyed) values[models.PROVIDERS[provider].key] ||= process.env[models.PROVIDERS[provider].key];
  const localWanted = Boolean(runtime.ollamaPath()) && values.MODELFLOW_LOCAL_ENABLED !== 'false'
    && await ui.confirm('  Choose the local model too?', true);
  await models.chooseModels(values, { localWanted });
  // Keys from the environment were only borrowed for listing; save only what the file already had.
  const saved = config.read();
  for (const slot of Object.values(models.SLOTS)) if (values[slot.key]) saved[slot.key] = values[slot.key];
  if (localWanted) saved.MODELFLOW_LOCAL_ENABLED = values.MODELFLOW_LOCAL_ENABLED;
  config.write(saved);
  console.log('');
  ui.ok('Saved', 'new models apply the next time you start modelflow (or use /model in a running chat)');
  console.log('');
  return 0;
}

function configCommand([action, key, ...valueParts]) {
  const values = config.read();
  if (!action || action === 'list') {
    console.log(`\n  ${ui.bold('Settings')} ${ui.dim(config.envFile)}\n`);
    for (const [name, meta] of Object.entries(config.KNOWN_KEYS)) {
      const value = values[name];
      if (meta.legacy && value === undefined) continue;
      const shown = value === undefined ? ui.dim('(not set)') : meta.secret ? config.mask(value) : value;
      console.log(`  ${name.padEnd(26)} ${shown}  ${ui.dim(meta.about)}`);
    }
    console.log('');
    return 0;
  }
  if (action === 'path') {
    console.log(config.envFile);
    return 0;
  }
  if (action === 'get') {
    if (!key) return usage('modelflow config get KEY');
    console.log(values[key] ?? '');
    return 0;
  }
  if (action === 'set' || action === 'unset') {
    if (!key || (action === 'set' && valueParts.length === 0)) return usage(`modelflow config ${action} KEY${action === 'set' ? ' VALUE' : ''}`);
    if (!config.KNOWN_KEYS[key] && !/^(spring|agent|laya|voice|chatbot)\./.test(key)) {
      console.error(`Unknown setting ${key}. Known settings:\n  ${Object.keys(config.KNOWN_KEYS).join('\n  ')}`);
      return 1;
    }
    const value = valueParts.join(' ');
    if (action === 'set' && (key === 'MODELFLOW_STRONG_MODEL' || key === 'MODELFLOW_FAST_MODEL')) {
      const choice = models.parseChoice(value);
      if (!choice || choice.provider === 'ollama') {
        console.error(`Write ${key} as openai:<model> or anthropic:<model>, for example anthropic:claude-sonnet-5-5.`);
        return 1;
      }
      config.set(key, models.idOf(choice));
      ui.ok('Saved', `${key}=${models.idOf(choice)}`);
      return 0;
    }
    if (action === 'set' && key === 'MODELFLOW_LOCAL_MODEL') {
      config.set(key, `ollama:${value.replace(/^ollama:/, '')}`);
      ui.ok('Saved', `${key}=ollama:${value.replace(/^ollama:/, '')}`);
      return 0;
    }
    config.set(key, action === 'set' ? value : undefined);
    ui.ok(action === 'set' ? 'Saved' : 'Removed', key);
    return 0;
  }
  return usage('modelflow config [list|path|get KEY|set KEY VALUE|unset KEY]');
}

function usage(text) {
  console.error(`Usage: ${text}`);
  return 1;
}

// ------------------------------------------------------------------ doctor

async function doctor() {
  console.log(`\n  ${ui.bold('ModelFlow doctor')} ${ui.dim(`v${paths.version} · ${paths.platform}/${paths.arch} · Node ${process.versions.node}`)}\n`);
  let problems = 0;
  const values = config.read();

  const openAiKey = values.OPENAI_API_KEY || process.env.OPENAI_API_KEY;
  const anthropicKey = values.ANTHROPIC_API_KEY || process.env.ANTHROPIC_API_KEY;
  if (!openAiKey && !anthropicKey) { ui.fail('API key', 'not set'); ui.hint('Run: modelflow setup'); problems++; }
  if (openAiKey) ui.ok('OpenAI', `key ${config.mask(openAiKey)}`);
  if (anthropicKey) ui.ok('Anthropic', `key ${config.mask(anthropicKey)}`);
  for (const [slot, meta] of Object.entries(models.SLOTS)) {
    const choice = models.parseChoice(values[meta.key]);
    if (choice?.provider && choice.provider !== 'ollama' && !(choice.provider === 'openai' ? openAiKey : anthropicKey)) {
      ui.fail(slot, `${choice.model} needs an API key for ${models.PROVIDERS[choice.provider].name}`); problems++;
    } else {
      ui.ok(slot, choice ? choice.model : ui.dim('default'));
    }
  }

  const java = runtime.findJava();
  if (java) ui.ok('Java', `${java.version} · ${java.java}`);
  else ui.warn('Java', `Java ${runtime.MIN_JAVA}+ not found; it will be downloaded on first start`);

  if (process.env.MODELFLOW_JAR || fs.existsSync(paths.jarFile)) ui.ok('App', process.env.MODELFLOW_JAR || paths.jarFile);
  else ui.warn('App', 'not downloaded yet; it will be downloaded on first start (about 140 MB)');

  const localWanted = values.MODELFLOW_LOCAL_ENABLED !== 'false';
  if (!localWanted) ui.ok('Ollama', 'not used (cloud models only)');
  else if (await runtime.isUp(runtime.OLLAMA_URL)) ui.ok('Ollama', 'running');
  else if (runtime.ollamaPath()) ui.ok('Ollama', 'installed, starts with modelflow');
  else { ui.warn('Ollama', 'not installed: cloud models only'); ui.hint('Optional: https://ollama.com'); }

  if (values.MODELFLOW_ROUTER_ENABLED === 'true') {
    if (await runtime.isUp(runtime.ROUTER_URL, 'UP')) ui.ok('Router', 'running');
    else if (runtime.routerInstalled()) ui.ok('Router', 'installed, starts with modelflow');
    else { ui.fail('Router', 'enabled but not installed'); ui.hint('Run: modelflow setup'); problems++; }
  } else {
    ui.ok('Router', 'built-in rules (smart router not enabled)');
  }

  if (values.MODELFLOW_BROWSER === 'true') {
    const ts = tailscale.find();
    const tsState = ts ? tailscale.state(ts) : null;
    ui.ok('Browser', 'on: http://127.0.0.1:8765');
    if (!ts) { ui.warn('Phone', 'Tailscale not installed'); ui.hint('Run: modelflow setup'); }
    else if (tsState === 'Running') ui.ok('Phone', 'Tailscale connected: type /phone in a chat');
    else ui.warn('Phone', `Tailscale installed but ${tsState === 'NeedsLogin' ? 'not signed in' : 'not connected'}: open the Tailscale app`);
  } else {
    ui.ok('Browser', 'off (turn on with modelflow setup)');
  }

  if (values.BRAVE_API_KEY) ui.ok('Web search', 'enabled');
  else ui.warn('Web search', 'disabled (set BRAVE_API_KEY with modelflow setup)');

  console.log('');
  return problems ? 1 : 0;
}

// ------------------------------------------------------------------ start

async function start(flags) {
  console.log(`\n  ${ui.bold(ui.cyan('ModelFlow'))} ${ui.dim(`v${paths.version}`)}\n`);
  let values = config.read();
  const hasKey = values.OPENAI_API_KEY || process.env.OPENAI_API_KEY || values.ANTHROPIC_API_KEY || process.env.ANTHROPIC_API_KEY;
  if (!hasKey) {
    ui.warn('Setup', 'no API key yet');
    if ((await setup()) !== 0) return 1;
    values = config.read();
  }

  const java = await runtime.ensureJava();
  ui.ok('Java', java.downloaded ? `${java.version} · downloaded` : String(java.version));
  const jar = await download.ensureJar();
  ui.ok('App', `v${paths.version}`);

  const started = [];
  const env = { ...process.env, MODELFLOW_HOME: paths.home };

  let localEnabled = values.MODELFLOW_LOCAL_ENABLED !== 'false';
  if (localEnabled) {
    const ollama = await runtime.startOllama();
    if (ollama.child) started.push(ollama.child);
    if (ollama.running) ui.ok('Ollama', 'local model ready');
    else {
      localEnabled = false;
      ui.warn('Ollama', `${ollama.reason}: using cloud models only`);
    }
  }
  env.MODELFLOW_LOCAL_ENABLED = String(localEnabled);

  let routerEnabled = values.MODELFLOW_ROUTER_ENABLED === 'true';
  if (routerEnabled) {
    const router = await runtime.startRouter();
    if (router.child) started.push(router.child);
    if (router.running) ui.ok('Router', 'smart routing ready');
    else {
      routerEnabled = false;
      ui.warn('Router', `${router.reason}: using built-in routing rules`);
    }
  }
  env.MODELFLOW_ROUTER_ENABLED = String(routerEnabled);
  if (flags.includes('--browser') || values.MODELFLOW_BROWSER === 'true') env.SPRING_PROFILES_ACTIVE = 'remote';
  console.log('');

  const javaArgs = ['--enable-native-access=ALL-UNNAMED'];
  if (paths.isWindows) javaArgs.push('-Dstdout.encoding=UTF-8', '-Dstderr.encoding=UTF-8');
  javaArgs.push('-jar', jar);

  const child = spawn(java.java, javaArgs, { stdio: 'inherit', env });
  // Ctrl+C reaches the app directly (same terminal); the app decides whether it stops a reply or exits.
  const ignore = () => {};
  process.on('SIGINT', ignore);
  process.on('SIGTERM', () => child.kill('SIGTERM'));
  const code = await new Promise((resolve) => {
    child.on('exit', (exitCode, signal) => resolve(exitCode ?? (signal ? 1 : 0)));
    child.on('error', (error) => {
      ui.fail('ModelFlow', error.message);
      resolve(1);
    });
  });
  process.removeListener('SIGINT', ignore);
  for (const service of started) service.kill();
  return code;
}

main(process.argv.slice(2)).then(
  (code) => process.exit(code ?? 0),
  (error) => {
    console.error(`\n  ${ui.red('✗')}  ${error.message}`);
    if (process.env.MODELFLOW_DEBUG) console.error(error.stack);
    process.exit(1);
  },
);
