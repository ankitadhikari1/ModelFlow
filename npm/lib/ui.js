'use strict';

const readline = require('node:readline');

const color = process.stdout.isTTY && !process.env.NO_COLOR;
const paint = (code) => (text) => (color ? `\x1b[${code}m${text}\x1b[0m` : String(text));
const bold = paint('1');
const dim = paint('2');
const red = paint('31');
const green = paint('32');
const yellow = paint('33');
const cyan = paint('36');

const ok = (name, detail = '') => console.log(`  ${green('✓')}  ${bold(name.padEnd(10))} ${dim(detail)}`);
const warn = (name, detail = '') => console.log(`  ${yellow('!')}  ${bold(name.padEnd(10))} ${detail}`);
const fail = (name, detail = '') => console.log(`  ${red('✗')}  ${bold(name.padEnd(10))} ${red(detail)}`);
const hint = (text) => console.log(`     ${dim(text)}`);

function ask(question, fallback = '') {
  const rl = readline.createInterface({ input: process.stdin, output: process.stdout });
  return new Promise((resolve) => {
    rl.question(question, (answer) => {
      rl.close();
      resolve(answer.trim() || fallback);
    });
  });
}

async function confirm(question, defaultYes = false) {
  const answer = (await ask(`${question} ${dim(defaultYes ? '[Y/n]' : '[y/N]')} `)).toLowerCase();
  return answer ? answer.startsWith('y') : defaultYes;
}

/** Reads a secret without echoing it. Falls back to a normal prompt when stdin is not a terminal. */
function askSecret(question) {
  if (!process.stdin.isTTY) return ask(question);
  return new Promise((resolve, reject) => {
    const input = process.stdin;
    process.stdout.write(question);
    let value = '';
    input.setRawMode(true);
    input.resume();
    input.setEncoding('utf8');
    const finish = (error) => {
      input.setRawMode(false);
      input.pause();
      input.removeListener('data', onData);
      process.stdout.write('\n');
      if (error) reject(error);
      else resolve(value.trim());
    };
    const onData = (chunk) => {
      for (const ch of chunk) {
        if (ch === '\r' || ch === '\n' || ch === '\u0004') return finish();
        if (ch === '\u0003') return finish(new Error('Cancelled'));
        if (ch === '\u007f' || ch === '\b') {
          if (value.length) {
            value = value.slice(0, -1);
            process.stdout.write('\b \b');
          }
        } else if (ch >= ' ') {
          value += ch;
          process.stdout.write('*');
        }
      }
    };
    input.on('data', onData);
  });
}

/** One-line progress for downloads. */
function progress(label) {
  let last = 0;
  return {
    update(received, total) {
      const now = Date.now();
      if (!process.stdout.isTTY || now - last < 150) return;
      last = now;
      const mb = (n) => (n / 1048576).toFixed(1);
      const pct = total ? ` ${Math.floor((received / total) * 100)}%` : '';
      process.stdout.write(`\r  ${cyan('↓')}  ${bold(label.padEnd(10))} ${mb(received)}${total ? `/${mb(total)}` : ''} MB${pct}   `);
    },
    done() {
      if (process.stdout.isTTY) process.stdout.write('\r\x1b[2K');
    },
  };
}

module.exports = { bold, dim, red, green, yellow, cyan, ok, warn, fail, hint, ask, askSecret, confirm, progress };
