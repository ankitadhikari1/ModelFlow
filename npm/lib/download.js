'use strict';

const crypto = require('node:crypto');
const fs = require('node:fs');
const path = require('node:path');
const { spawnSync } = require('node:child_process');
const http = require('node:http');
const https = require('node:https');
const { Transform } = require('node:stream');
const { pipeline } = require('node:stream/promises');

const paths = require('./paths');
const ui = require('./ui');

const USER_AGENT = `modelflow-cli/${paths.version}`;

/**
 * GET with redirects, using node:http(s) rather than fetch: fetch (undici) can crash on servers that close the
 * connection at the end of a large, back-pressured body. Plain http is allowed only for local test servers.
 */
function get(url, redirects = 5) {
  return new Promise((resolve, reject) => {
    const target = new URL(url);
    const local = ['127.0.0.1', 'localhost', '[::1]'].includes(target.hostname);
    if (target.protocol !== 'https:' && !(target.protocol === 'http:' && local)) {
      reject(new Error(`Refusing to download over an insecure connection: ${url}`));
      return;
    }
    const client = target.protocol === 'https:' ? https : http;
    const request = client.get(target, { headers: { 'User-Agent': USER_AGENT }, timeout: 60000 }, (response) => {
      const status = response.statusCode || 0;
      if (status >= 300 && status < 400 && response.headers.location) {
        response.resume();
        if (redirects === 0) {
          reject(new Error(`Too many redirects for ${url}`));
          return;
        }
        resolve(get(new URL(response.headers.location, target).toString(), redirects - 1));
        return;
      }
      if (status !== 200) {
        response.resume();
        reject(new Error(`Download failed: HTTP ${status} for ${url}`));
        return;
      }
      resolve(response);
    });
    request.on('timeout', () => request.destroy(new Error(`Timed out connecting to ${target.host}`)));
    request.on('error', reject);
  });
}

/** Follows redirects with HEAD requests and returns the final URL, e.g. a "latest" link's versioned file. */
function resolveUrl(url, redirects = 5) {
  return new Promise((resolve, reject) => {
    const target = new URL(url);
    if (target.protocol !== 'https:') {
      reject(new Error(`Refusing an insecure address: ${url}`));
      return;
    }
    const request = https.request(target, { method: 'HEAD', headers: { 'User-Agent': USER_AGENT }, timeout: 30000 }, (response) => {
      response.resume();
      const status = response.statusCode || 0;
      if (status >= 300 && status < 400 && response.headers.location && redirects > 0) {
        resolve(resolveUrl(new URL(response.headers.location, target).toString(), redirects - 1));
      } else if (status === 200) {
        resolve(target.toString());
      } else {
        reject(new Error(`HTTP ${status} for ${url}`));
      }
    });
    request.on('timeout', () => request.destroy(new Error(`Timed out connecting to ${target.host}`)));
    request.on('error', reject);
    request.end();
  });
}

/** Downloads a file whose publisher serves a matching `<file>.sha256` next to it, and verifies it. */
async function downloadWithPublishedChecksum(url, target, label) {
  const finalUrl = await resolveUrl(url);
  const checksum = (await getText(`${finalUrl}.sha256`)).trim().split(/\s+/)[0];
  if (!/^[0-9a-f]{64}$/i.test(checksum)) throw new Error(`No valid checksum was published for ${finalUrl}`);
  await downloadVerified(finalUrl, target, checksum, label);
  return target;
}

async function getText(url) {
  const response = await get(url);
  const chunks = [];
  for await (const chunk of response) chunks.push(chunk);
  return Buffer.concat(chunks).toString('utf8');
}

/** Streams a URL to a file, checks its SHA-256 and moves it into place only when it matches. */
async function downloadVerified(url, target, expectedSha256, label) {
  fs.mkdirSync(path.dirname(target), { recursive: true });
  const response = await get(url);
  const total = Number(response.headers['content-length']) || 0;
  const hash = crypto.createHash('sha256');
  const bar = ui.progress(label);
  let received = 0;
  const meter = new Transform({
    transform(chunk, _encoding, callback) {
      received += chunk.length;
      hash.update(chunk);
      bar.update(received, total);
      callback(null, chunk);
    },
  });
  const temporary = `${target}.${process.pid}.part`;
  try {
    await pipeline(response, meter, fs.createWriteStream(temporary));
    bar.done();
    const actual = hash.digest('hex');
    if (expectedSha256 && actual !== expectedSha256.toLowerCase()) {
      throw new Error(`Checksum mismatch for ${path.basename(target)}: the download was corrupted or altered.`);
    }
    fs.renameSync(temporary, target);
  } finally {
    bar.done();
    fs.rmSync(temporary, { force: true });
  }
}

/** The app JAR for this exact package version, from the GitHub release with the same tag. */
async function ensureJar({ force = false } = {}) {
  if (process.env.MODELFLOW_JAR) {
    const local = path.resolve(process.env.MODELFLOW_JAR);
    if (!fs.existsSync(local)) throw new Error(`MODELFLOW_JAR points to a missing file: ${local}`);
    return local;
  }
  if (!force && fs.existsSync(paths.jarFile)) return paths.jarFile;
  const base = process.env.MODELFLOW_DOWNLOAD_BASE
    || `https://github.com/${paths.repository}/releases/download/v${paths.version}`;
  const name = path.basename(paths.jarFile);
  const checksum = (await getText(`${base}/${name}.sha256`)).trim().split(/\s+/)[0];
  if (!/^[0-9a-f]{64}$/i.test(checksum)) throw new Error('The release has no valid checksum file.');
  await downloadVerified(`${base}/${name}`, paths.jarFile, checksum, 'ModelFlow');
  removeOldJars();
  return paths.jarFile;
}

function removeOldJars() {
  for (const entry of fs.readdirSync(paths.libDir)) {
    if (/^modelflow-.*\.jar$/.test(entry) && path.join(paths.libDir, entry) !== paths.jarFile) {
      fs.rmSync(path.join(paths.libDir, entry), { force: true });
    }
  }
}

/** Downloads an Eclipse Temurin 21 JRE into ~/.modelflow/runtime and returns its java executable. */
async function downloadJava() {
  const os = paths.platform;
  const query = `architecture=${paths.arch}&image_type=jre&os=${os}&vendor=eclipse`;
  const releases = JSON.parse(await getText(`https://api.adoptium.net/v3/assets/latest/21/hotspot?${query}`));
  const binary = releases?.[0]?.binary?.package;
  if (!binary?.link || !binary?.checksum) {
    throw new Error(`No Java 21 runtime is published for ${os}/${paths.arch}. Install JDK 21 from https://adoptium.net`);
  }
  const archive = path.join(paths.runtimeDir, binary.name);
  await downloadVerified(binary.link, archive, binary.checksum, 'Java 21');
  const target = path.join(paths.runtimeDir, 'jre-21');
  const staging = `${target}.${process.pid}.tmp`;
  fs.rmSync(staging, { recursive: true, force: true });
  fs.mkdirSync(staging, { recursive: true });
  // tar ships with macOS, Linux and Windows 10 or later, and on Windows it also extracts .zip files.
  const result = spawnSync('tar', ['-xf', archive, '-C', staging], { stdio: 'inherit' });
  fs.rmSync(archive, { force: true });
  if (result.status !== 0) {
    fs.rmSync(staging, { recursive: true, force: true });
    throw new Error('Could not extract the Java runtime (tar failed).');
  }
  fs.rmSync(target, { recursive: true, force: true });
  fs.renameSync(staging, target);
  const java = findJavaIn(target);
  if (!java) throw new Error('The downloaded Java runtime has no java executable.');
  return java;
}

function findJavaIn(root, depth = 0) {
  const exe = paths.isWindows ? 'java.exe' : 'java';
  const direct = path.join(root, 'bin', exe);
  if (fs.existsSync(direct)) return direct;
  if (depth > 3 || !fs.existsSync(root)) return null;
  for (const entry of fs.readdirSync(root, { withFileTypes: true })) {
    if (entry.isDirectory()) {
      const found = findJavaIn(path.join(root, entry.name), depth + 1);
      if (found) return found;
    }
  }
  return null;
}

module.exports = { ensureJar, downloadJava, findJavaIn, downloadWithPublishedChecksum };
