import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { copyFile, mkdir, mkdtemp, readFile, rm, symlink, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { test } from 'node:test';
import { runInNewContext } from 'node:vm';
import { patchMarketplace } from '../hooks/usr/libexec/kimbox-marketplace.mjs';
import { patchSource } from '../hooks/usr/libexec/kimbox-oauth-guard.mjs';

const fixture = ['Visible', 'Installable'].map(kind =>
  `function marketplaceEntry${kind}OnHost(entry, client, platform) {
\tif (!marketplaceEntrySupportsClient(entry, client)) return false;
\treturn entry.platforms.includes(platform);
}`).join('\n');

function checks(code) {
  return runInNewContext(code + '\n[marketplaceEntryVisibleOnHost, marketplaceEntryInstallableOnHost]', {
    marketplaceEntrySupportsClient: (entry, client) => entry.clients.includes(client),
  });
}

function verify(code) {
  const linux = { platforms: ['linux'], clients: ['cli'] };
  const patched = patchMarketplace(code);
  for (const check of checks(code)) assert.equal(check(linux, 'cli', 'android'), false);
  for (const check of checks(patched)) {
    assert.equal(check(linux, 'cli', 'android'), true);
    assert.equal(check(linux, 'cli', 'linux'), true);
    assert.equal(check(linux, 'cli', 'win32'), false);
    assert.equal(check({ ...linux, clients: ['desktop'] }, 'cli', 'android'), false);
    assert.equal(check({ ...linux, platforms: ['darwin', 'win32'] }, 'cli', 'android'), false);
  }
}

test('only maps the Android OS for client-compatible Linux entries', () => verify(fixture));

test('partial or ambiguous anchors never patch one side of the market', () => {
  assert.equal(patchMarketplace(fixture.replace('Visible', 'Renamed')), undefined);
  assert.equal(patchMarketplace(fixture.replace('Installable', 'Renamed')), undefined);
  assert.equal(patchMarketplace(fixture + fixture), undefined);
});

test('terminal launcher follows the bundled entry, preserving arguments and unsupported versions', async t => {
  const prefix = await mkdtemp(join(tmpdir(), 'kimbox-market-'));
  t.after(() => rm(prefix, { recursive: true, force: true }));
  const pkg = join(prefix, 'lib/node_modules/@moonshot-ai/kimi-code');
  const entry = join(pkg, 'dist/main.mjs');
  const shim = join(prefix, 'libexec/kimbox-cli/kimi');
  const platform = join(prefix, 'android.mjs');
  await mkdir(join(pkg, 'dist'), { recursive: true });
  await mkdir(join(prefix, 'bin'));
  await mkdir(join(prefix, 'libexec/kimbox-cli'), { recursive: true });
  await symlink(process.execPath, join(prefix, 'bin/node'));
  await symlink(entry, join(prefix, 'bin/kimi'));
  await copyFile(new URL('../hooks/usr/libexec/kimbox-cli/kimi', import.meta.url), shim);
  await copyFile(new URL('../hooks/usr/libexec/kimbox-marketplace.mjs', import.meta.url),
    join(prefix, 'libexec/kimbox-marketplace.mjs'));
  await writeFile(platform, `Object.defineProperty(process, 'platform', { value: 'android' });`);
  await writeFile(entry, fixture + `
    const marketplaceEntrySupportsClient = () => true;
    const entry = { platforms: ['linux'] };
    console.log(JSON.stringify([marketplaceEntryVisibleOnHost(entry, 'cli', process.platform),
      marketplaceEntryInstallableOnHost(entry, 'cli', process.platform), process.platform, ...process.argv.slice(2)]));
  `);
  function run() {
    return JSON.parse(execFileSync('sh', [shim, 'a b', '--version'], {
      env: { PATH: process.env.PATH, HOME: prefix, PREFIX: prefix, NODE_OPTIONS: '--import=' + pathToFileURL(platform) },
    }));
  }
  await copyFile(entry, join(pkg, 'dist/app.mjs'));
  for (const version of ['2.11.0', '2.12.0', '9.0.0']) {
    if (version === '2.12.0') await writeFile(entry, "await import('./app.mjs');");
    await writeFile(join(pkg, 'package.json'), JSON.stringify({ name: '@moonshot-ai/kimi-code', version }));
    const supported = version !== '9.0.0';
    assert.deepEqual(run(), [supported, supported, 'android', 'a b', '--version']);
  }
  await rm(join(prefix, 'bin/kimi'));
  await writeFile(join(prefix, 'bin/kimi'), `#!/bin/sh\necho '["custom"]'\n`, { mode: 0o755 });
  assert.deepEqual(run(), ['custom']);
});

for (const bundle of (process.env.KIMBOX_TEST_BUNDLES || '').split(':').filter(Boolean)) {
  test('real KCC marketplace, cloud-only semantics and OAuth lifecycle compose', async () => {
    const source = await readFile(bundle, 'utf8');
    const start = source.indexOf('function marketplaceEntrySupportsClient(');
    const end = source.indexOf('function pluginMarketplaceUrl(', start);
    assert(start >= 0 && end > start);
    const original = source.slice(start, end);
    verify(original);
    const [visible, installable] = checks(patchMarketplace(original));
    assert.equal(visible({ platforms: ['cloud'] }, 'cli', 'android'), true);
    assert.equal(installable({ platforms: ['cloud'] }, 'cli', 'android'), false);
    assert.equal(installable({}, 'cli', 'android'), true);
    const guarded = patchSource(source);
    assert(guarded && patchMarketplace(guarded));
    assert.equal(patchMarketplace(guarded), patchSource(patchMarketplace(source)));
  });
}
