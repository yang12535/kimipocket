// Isolate the real bundled OAuth manager and Web shutdown; no real account/network.
import vm from 'node:vm';
import { readFile, writeFile } from 'node:fs/promises';
import { setTimeout as sleep } from 'node:timers/promises';
import { createGuard, patchSource } from '../hooks/usr/libexec/kimbox-oauth-guard.mjs';

const [bundle, output, guarded] = process.argv.slice(2);
let source = await readFile(bundle, 'utf8');
if (guarded === 'true') source = patchSource(source);
const classStart = source.indexOf('OAuthManager = class {');
const classEnd = source.indexOf('\n\t};', classStart) + '\n\t};'.length;
const serverStart = source.indexOf('async function runServerInProcess(options, hooks) {');
const serverEnd = source.indexOf('return new Promise(() => {});\n}', serverStart) + 'return new Promise(() => {});\n}'.length;
if (classStart < 0 || classEnd < classStart || serverEnd < serverStart) throw new Error('unsupported fixture bundle');
const noop = () => {};
const logger = { info: noop, error: noop };
class OAuthError extends Error {}
const context = vm.createContext({
  process, setTimeout, clearTimeout,
  OAuthUnauthorizedError: class extends OAuthError {}, OAuthError$1: OAuthError, OAuthError$2: OAuthError,
  defaultRefreshThreshold: () => 300, DEFAULT_DEVICE_CODE_TIMEOUT_MS: 900000,
  defaultSleep: (ms) => sleep(ms),
  classifyToken: (token) => token ? { kind: token.accessToken ? 'valid' : 'revoked', token } : { kind: 'missing' },
  revokedTombstone: () => ({ accessToken: '', refreshToken: '', expiresAt: 0, expiresIn: 0 }),
  getVersion: () => 'fixture', initializeServerTelemetry$1: noop,
  createServerLogger: () => logger, serverWebAssetsDir: () => undefined,
  startServer: async () => ({ host: 'localhost', port: 0, close: async () => {} }),
  createKimiCodeHostIdentity: () => ({}), track: noop, shutdownTelemetry: async () => {}, CLI_SHUTDOWN_TIMEOUT_MS: 100,
});
// 2.12 dynamically imports the server. Keep the real shutdown path and stub only the server transport.
context.init_src = noop;
context.src_exports$1 = { createServerLogger: context.createServerLogger, startServer: context.startServer };
context[Symbol.for('kimbox.oauth.lifecycle.v1')] = createGuard({ log: noop });
vm.runInContext(source.slice(classStart, classEnd) + '\n' + source.slice(serverStart, serverEnd), context);
let token = { accessToken: 'synthetic-access', refreshToken: 'old-synthetic-token', expiresAt: 1, expiresIn: 900 };
await writeFile(output, JSON.stringify(token));
const manager = new context.OAuthManager({
  config: { name: 'fixture' },
  storage: {
    load: async () => token,
    save: async (_, value) => { await sleep(100); await writeFile(output, JSON.stringify(value)); token = value; },
  },
  refreshTokenImpl: async () => {
    process.send('server_rotated');
    await sleep(350); // Server accepted rotation, but the response has not arrived.
    return { ...token, refreshToken: 'new-synthetic-token', expiresAt: Date.now() / 1000 + 900 };
  },
});
context.runServerInProcess({}, { onReady: () => { manager.ensureFresh().catch((error) => { console.error(error); process.exit(1); }); } });
