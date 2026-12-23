// App-owned compatibility hook. Upstream package files and credentials stay untouched.
// A rotated refresh token must reach storage before a normal Web shutdown exits.
import { registerHooks } from 'node:module';
import { realpathSync } from 'node:fs';
import { pathToFileURL } from 'node:url';

const KEY = Symbol.for('kimbox.oauth.lifecycle.v1');
const REFRESH = 'const promise = this.doEnsureFresh(force).finally(() => {';
const SHUTDOWN = 'stopping = true;\n\t\trunning?.logger.info({ reason }, "server shutting down");';
const RESPONSE = 'if (status === 200 && typeof data["access_token"] === "string") return tokenFromResponse(data);';
const REFRESH_FUNCTION = 'async function refreshAccessToken(config, refreshToken, options) {';
const GRANT_HELPER = 'async function postTokenGrantWithRetry(config, params, options, classifyHttpError, exhaustedError) {';
const SHARED_REFRESH = 'return postTokenGrantWithRetry(config, {\n\t\tclient_id: config.clientId,\n\t\tgrant_type: "refresh_token",';
const GUARD = 'globalThis[Symbol.for("kimbox.oauth.lifecycle.v1")]';

export function createGuard({ timeoutMs = 105_000, log = (line) => console.error(line) } = {}) {
  const pending = new Set();
  let stopping = false;
  let draining;
  // Only constant event names, numbers and allowlisted error codes reach logs.
  const event = (name, fields = {}) => {
    try { log(`[kimbox-oauth] ${JSON.stringify({ time: new Date().toISOString(), event: name, ...fields })}`); } catch {}
  };
  return {
    track(work) {
      if (stopping) return Promise.reject(new Error('Kimbox engine is shutting down; retry after restart.'));
      const promise = Promise.resolve().then(work);
      pending.add(promise);
      promise.then(() => {
        pending.delete(promise);
      }, (error) => {
        pending.delete(promise);
        const code = ['EACCES', 'EPERM', 'ENOSPC', 'EROFS', 'EIO'].includes(error?.code) ? error.code : 'other';
        event('refresh_operation_failed', { code });
      });
      return promise;
    },
    response(status, data) {
      const allowed = ['invalid_grant', 'invalid_client', 'invalid_request', 'access_denied', 'temporarily_unavailable', 'server_error'];
      event('refresh_response', {
        status: Number.isInteger(status) ? status : 0,
        code: allowed.includes(data?.error) ? data.error : 'other',
      });
    },
    drain() {
      if (draining) return draining;
      stopping = true;
      draining = (async () => {
        if (pending.size === 0) return true;
        event('shutdown_wait', { pending: pending.size });
        let timer;
        const done = await Promise.race([
          Promise.allSettled([...pending]).then(() => true),
          new Promise((resolve) => { timer = setTimeout(() => resolve(false), timeoutMs); }),
        ]);
        clearTimeout(timer);
        event(done ? 'shutdown_drained' : 'shutdown_timeout');
        return done;
      })();
      return draining;
    },
    event,
  };
}

export function patchSource(source) {
  // Validate every anchor before changing any source. Unknown future bundles run
  // unchanged with an explicit diagnostic, rather than getting a partial patch.
  const once = (needle) => source.indexOf(needle) >= 0 && source.indexOf(needle) === source.lastIndexOf(needle);
  if (![REFRESH, SHUTDOWN, REFRESH_FUNCTION].every(once)) return undefined;
  const refreshStart = source.indexOf(REFRESH_FUNCTION);
  // 2.11 shares the response handler with workspace switches. Observe only
  // refresh grants, and require the response to be inside the matching function.
  const shared = source.startsWith(REFRESH_FUNCTION + '\n\t' + SHARED_REFRESH, refreshStart);
  if (shared && !once(GRANT_HELPER)) return undefined;
  const start = shared ? source.indexOf(GRANT_HELPER) : refreshStart;
  const end = source.indexOf('\n}', start);
  const responseAt = source.indexOf(RESPONSE, start);
  if (end < 0 || responseAt < 0 || responseAt >= end || responseAt - start > 5000) return undefined;
  if (source.lastIndexOf(RESPONSE, end) !== responseAt) return undefined;
  const condition = shared ? 'if (params.grant_type === "refresh_token") ' : '';
  source = source.slice(0, responseAt) + `${condition}${GUARD}.response(status, data);\n\t\t` + source.slice(responseAt);
  return source
    .replace(REFRESH, `const promise = ${GUARD}.track(() => this.doEnsureFresh(force)).finally(() => {`)
    .replace(SHUTDOWN, `${SHUTDOWN}\n\t\tawait ${GUARD}.drain();`);
}

if (process.env.KIMBOX_OAUTH_GUARD === '1') {
  const guard = createGuard();
  globalThis[KEY] = guard;
  let entry;
  try { entry = realpathSync(process.argv[1]); } catch {}
  if (entry?.endsWith('/@moonshot-ai/kimi-code/dist/main.mjs')) {
    const entryUrl = pathToFileURL(entry).href;
    registerHooks({
      load(url, context, nextLoad) {
        const result = nextLoad(url, context);
        if (url !== entryUrl || result.format !== 'module') return result;
        const source = typeof result.source === 'string' ? result.source : Buffer.from(result.source).toString('utf8');
        const patched = patchSource(source);
        guard.event(patched === undefined ? 'unsupported_engine' : 'guard_enabled');
        return patched === undefined ? result : { ...result, source: patched };
      },
    });
  }
}
