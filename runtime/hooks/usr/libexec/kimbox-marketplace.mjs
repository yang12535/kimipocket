// Android 的 Node.js 将 process.platform 设为 android。KCC 2.11/2.12 只为插件市场
// 定义 darwin/win32/linux/cloud。仅在两处市场判定中按 Linux 匹配，不改客户端身份。
import { registerHooks } from 'node:module';
import { realpathSync, readFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';

const checks = ['Installable', 'Visible'].map(kind =>
  'function marketplaceEntry' + kind + 'OnHost(entry, client, platform) {\n' +
  '\tif (!marketplaceEntrySupportsClient(entry, client)) return false;');

export function patchMarketplace(source) {
  // 任一锚点变化或重复时保留原版，避免列表和安装路径行为不一致。
  if (checks.some(key => source.indexOf(key) < 0 || source.indexOf(key) !== source.lastIndexOf(key))) return;
  for (const key of checks) {
    source = source.replace(key, key + '\n\tif (platform === "android") platform = "linux";');
  }
  return source;
}

function engineEntry() {
  if (process.platform !== 'android') return;
  try {
    const path = realpathSync(process.argv[1]);
    if (!path.endsWith('/@moonshot-ai/kimi-code/dist/main.mjs')) return;
    const url = pathToFileURL(path);
    const pkg = JSON.parse(readFileSync(new URL('../package.json', url), 'utf8'));
    if (pkg.name !== '@moonshot-ai/kimi-code') return;
    if (pkg.version === '2.11.0') return url.href;
    if (pkg.version === '2.12.0') return new URL('app.mjs', url).href;
  } catch {}
}

const entry = engineEntry();
if (entry) {
  registerHooks({
    load(url, context, nextLoad) {
      const result = nextLoad(url, context);
      if (url !== entry || result.format !== 'module') return result;
      const source = typeof result.source === 'string' ? result.source : Buffer.from(result.source).toString('utf8');
      const patched = patchMarketplace(source);
      if (patched === undefined) return result;
      return { ...result, source: patched };
    },
  });
}
