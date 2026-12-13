'use strict';
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { spawnSync } = require('node:child_process');
const { test } = require('node:test');

const bin = path.join(__dirname, '..', 'bin', 'modelflow.js');

function run(args, home) {
  return spawnSync(process.execPath, [bin, ...args], {
    encoding: 'utf8',
    env: { ...process.env, MODELFLOW_HOME: home, NO_COLOR: '1' },
  });
}

test('prints version and help', () => {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), 'mf-'));
  assert.equal(run(['--version'], home).stdout.trim(), require('../package.json').version);
  assert.match(run(['--help'], home).stdout, /modelflow setup/);
  assert.equal(run(['nonsense'], home).status, 1);
});

test('config set/get/unset round-trips and protects the file', () => {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), 'mf-'));
  assert.equal(run(['config', 'set', 'OPENAI_API_KEY', 'sk-test-1234567890abcdefghij'], home).status, 0);
  assert.equal(run(['config', 'set', 'AGENT_ALLOWED_ROOTS', 'C:\\Users\\me\\code'], home).status, 0);
  assert.equal(run(['config', 'get', 'OPENAI_API_KEY'], home).stdout.trim(), 'sk-test-1234567890abcdefghij');
  assert.equal(run(['config', 'get', 'AGENT_ALLOWED_ROOTS'], home).stdout.trim(), 'C:\\Users\\me\\code');
  const file = fs.readFileSync(path.join(home, '.env'), 'utf8');
  assert.match(file, /AGENT_ALLOWED_ROOTS=C:\\\\Users\\\\me\\\\code/, 'backslashes are escaped for Java properties');
  if (process.platform !== 'win32') {
    assert.equal(fs.statSync(path.join(home, '.env')).mode & 0o777, 0o600);
  }
  const listed = run(['config'], home).stdout;
  assert.doesNotMatch(listed, /1234567890abcdef/, 'secrets are masked');
  assert.equal(run(['config', 'set', 'OPENAI_API_KEYY', 'x'], home).status, 1, 'typos are refused');
  assert.equal(run(['config', 'unset', 'OPENAI_API_KEY'], home).status, 0);
  assert.equal(run(['config', 'get', 'OPENAI_API_KEY'], home).stdout.trim(), '');
});

test('setup refuses to run without a terminal and explains the alternative', () => {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), 'mf-'));
  const result = run(['setup'], home);
  assert.equal(result.status, 1);
  assert.match(result.stderr, /config set OPENAI_API_KEY/);
});

test('doctor reports a missing key', () => {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), 'mf-'));
  const result = spawnSync(process.execPath, [bin, 'doctor'], {
    encoding: 'utf8', env: { ...process.env, MODELFLOW_HOME: home, NO_COLOR: '1', OPENAI_API_KEY: '' },
  });
  assert.equal(result.status, 1);
  assert.match(result.stdout, /API key\s+not set/);
});
