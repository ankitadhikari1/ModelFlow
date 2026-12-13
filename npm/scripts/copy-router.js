'use strict';
// Copies the Laya router service into the package before `npm pack` / `npm publish`.
const fs = require('node:fs');
const path = require('node:path');

const source = path.join(__dirname, '..', '..', 'laya-service');
const target = path.join(__dirname, '..', 'laya-service');
fs.mkdirSync(target, { recursive: true });
for (const file of ['app.py', 'requirements.txt']) {
  fs.copyFileSync(path.join(source, file), path.join(target, file));
}
console.log('Copied the router service into the package.');
