'use strict';
const assert = require('node:assert/strict');
const http = require('node:http');
const { test, before, after } = require('node:test');

let server;
before(async () => {
  server = http.createServer((request, response) => {
    response.setHeader('Content-Type', 'application/json');
    if (request.url.startsWith('/v1/models') && request.headers['x-api-key']) {
      if (request.headers['x-api-key'] === 'bad') { response.statusCode = 401; return response.end('{"error":{"message":"invalid"}}'); }
      assert.equal(request.headers['anthropic-version'], '2023-06-01');
      return response.end(JSON.stringify({ data: [
        { id: 'claude-haiku-5-5', display_name: 'Claude Haiku 5.5', created_at: '2026-05-01T00:00:00Z' },
        { id: 'claude-opus-5-5', display_name: 'Claude Opus 5.5', created_at: '2026-09-01T00:00:00Z' },
      ] }));
    }
    if (request.url.startsWith('/v1/models')) {
      assert.equal(request.headers.authorization, 'Bearer sk-test');
      return response.end(JSON.stringify({ data: [
        { id: 'gpt-4.1', created: 100 }, { id: 'gpt-4.1-2025-04-14', created: 100 }, { id: 'gpt-5.2', created: 300 },
        { id: 'o4-mini', created: 200 }, { id: 'text-embedding-3-small', created: 400 }, { id: 'tts-1', created: 400 },
        { id: 'gpt-image-1', created: 400 }, { id: 'gpt-4o-realtime-preview', created: 400 },
      ] }));
    }
    response.statusCode = 404;
    response.end('{}');
  });
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
  const url = `http://127.0.0.1:${server.address().port}`;
  process.env.OPENAI_BASE_URL = `${url}/v1`;
  process.env.ANTHROPIC_BASE_URL = url;
});
after(() => server.close());

const models = require('../lib/models');

test('lists OpenAI chat models newest first, without snapshots or non-chat models', async () => {
  const list = await models.listCloud('openai', 'sk-test');
  assert.deepEqual(list.map((m) => m.model), ['gpt-5.2', 'o4-mini', 'gpt-4.1']);
  const all = await models.listCloud('openai', 'sk-test', true);
  assert.ok(all.some((m) => m.model === 'gpt-4.1-2025-04-14'));
});

test('lists Anthropic models newest first with display names', async () => {
  const list = await models.listCloud('anthropic', 'sk-ant');
  assert.deepEqual(list.map((m) => m.model), ['claude-opus-5-5', 'claude-haiku-5-5']);
  assert.equal(list[0].detail, 'Claude Opus 5.5');
  await assert.rejects(models.listCloud('anthropic', 'bad'), /rejected/);
});

test('parses provider:model choices', () => {
  assert.deepEqual(models.parseChoice('ollama:qwen3.5:4b'), { provider: 'ollama', model: 'qwen3.5:4b' });
  assert.deepEqual(models.parseChoice('claude-sonnet-5-5'), { provider: 'anthropic', model: 'claude-sonnet-5-5' });
  assert.deepEqual(models.parseChoice('o3'), { provider: 'openai', model: 'o3' });
  assert.equal(models.parseChoice('mystery'), null);
  assert.deepEqual(models.defaultFor('strong', ['anthropic']), { provider: 'anthropic', model: 'claude-sonnet-5-5' });
  assert.deepEqual(models.defaultFor('fast', ['openai', 'anthropic']), { provider: 'openai', model: 'gpt-4.1-mini' });
});
