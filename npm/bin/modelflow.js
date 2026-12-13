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

const HELP = `
${ui.bold('ModelFlow')} ${ui.dim(`v${paths.version}`)} — terminal AI assistant with local and cloud models

${ui.bold('Usage')}
  modelflow                 Start chatting (runs setup the first time)
  modelflow --browser       Also start the browser companion at http://127.0.0.1:8765
  modelflow setup           Set your API keys and optional local model / smart router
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
    console.error('Run `modelflow setup` in an interactive terminal, or use `modelflow config set OPENAI_API_KEY <key>`.');
    return 1;
  }
  const values = config.read();
  console.log(`\n  ${ui.bold('ModelFlow setup')}  ${ui.dim(`settings are saved in ${config.envFile}`)}\n`);

  const current = values.OPENAI_API_KEY;
  const prompt = current ? `  OpenAI API key ${ui.dim(`[${config.mask(current)}, Enter to keep]`)}: `
    : `  OpenAI API key ${ui.dim('(https://platform.openai.com/api-keys)')}: `;
  const key = await ui.askSecret(prompt);
  if (key) values.OPENAI_API_KEY = key;
  if (!values.OPENAI_API_KEY) {
    ui.fail('Setup', 'an OpenAI API key is required');
    return 1;
  }
  if (!/^sk-[A-Za-z0-9_\-]{20,}$/.test(values.OPENAI_API_KEY)) {
    ui.warn('Key', 'this does not look like an OpenAI key (they start with "sk-"). Saved anyway.');
  }

  const brave = await ui.askSecret(`  Brave Search API key for web search ${ui.dim(values.BRAVE_API_KEY
    ? `[${config.mask(values.BRAVE_API_KEY)}, Enter to keep]` : '(optional, Enter to skip)')}: `);
  if (brave) values.BRAVE_API_KEY = brave;

  const hasOllama = Boolean(runtime.ollamaPath());
  console.log(`\n  ${ui.dim('A local model runs private, free requests on this computer with Ollama (about 3 GB).')}`);
  if (!hasOllama) console.log(`  ${ui.dim('Ollama is not installed. Get it from https://ollama.com, then run `modelflow setup` again.')}`);
  values.MODELFLOW_LOCAL_ENABLED = String(hasOllama
    && await ui.confirm('  Use the local Ollama model?', values.MODELFLOW_LOCAL_ENABLED !== 'false'));
  if (values.MODELFLOW_LOCAL_ENABLED === 'true' && !(await pullLocalModel())) {
    values.MODELFLOW_LOCAL_ENABLED = 'false';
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

/** Downloads the local model once, so the first local reply does not fail. */
async function pullLocalModel() {
  const ollama = await runtime.startOllama();
  if (!ollama.running) {
    ui.warn('Ollama', `${ollama.reason}: skipping the local model`);
    return false;
  }
  try {
    const list = spawnSync(runtime.ollamaPath() || 'ollama', ['list'], { encoding: 'utf8' });
    if ((list.stdout || '').includes(runtime.LOCAL_MODEL)) {
      ui.ok('Model', `${runtime.LOCAL_MODEL} ready`);
      return true;
    }
    console.log(`  ${ui.dim(`Downloading ${runtime.LOCAL_MODEL}…`)}`);
    const pull = spawnSync(runtime.ollamaPath() || 'ollama', ['pull', runtime.LOCAL_MODEL], { stdio: 'inherit' });
    if (pull.status === 0) {
      ui.ok('Model', `${runtime.LOCAL_MODEL} downloaded`);
      return true;
    }
    ui.warn('Model', `could not download ${runtime.LOCAL_MODEL}; using cloud models only`);
    return false;
  } finally {
    if (ollama.child) ollama.child.kill();
  }
}

function configCommand([action, key, ...valueParts]) {
  const values = config.read();
  if (!action || action === 'list') {
    console.log(`\n  ${ui.bold('Settings')} ${ui.dim(config.envFile)}\n`);
    for (const [name, meta] of Object.entries(config.KNOWN_KEYS)) {
      const value = values[name];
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
    config.set(key, action === 'set' ? valueParts.join(' ') : undefined);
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

  if (values.OPENAI_API_KEY || process.env.OPENAI_API_KEY) ui.ok('API key', config.mask(values.OPENAI_API_KEY || process.env.OPENAI_API_KEY));
  else { ui.fail('API key', 'not set'); ui.hint('Run: modelflow setup'); problems++; }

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

  if (values.BRAVE_API_KEY) ui.ok('Web search', 'enabled');
  else ui.warn('Web search', 'disabled (set BRAVE_API_KEY with modelflow setup)');

  console.log('');
  return problems ? 1 : 0;
}

// ------------------------------------------------------------------ start

async function start(flags) {
  console.log(`\n  ${ui.bold(ui.cyan('ModelFlow'))} ${ui.dim(`v${paths.version}`)}\n`);
  let values = config.read();
  if (!values.OPENAI_API_KEY && !process.env.OPENAI_API_KEY) {
    ui.warn('Setup', 'no OpenAI API key yet');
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
  if (flags.includes('--browser')) env.SPRING_PROFILES_ACTIVE = 'remote';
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
