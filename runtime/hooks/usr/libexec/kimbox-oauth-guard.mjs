// App-owned compatibility hook. Upstream package files and credentials stay untouched.
// A rotated refresh token must reach storage before a normal Web shutdown exits.
import { registerHooks } from 'node:module';
import { readFileSync, realpathSync } from 'node:fs';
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

export function patchBundle(source) {
  // Core track/drain anchors are the only precondition for lifecycle protection.
  // The RESPONSE / GRANT_HELPER anchors only power diagnostic HTTP status events:
  // if they drift, keep drain protection active and report guard_enabled_no_diag.
  const once = (needle) => source.indexOf(needle) >= 0 && source.indexOf(needle) === source.lastIndexOf(needle);
  if (![REFRESH, SHUTDOWN, REFRESH_FUNCTION].every(once)) return undefined;

  let patched = source;
  let diagnostics = false;
  const refreshStart = source.indexOf(REFRESH_FUNCTION);
  const shared = source.startsWith(REFRESH_FUNCTION + '\n\t' + SHARED_REFRESH, refreshStart);
  if (!shared || once(GRANT_HELPER)) {
    const start = shared ? source.indexOf(GRANT_HELPER) : refreshStart;
    const end = source.indexOf('\n}', start);
    const responseAt = source.indexOf(RESPONSE, start);
    if (end >= 0 && responseAt >= start && responseAt < end && responseAt - start <= 5000 &&
        source.lastIndexOf(RESPONSE, end) === responseAt) {
      const condition = shared ? 'if (params.grant_type === "refresh_token") ' : '';
      patched = patched.slice(0, responseAt) + `${condition}${GUARD}.response(status, data);\n\t\t` + patched.slice(responseAt);
      diagnostics = true;
    }
  }
  patched = patched
    .replace(REFRESH, `const promise = ${GUARD}.track(() => this.doEnsureFresh(force)).finally(() => {`)
    .replace(SHUTDOWN, `${SHUTDOWN}\n\t\tawait ${GUARD}.drain();`);
  return { source: patched, diagnostics };
}

export function patchSource(source) {
  return patchBundle(source)?.source;
}

if (process.env.KIMBOX_OAUTH_GUARD === '1') {
  const guard = createGuard();
  globalThis[KEY] = guard;
  let entry;
  try { entry = realpathSync(process.argv[1]); } catch {}
  if (entry?.endsWith('/@moonshot-ai/kimi-code/dist/main.mjs')) {
    const entryUrl = pathToFileURL(entry);
    let target = entryUrl.href;
    try {
      const pkg = JSON.parse(readFileSync(new URL('../package.json', entryUrl), 'utf8'));
      if (pkg.name === '@moonshot-ai/kimi-code' && pkg.version === '2.12.0') {
        target = new URL('app.mjs', entryUrl).href;
      }
    } catch { /* retain legacy single-bundle detection */ }
    registerHooks({
      load(url, context, nextLoad) {
        const result = nextLoad(url, context);
        if (url !== target || result.format !== 'module') return result;
        const source = typeof result.source === 'string' ? result.source : Buffer.from(result.source).toString('utf8');
        const patched = patchBundle(source);
        const eventName = patched === undefined ? 'unsupported_engine' : patched.diagnostics ? 'guard_enabled' : 'guard_enabled_no_diag';
        guard.event(eventName);
        return patched === undefined ? result : { ...result, source: patched.source };
      },
    });
  }
}
