'use strict';

// Installs Tailscale and signs it in during `modelflow setup`, so /phone in the chat can share the browser
// companion with the user's phone. Tailscale is a private network between the user's own devices; nothing is
// opened to the internet. The sharing itself (tailscale serve) is run by the app: com.chatbot.remote.PhoneAccess.

const fs = require('node:fs');
const path = require('node:path');
const { spawn, spawnSync } = require('node:child_process');

const paths = require('./paths');
const runtime = require('./runtime');
const download = require('./download');
const ui = require('./ui');

const PACKAGES = 'https://pkgs.tailscale.com/stable';

function find() {
  if (process.env.MODELFLOW_TAILSCALE) return fs.existsSync(process.env.MODELFLOW_TAILSCALE) ? process.env.MODELFLOW_TAILSCALE : null;
  const onPath = runtime.which('tailscale');
  if (onPath) return onPath;
  const candidates = paths.isWindows
    ? [path.join(process.env.ProgramFiles || 'C:\\Program Files', 'Tailscale', 'tailscale.exe')]
    : ['/Applications/Tailscale.app/Contents/MacOS/Tailscale', '/opt/homebrew/bin/tailscale', '/usr/local/bin/tailscale',
      '/usr/bin/tailscale'];
  return candidates.find((candidate) => fs.existsSync(candidate)) || null;
}

/** Tailscale's BackendState (Running, Stopped, NeedsLogin…), or NotRunning when its service is not up. */
function state(tailscale) {
  const result = spawnSync(tailscale, ['status', '--json'], { encoding: 'utf8', timeout: 15000 });
  try {
    return JSON.parse(result.stdout).BackendState || 'Unknown';
  } catch {
    return 'NotRunning';
  }
}

/** Installs Tailscale with the official installer for this OS. Returns the tailscale command, or null. */
async function install() {
  try {
    if (paths.platform === 'mac') {
      if (runtime.which('brew')) {
        ui.hint('Installing with Homebrew: brew install --cask tailscale-app');
        spawnSync('brew', ['install', '--cask', 'tailscale-app'], { stdio: 'inherit' });
      } else {
        const pkg = await download.downloadWithPublishedChecksum(`${PACKAGES}/Tailscale-latest-macos.pkg`,
          path.join(paths.runtimeDir, 'Tailscale.pkg'), 'Tailscale');
        ui.hint('The macOS installer is opening. Follow its steps, then come back here.');
        spawnSync('open', ['-W', pkg], { stdio: 'inherit' });
        fs.rmSync(pkg, { force: true });
      }
    } else if (paths.isWindows) {
      if (runtime.which('winget')) {
        ui.hint('Installing with winget (Windows may ask for permission)…');
        spawnSync('winget', ['install', '--id', 'Tailscale.Tailscale', '-e', '--accept-package-agreements',
          '--accept-source-agreements'], { stdio: 'inherit' });
      } else {
        const setup = await download.downloadWithPublishedChecksum(`${PACKAGES}/tailscale-setup-latest.exe`,
          path.join(paths.runtimeDir, 'tailscale-setup.exe'), 'Tailscale');
        ui.hint('The Tailscale installer is opening. Follow its steps, then come back here.');
        spawnSync(setup, [], { stdio: 'inherit' });
        fs.rmSync(setup, { force: true });
      }
    } else {
      ui.hint('Running the official installer (it asks for your password): curl -fsSL https://tailscale.com/install.sh | sh');
      spawnSync('sh', ['-c', 'curl -fsSL https://tailscale.com/install.sh | sh'], { stdio: 'inherit' });
    }
  } catch (error) {
    ui.warn('Tailscale', `install failed: ${error.message}`);
  }
  return find();
}

/** Opens Tailscale's sign-in and waits (up to 3 minutes) until it is connected. */
async function connect(tailscale) {
  if (state(tailscale) === 'Running') return true;
  if (paths.platform === 'mac' && tailscale.includes('Tailscale.app')) {
    // The Mac app signs in from its menu bar icon; opening it starts the sign-in.
    spawnSync('open', ['-a', 'Tailscale']);
    ui.hint('Tailscale opened. Sign in from its menu bar icon (top right of the screen).');
  } else {
    const command = paths.platform === 'linux' ? ['sudo', [tailscale, 'up']] : [tailscale, ['up']];
    ui.hint(`Signing in to Tailscale (${command[0] === 'sudo' ? 'sudo ' : ''}tailscale up). A sign-in link may open or appear below.`);
    const child = spawn(command[0], command[1], { stdio: 'inherit' });
    await new Promise((resolve) => child.on('exit', resolve));
  }
  ui.hint('Waiting for Tailscale to connect… (press Ctrl+C to skip; you can sign in later)');
  const deadline = Date.now() + 3 * 60 * 1000;
  while (Date.now() < deadline) {
    if (state(tailscale) === 'Running') return true;
    await new Promise((resolve) => setTimeout(resolve, 2000));
  }
  return false;
}

/**
 * The setup step: installs Tailscale if needed and signs it in. Returns true when phone access is ready.
 * The browser companion works on this computer either way.
 */
async function setup() {
  let tailscale = find();
  if (tailscale) {
    ui.ok('Tailscale', 'installed');
  } else {
    if (!(await ui.confirm('  Install Tailscale now? It is free and gives your phone a private link to this computer.', true))) {
      ui.hint('You can install it later from https://tailscale.com/download and run `modelflow setup` again.');
      return false;
    }
    tailscale = await install();
    if (!tailscale) {
      ui.warn('Tailscale', 'not found after installing. Install it from https://tailscale.com/download, then run `modelflow setup` again.');
      return false;
    }
    ui.ok('Tailscale', 'installed');
  }
  if (!(await connect(tailscale))) {
    ui.warn('Tailscale', 'not connected yet. Open the Tailscale app and sign in; /phone will work once it is connected.');
    return false;
  }
  ui.ok('Tailscale', 'connected');
  ui.hint('On your phone: install the Tailscale app and sign in with the same account.');
  ui.hint('Then, in a ModelFlow chat, type /phone to get the address to open.');
  return true;
}

module.exports = { find, state, install, connect, setup };
