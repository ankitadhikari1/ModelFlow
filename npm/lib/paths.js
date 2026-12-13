'use strict';

const os = require('node:os');
const path = require('node:path');

const pkg = require('../package.json');

/** Per-user data folder shared with the Java app (MODELFLOW_HOME). */
const home = process.env.MODELFLOW_HOME
  ? path.resolve(process.env.MODELFLOW_HOME)
  : path.join(os.homedir(), '.modelflow');

const platform = process.platform === 'darwin' ? 'mac' : process.platform === 'win32' ? 'windows' : 'linux';
const arch = process.arch === 'arm64' ? 'aarch64' : 'x64';

module.exports = {
  version: pkg.version,
  repository: 'ankitadhikari1/ModelFlow',
  home,
  envFile: path.join(home, '.env'),
  libDir: path.join(home, 'lib'),
  runtimeDir: path.join(home, 'runtime'),
  routerDir: path.join(home, 'router'),
  logDir: path.join(home, 'logs'),
  jarFile: path.join(home, 'lib', `modelflow-${pkg.version}.jar`),
  packagedRouter: path.join(__dirname, '..', 'laya-service'),
  platform,
  arch,
  isWindows: platform === 'windows',
};
