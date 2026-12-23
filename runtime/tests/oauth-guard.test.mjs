import assert from 'node:assert/strict';
import { test } from 'node:test';
import { readFile, mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fork } from 'node:child_process';
import { createGuard, patchSource } from '../hooks/usr/libexec/kimbox-oauth-guard.mjs';

test('drain waits for persistence, blocks new refreshes, and does not leak errors', async () => {
  const logs = [];
  const guard = createGuard({ log: (line) => logs.push(line) });
  let complete;
  const refresh = guard.track(() => new Promise((resolve) => { complete = resolve; }));
  await Promise.resolve();
  let drained = false;
  const stopping = guard.drain().then(() => { drained = true; });
  await Promise.resolve();
  assert.equal(drained, false);
  await assert.rejects(guard.track(() => assert.fail('must not send another request')), /shutting down/);
  complete();
  await Promise.all([refresh, stopping]);
  assert.equal(drained, true);
  guard.response(403, { error: 'SECRET', access_token: 'SECRET', error_description: 'SECRET' });
  assert(!logs.join('').includes('SECRET'));
});

test('shutdown is bounded when an operation never settles', async () => {
  const guard = createGuard({ timeoutMs: 25, log() {} });
  guard.track(() => new Promise(() => {}));
  assert.equal(await guard.drain(), false);
});

test('filesystem failure settles shutdown and logs only the errno', async () => {
  const logs = [];
  const guard = createGuard({ log: (line) => logs.push(line) });
  await assert.rejects(guard.track(async () => { throw Object.assign(new Error('SECRET'), { code: 'EACCES' }); }));
  assert.equal(await guard.drain(), true);
  assert(logs.join('').includes('EACCES'));
  assert(!logs.join('').includes('SECRET'));
});

test('unrecognized bundles are left untouched', () => {
  assert.equal(patchSource('export const version = "future";'), undefined);
});

// Pass real installed/npm bundles, never check the multi-megabyte files into git.
for (const bundle of (process.env.KIMBOX_TEST_BUNDLES || '').split(':').filter(Boolean)) {
  test(`actual OAuth manager + Web SIGTERM preserve rotated credentials: ${bundle}`, async () => {
    const source = await readFile(bundle, 'utf8');
    assert(patchSource(source), 'all compatibility anchors must match');
    const dir = await mkdtemp(join(tmpdir(), 'kimbox-oauth-'));
    try {
      for (const guarded of [false, true]) {
        const output = join(dir, guarded ? 'protected.json' : 'baseline.json');
        const child = fork(new URL('./oauth-shutdown-worker.mjs', import.meta.url), [bundle, output, String(guarded)], { stdio: ['ignore', 'ignore', 'pipe', 'ipc'] });
        let errors = '';
        child.stderr.on('data', (data) => { errors += data; });
        const exit = new Promise((resolve, reject) => {
          const deadline = setTimeout(() => { child.kill('SIGKILL'); reject(new Error('child timeout')); }, 8000);
          child.on('error', reject);
          child.on('exit', (code) => { clearTimeout(deadline); resolve(code); });
        });
        child.on('message', (message) => { if (message === 'server_rotated') child.kill('SIGTERM'); });
        assert.equal(await exit, 0, errors);
        const state = JSON.parse(await readFile(output, 'utf8'));
        assert.equal(state.refreshToken, guarded ? 'new-synthetic-token' : 'old-synthetic-token');
      }
    } finally { await rm(dir, { recursive: true, force: true }); }
  });
}

test('shared token grant helper observes refreshes only and rejects incomplete bundles', async () => {
  const source = `async function postTokenGrantWithRetry(config, params, options, classifyHttpError, exhaustedError) {
        const status = 200, data = {access_token:"synthetic"};
        if (status === 200 && typeof data["access_token"] === "string") return tokenFromResponse(data);
}
async function refreshAccessToken(config, refreshToken, options) {
\treturn postTokenGrantWithRetry(config, {
\t\tclient_id: config.clientId,
\t\tgrant_type: "refresh_token",
\t}, options);
}
class Manager { run(force) { const promise = this.doEnsureFresh(force).finally(() => {}); } }
async function shutdown() {
        stopping = true;
\t\trunning?.logger.info({ reason }, "server shutting down");
}`;
  const { runInNewContext } = await import('node:vm');
  const events = [];
  const guarded = patchSource(source);
  assert(guarded);
  const run = runInNewContext(guarded + '\nglobalThis[Symbol.for("kimbox.oauth.lifecycle.v1")] = guard; postTokenGrantWithRetry;', {
    tokenFromResponse: () => true, guard: { response(status) { events.push(status); } },
  });
  assert.equal(await run({}, { grant_type: 'switch_workspace' }), true);
  assert.deepEqual(events, []);
  assert.equal(await run({}, { grant_type: 'refresh_token' }), true);
  assert.deepEqual(events, [200]);
  assert.equal(patchSource(source.replace('params, options, classifyHttpError', 'other, options, classifyHttpError')), undefined);
  assert.equal(patchSource(source.replace('access_token"]', 'unknown"]')), undefined);
});
