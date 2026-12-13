'use strict';

const fs = require('node:fs');
const path = require('node:path');
const { spawn, spawnSync } = require('node:child_process');

const paths = require('./paths');
const download = require('./download');

const MIN_JAVA = 21;
/** Must match spring.ai.ollama.chat.options.model in application.yml. */
const LOCAL_MODEL = 'qwen3.5:4b';
const OLLAMA_URL = 'http://127.0.0.1:11434/api/tags';
const ROUTER_PORT = 8001;
const ROUTER_URL = `http://127.0.0.1:${ROUTER_PORT}/health`;

/** Major version of a java executable, or 0 when it cannot run. */
function javaVersion(java) {
  const result = spawnSync(java, ['-version'], { encoding: 'utf8', timeout: 15000 });
  const text = `${result.stderr || ''}${result.stdout || ''}`;
  const match = /version "(\d+)(?:\.(\d+))?/.exec(text);
  if (!match) return 0;
  const major = Number(match[1]);
  return major === 1 ? Number(match[2]) : major;
}

/** Finds Java 21+: MODELFLOW_JAVA, the private runtime, JAVA_HOME, then PATH. */
function findJava() {
  const exe = paths.isWindows ? 'java.exe' : 'java';
  const candidates = [
    process.env.MODELFLOW_JAVA,
    download.findJavaIn(path.join(paths.runtimeDir, 'jre-21')),
    process.env.JAVA_HOME && path.join(process.env.JAVA_HOME, 'bin', exe),
    exe,
  ].filter(Boolean);
  for (const java of candidates) {
    const version = javaVersion(java);
    if (version >= MIN_JAVA) return { java, version };
  }
  return null;
}

async function ensureJava() {
  const found = findJava();
  if (found) return { ...found, downloaded: false };
  const java = await download.downloadJava();
  return { java, version: javaVersion(java), downloaded: true };
}

async function isUp(url, contains) {
  try {
    const response = await fetch(url, { signal: AbortSignal.timeout(1500) });
    return response.ok && (!contains || (await response.text()).includes(contains));
  } catch {
    return false;
  }
}

async function waitFor(url, seconds, child, contains) {
  const deadline = Date.now() + seconds * 1000;
  while (Date.now() < deadline) {
    if (await isUp(url, contains)) return true;
    if (child && child.exitCode !== null) return false;
    await new Promise((resolve) => setTimeout(resolve, 500));
  }
  return false;
}

function which(command) {
  const finder = paths.isWindows ? 'where' : 'which';
  const result = spawnSync(finder, [command], { encoding: 'utf8' });
  return result.status === 0 ? result.stdout.split(/\r?\n/)[0].trim() : null;
}

function ollamaPath() {
  const found = which('ollama');
  if (found) return found;
  const candidates = paths.isWindows
    ? [path.join(process.env.LOCALAPPDATA || '', 'Programs', 'Ollama', 'ollama.exe')]
    : ['/usr/local/bin/ollama', '/opt/homebrew/bin/ollama', '/Applications/Ollama.app/Contents/Resources/ollama'];
  return candidates.find((candidate) => fs.existsSync(candidate)) || null;
}

function logStream(name) {
  fs.mkdirSync(paths.logDir, { recursive: true });
  return fs.openSync(path.join(paths.logDir, name), 'a');
}

/** Starts `ollama serve` when Ollama is installed but not running. Returns the child we started, if any. */
async function startOllama() {
  if (await isUp(OLLAMA_URL)) return { running: true, child: null };
  const ollama = ollamaPath();
  if (!ollama) return { running: false, child: null, reason: 'not installed' };
  const out = logStream('ollama.log');
  const child = spawn(ollama, ['serve'], { stdio: ['ignore', out, out], windowsHide: true });
  const running = await waitFor(OLLAMA_URL, 30, child);
  return { running, child: running ? child : null, reason: running ? null : 'did not start' };
}

function routerPython() {
  return path.join(paths.routerDir, 'venv', paths.isWindows ? 'Scripts\\python.exe' : 'bin/python');
}

function routerInstalled() {
  return fs.existsSync(routerPython()) && fs.existsSync(path.join(paths.routerDir, 'app.py'));
}

/** Starts the Laya router when it is installed and not already running. */
async function startRouter() {
  if (await isUp(ROUTER_URL, 'UP')) return { running: true, child: null };
  if (!routerInstalled()) return { running: false, child: null, reason: 'not installed' };
  const out = logStream('laya.log');
  const child = spawn(routerPython(), ['-m', 'uvicorn', 'app:app', '--host', '127.0.0.1', '--port', String(ROUTER_PORT)],
    { cwd: paths.routerDir, stdio: ['ignore', out, out], windowsHide: true });
  const running = await waitFor(ROUTER_URL, 120, child, 'UP');
  if (!running) child.kill();
  return { running, child: running ? child : null, reason: running ? null : 'did not start (see logs/laya.log)' };
}

/** Creates the router's Python environment in ~/.modelflow/router. Needs Python 3.9+. */
function installRouter() {
  const python = ['python3', 'python', 'py'].map((name) => ({ name, path: which(name) })).find((p) => p.path);
  if (!python) throw new Error('Python 3.9 or later is required for the router. Install it from https://python.org');
  fs.mkdirSync(paths.routerDir, { recursive: true });
  for (const file of ['app.py', 'requirements.txt']) {
    fs.copyFileSync(path.join(paths.packagedRouter, file), path.join(paths.routerDir, file));
  }
  const venvArgs = python.name === 'py' ? ['-3', '-m', 'venv', 'venv'] : ['-m', 'venv', 'venv'];
  let result = spawnSync(python.path, venvArgs, { cwd: paths.routerDir, stdio: 'inherit' });
  if (result.status !== 0) throw new Error('Could not create the router virtual environment.');
  result = spawnSync(routerPython(), ['-m', 'pip', 'install', '--disable-pip-version-check', '-r', 'requirements.txt'],
    { cwd: paths.routerDir, stdio: 'inherit' });
  if (result.status !== 0) throw new Error('Could not install the router packages (see the pip output above).');
}

module.exports = {
  MIN_JAVA, LOCAL_MODEL, findJava, ensureJava, javaVersion, isUp, which, ollamaPath, startOllama, startRouter,
  routerInstalled, installRouter, OLLAMA_URL, ROUTER_URL,
};
