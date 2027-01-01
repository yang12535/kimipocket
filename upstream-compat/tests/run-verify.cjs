#!/usr/bin/env node
/*
 * 一键运行 upstream-compat 的两个浏览器验证脚本（人工/实验分层，不进默认无头 CI）。
 *
 * 用法：
 *   cd upstream-compat/tests
 *   npm ci
 *   npm run preflight                                   # 环境预检（playwright-core / Chrome / KCC / 资源文件）
 *   npm run verify:desktop-settings                     # 自起隔离 KCC（临时 HOME + 随机 loopback 端口）跑问题 3
 *   npm run verify:keyboard                             # 自起隔离 KCC 跑问题 1；或指定外部隔离实例（见下）
 *   ENGINE_BASE=http://127.0.0.1:<port> TOKEN_FILE=<隔离HOME>/.kimi-code/server.token npm run verify:keyboard
 *   npm run verify:all                                  # 依次运行上述两项（隔离模式）
 *
 * 可选环境变量：
 *   KIMI_BIN        kimi CLI 路径或入口 main.mjs（默认 PATH 上的 kimi；已验证基线 KCC 2.11.0）
 *   CHROME_BIN      Chrome/Chromium 可执行文件路径（默认 /usr/bin/google-chrome）
 *   PLAYWRIGHT_CORE 自定义 playwright-core 路径（默认本目录 npm ci 安装的 node_modules/playwright-core）
 *   ENGINE_BASE / TOKEN_FILE  keyboard 专用的外部隔离引擎 loopback 地址与 token 文件（两者须同时设置；
 *                             仅接受 127.0.0.1/localhost 且拒绝生产默认端口 17234）
 *
 * 安全约束：从不读取或连接 17234；自起引擎只用全新临时 HOME（拒绝放在仓库内）与临时端口，
 * 退出时只清理本进程拉起的进程组、删除 server.token 并验证端口关闭。
 */
'use strict';

const fs = require('fs');
const http = require('http');
const net = require('net');
const os = require('os');
const path = require('path');
const { spawn, execFileSync } = require('child_process');

const HERE = __dirname;
const REPO_ROOT = path.resolve(HERE, '../..');
const WORK_PARENT = path.resolve(REPO_ROOT, '..');
const PKG = JSON.parse(fs.readFileSync(path.join(HERE, 'package.json'), 'utf8'));
const EXPECTED_PLAYWRIGHT = PKG.dependencies['playwright-core'];
const BASELINE_KCC = '2.11.0';

const KIMI_BIN = process.env.KIMI_BIN || 'kimi';
const CHROME_BIN = process.env.CHROME_BIN || '/usr/bin/google-chrome';
const PLAYWRIGHT_CORE = process.env.PLAYWRIGHT_CORE || path.join(HERE, 'node_modules', 'playwright-core');

const SCRIPTS = {
  'desktop-settings': path.join(HERE, 'desktop_settings_verify.cjs'),
  keyboard: path.join(HERE, 'keyboard_swipe_verify.cjs'),
};
const GUARD_ASSETS = [
  'composer-arrow-guard.js',
  'desktop-settings-open.js',
  'desktop-settings-guard.js',
  'desktop-settings-back.js',
].map((name) => path.resolve(HERE, '../assets/upstream-compat', name));

function usage() {
  console.log(fs.readFileSync(__filename, 'utf8').split('*/')[0].replace(/^\/\*\n?/, ''));
}

function resolveExecutable(cmd) {
  if (cmd.includes(path.sep)) {
    const real = fs.realpathSync(cmd);
    fs.accessSync(real, fs.constants.X_OK);
    return real;
  }
  for (const dir of (process.env.PATH || '').split(path.delimiter)) {
    if (!dir) continue;
    const p = path.join(dir, cmd);
    try {
      fs.statSync(p);
      fs.accessSync(p, fs.constants.X_OK);
      return fs.realpathSync(p);
    } catch (_) {}
  }
  throw new Error(`在 PATH 中找不到 KIMI_BIN=${cmd}（可通过 KIMI_BIN=/path/to/main.mjs 指定）`);
}

function kimiCommand(realKimiBin, extraArgs) {
  const useNode = /\.(?:mjs|cjs|js)$/.test(realKimiBin);
  return useNode
    ? { cmd: process.execPath, args: [realKimiBin, ...extraArgs] }
    : { cmd: realKimiBin, args: extraArgs };
}

function assertLoopbackBase(base) {
  const u = new URL(base);
  if (u.protocol !== 'http:' || (u.hostname !== '127.0.0.1' && u.hostname !== 'localhost') || u.username || u.password) {
    throw new Error('ENGINE_BASE 必须是 http://127.0.0.1:<port> 或 http://localhost:<port> 且不含凭据');
  }
  if (u.port === '17234') {
    throw new Error('安全拒绝：ENGINE_BASE 指向默认生产端口 17234，请使用隔离临时实例');
  }
  return u;
}

function httpRequest(urlStr, method = 'GET', headers = {}, timeoutMs = 1500) {
  return new Promise((resolve, reject) => {
    const req = http.request(urlStr, { method, headers, timeout: timeoutMs }, (res) => {
      res.resume();
      res.on('end', () => resolve(res.statusCode || 0));
    });
    req.on('timeout', () => req.destroy(new Error('timeout')));
    req.on('error', reject);
    req.end();
  });
}

function isPortListening(port) {
  return new Promise((resolve) => {
    const sock = net.createConnection({ host: '127.0.0.1', port });
    const done = (val) => { sock.destroy(); resolve(val); };
    sock.once('connect', () => done(true));
    sock.once('error', () => done(false));
    sock.setTimeout(800, () => done(false));
  });
}

async function pickPort(candidates) {
  const tryListen = (port) => new Promise((resolve) => {
    const srv = net.createServer();
    srv.once('error', () => resolve(0));
    srv.listen(port, '127.0.0.1', () => {
      const addr = srv.address();
      const actual = addr && typeof addr === 'object' ? addr.port : 0;
      srv.close(() => resolve(actual || 0));
    });
  });
  for (const candidate of candidates) {
    if (candidate === 17234) continue;
    const got = await tryListen(candidate);
    if (got && got !== 17234) return got;
  }
  throw new Error('无法分配非 17234 的空闲 loopback 端口');
}

function waitForExit(child, timeoutMs) {
  if (!child || child.exitCode !== null || child.signalCode !== null) return Promise.resolve(true);
  return new Promise((resolve) => {
    let settled = false;
    const done = (val) => { if (!settled) { settled = true; resolve(val); } };
    child.once('exit', () => done(true));
    setTimeout(() => done(false), timeoutMs).unref();
  });
}

function signalOwnGroup(child, signal) {
  if (!child || !child.pid) return;
  try { process.kill(-child.pid, signal); } catch (_) {}
  try { process.kill(child.pid, signal); } catch (_) {}
}

async function waitServerReady(origin, child) {
  const deadline = Date.now() + 35000;
  while (Date.now() < deadline) {
    if (child.exitCode !== null || child.signalCode !== null) {
      throw new Error(`隔离 kimi server 提前退出（code=${child.exitCode}, signal=${child.signalCode}）`);
    }
    try {
      if (await httpRequest(`${origin}/api/v1/healthz`, 'GET', {}, 1500) === 200) return;
    } catch (_) {}
    await new Promise((r) => setTimeout(r, 250));
  }
  throw new Error('等待隔离 kimi server healthz 超时（35s）');
}

async function readServerToken(homeDir) {
  const tokenPath = path.join(homeDir, '.kimi-code', 'server.token');
  for (let i = 0; i < 50; i++) {
    try {
      const t = fs.readFileSync(tokenPath, 'utf8').trim();
      if (t) return { tokenPath, token: t };
    } catch (_) {}
    await new Promise((r) => setTimeout(r, 100));
  }
  throw new Error(`未找到隔离实例 server.token：${tokenPath}`);
}

function validateTempParent(envName, defaultSubdir) {
  const dir = path.resolve(process.env[envName] || path.join(os.tmpdir(), defaultSubdir));
  if (dir === REPO_ROOT || dir.startsWith(REPO_ROOT + path.sep) ||
      dir === WORK_PARENT || dir === path.parse(dir).root) {
    throw new Error(`拒绝使用仓库内或不安全的临时目录：${dir}（${envName}）`);
  }
  fs.mkdirSync(dir, { recursive: true });
  return fs.mkdtempSync(path.join(dir, 'run-'));
}

async function startIsolatedServer({ prefix = 'KEYBOARD', subdir = 'keyboard', ports = [34841, 34842, 34843, 0] } = {}) {
  const realKimiBin = resolveExecutable(KIMI_BIN);
  const port = await pickPort(ports);
  const origin = `http://127.0.0.1:${port}`;
  const tmpRoot = validateTempParent(`${prefix}_VERIFY_DIR`, `kimipocket-${subdir}-verify`);
  const homeDir = path.join(tmpRoot, 'home');
  fs.mkdirSync(homeDir, { recursive: true });
  const { cmd, args } = kimiCommand(realKimiBin, ['server', '--port', String(port)]);
  const child = spawn(cmd, args, {
    cwd: homeDir,
    env: {
      PATH: process.env.PATH,
      HOME: homeDir,
      KIMI_CODE_HOME: path.join(homeDir, '.kimi-code'),
      XDG_CONFIG_HOME: path.join(homeDir, '.config'),
      XDG_CACHE_HOME: path.join(homeDir, '.cache'),
      XDG_DATA_HOME: path.join(homeDir, '.local/share'),
      KIMI_CODE_MODEL_CATALOG_REFRESH_ON_START: '0',
      KIMI_CODE_MODEL_CATALOG_REFRESH_INTERVAL_MS: '0',
      NO_COLOR: '1',
      CI: '1',
    },
    detached: true,
    stdio: ['ignore', 'ignore', 'ignore'],
  });
  try {
    await waitServerReady(origin, child);
    const { tokenPath, token } = await readServerToken(homeDir);
    return { origin, port, child, homeDir, tmpRoot, tokenPath, token };
  } catch (err) {
    signalOwnGroup(child, 'SIGKILL');
    await waitForExit(child, 2000);
    fs.rmSync(tmpRoot, { recursive: true, force: true });
    throw err;
  }
}

async function stopIsolatedServer(srv) {
  let cleaned = true;
  if (srv.child && srv.child.exitCode === null) {
    await httpRequest(`${srv.origin}/api/v1/shutdown`, 'POST', {
      Authorization: `Bearer ${srv.token}`,
      Origin: srv.origin,
    }, 1500).catch(() => {});
    let exited = await waitForExit(srv.child, 2500);
    if (!exited) { signalOwnGroup(srv.child, 'SIGTERM'); exited = await waitForExit(srv.child, 3000); }
    if (!exited) { signalOwnGroup(srv.child, 'SIGKILL'); await waitForExit(srv.child, 2000); }
  }
  try { fs.unlinkSync(srv.tokenPath); } catch (_) {}
  const tokenRemoved = !fs.existsSync(srv.tokenPath);
  const portClosed = !(await isPortListening(srv.port));
  if (!tokenRemoved || !portClosed) cleaned = false;
  console.log(`[cleanup] 隔离引擎端口 ${srv.port} 已关闭=${portClosed}，server.token 已删除=${tokenRemoved}`);
  fs.rmSync(srv.tmpRoot, { recursive: true, force: true });
  return cleaned;
}

function runScript(scriptPath, extraEnv = {}) {
  return new Promise((resolve) => {
    const child = spawn(process.execPath, [scriptPath], {
      cwd: process.cwd(),
      stdio: 'inherit',
      env: Object.assign({}, process.env, {
        PLAYWRIGHT_CORE,
        CHROME_BIN,
        KIMI_BIN,
      }, extraEnv),
    });
    child.once('exit', (code, signal) => resolve(code === 0 ? 0 : (code || 1)));
    child.once('error', (err) => { console.error(`启动脚本失败：${err.message}`); resolve(1); });
  });
}

async function runKeyboard() {
  const externalBase = process.env.ENGINE_BASE;
  const externalToken = process.env.TOKEN_FILE;
  if ((externalBase && !externalToken) || (!externalBase && externalToken)) {
    console.error('ENGINE_BASE 与 TOKEN_FILE 必须同时提供；都不提供时 runner 会自动拉起隔离引擎。');
    return 2;
  }
  if (externalBase) {
    try {
      assertLoopbackBase(externalBase);
      if (!fs.existsSync(externalToken) || !fs.readFileSync(externalToken, 'utf8').trim()) {
        throw new Error(`TOKEN_FILE 不存在或为空：${externalToken}`);
      }
      const origin = new URL(externalBase).origin;
      if (await httpRequest(`${origin}/api/v1/healthz`, 'GET', {}, 3000) !== 200) {
        throw new Error(`外部隔离引擎 healthz 不可达：${origin}（请先启动隔离 kimi server，勿指向生产实例）`);
      }
    } catch (err) {
      console.error(`外部目标检查失败：${err.message}`);
      return 2;
    }
    console.log(`[keyboard] 使用调用方指定的隔离引擎 ${externalBase}`);
    return runScript(SCRIPTS.keyboard);
  }

  console.log('[keyboard] 未指定 ENGINE_BASE/TOKEN_FILE，自动拉起隔离临时 KCC 实例…');
  let srv = null;
  let code = 1;
  let cleanOk = false;
  try {
    srv = await startIsolatedServer();
    console.log(`[keyboard] 隔离 KCC 就绪：${srv.origin}（pid=${srv.child.pid}，独立临时 HOME）`);
    code = await runScript(SCRIPTS.keyboard, { ENGINE_BASE: srv.origin, TOKEN_FILE: srv.tokenPath });
  } catch (err) {
    console.error(`[keyboard] 失败：${err.message}`);
    code = 1;
  } finally {
    if (srv) cleanOk = await stopIsolatedServer(srv);
  }
  return code === 0 && cleanOk ? 0 : 1;
}

async function runDesktopSettings() {
  console.log('[desktop-settings] 由 desktop_settings_verify.cjs 自起隔离临时 KCC 实例运行…');
  return runScript(SCRIPTS['desktop-settings']);
}

async function preflight(target) {
  const checks = [];
  const record = (ok, name, detail) => { checks.push({ ok, name }); console.log(`[${ok ? 'OK' : 'FAIL'}] ${name}：${detail}`); };
  const warn = (msg) => console.log(`[WARN] ${msg}`);

  const major = Number(process.versions.node.split('.')[0]);
  record(major >= 20, 'node', `${process.version}（playwright-core ${EXPECTED_PLAYWRIGHT} 要求 >=20）`);

  let pwOk = false;
  try {
    const pwPkg = JSON.parse(fs.readFileSync(path.join(PLAYWRIGHT_CORE, 'package.json'), 'utf8'));
    const pw = require(PLAYWRIGHT_CORE);
    pwOk = Boolean(pw && pw.chromium && typeof pw.chromium.launch === 'function');
    record(pwOk && pwPkg.version === EXPECTED_PLAYWRIGHT, 'playwright-core',
      `路径 ${PLAYWRIGHT_CORE}，版本 ${pwPkg.version}（锁定版本 ${EXPECTED_PLAYWRIGHT}）${pwOk ? '' : '，chromium API 不可用'}`);
  } catch (err) {
    record(false, 'playwright-core', `加载失败（${err.message}）；请先在 ${HERE} 执行 npm ci`);
  }

  try {
    fs.accessSync(CHROME_BIN, fs.constants.X_OK);
    record(true, 'chrome', `${CHROME_BIN} 可执行`);
  } catch (err) {
    record(false, 'chrome', `${CHROME_BIN} 不存在或不可执行（可设 CHROME_BIN=/path/to/chrome）`);
  }

  const missingAssets = GUARD_ASSETS.filter((p) => !fs.existsSync(p));
  record(missingAssets.length === 0, 'guard-assets',
    missingAssets.length === 0 ? `${GUARD_ASSETS.length} 个上游护栏 JS 资产齐全` : `缺失：${missingAssets.join(', ')}`);

  const needKimi = target === 'desktop-settings' || target === 'all' ||
    target === 'preflight' || (!process.env.ENGINE_BASE && !process.env.TOKEN_FILE);
  if (needKimi) {
    try {
      const realKimi = resolveExecutable(KIMI_BIN);
      const { cmd, args } = kimiCommand(realKimi, ['--version']);
      const ver = execFileSync(cmd, args, { timeout: 15000, encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'] }).trim();
      record(true, 'kimi-cli', `${realKimi}（版本 ${ver}）`);
      if (ver !== BASELINE_KCC) warn(`当前 KCC 版本为 ${ver}，脚本已验证基线为 ${BASELINE_KCC}；若非基线版本请自行确认上游是否已修复。`);
    } catch (err) {
      record(false, 'kimi-cli', `不可用：${err.message}（desktop-settings 必须依赖可运行的 kimi server；可设 KIMI_BIN）`);
    }
  } else {
    try {
      assertLoopbackBase(process.env.ENGINE_BASE);
      if (!process.env.TOKEN_FILE || !fs.existsSync(process.env.TOKEN_FILE)) throw new Error('TOKEN_FILE 未设置或不存在');
      const ok = await httpRequest(`${process.env.ENGINE_BASE}/api/v1/healthz`, 'GET', {}, 3000) === 200;
      record(ok, 'external-keyboard-target', `${process.env.ENGINE_BASE} healthz ${ok ? '可达' : '不可达'}，token 文件存在`);
    } catch (err) {
      record(false, 'external-keyboard-target', err.message);
    }
  }

  const failed = checks.filter((c) => !c.ok).length;
  console.log(`\n预检结果：${checks.length - failed}/${checks.length} 项通过${failed ? '（未通过，不启动浏览器测试）' : '，可以运行验证脚本'}`);
  return failed === 0 ? 0 : 1;
}

async function main() {
  const args = process.argv.slice(2);
  if (args.includes('--help') || args.includes('-h')) { usage(); return 0; }
  const preflightMode = args.includes('--preflight');
  const positional = args.filter((a) => a !== '--preflight');
  const sub = positional[0] || (preflightMode ? 'preflight' : '');
  if (sub === 'preflight') return preflight('preflight');
  if (preflightMode) {
    if (!['all', 'desktop-settings', 'keyboard'].includes(sub)) {
      console.error(`未知预检目标：${sub}`);
      return 2;
    }
    return preflight(sub);
  }
  if (sub === 'desktop-settings') {
    const rc = await preflight('desktop-settings');
    return rc === 0 ? runDesktopSettings() : rc;
  }
  if (sub === 'keyboard') {
    const rc = await preflight('keyboard');
    return rc === 0 ? runKeyboard() : rc;
  }
  if (sub === 'all') {
    const rc = await preflight('all');
    if (rc !== 0) return rc;
    const d = await runDesktopSettings();
    const k = await runKeyboard();
    console.log(`\n汇总：desktop-settings=${d === 0 ? 'PASS' : 'FAIL'}，keyboard=${k === 0 ? 'PASS' : 'FAIL'}`);
    return d === 0 && k === 0 ? 0 : 1;
  }
  console.error(`未知命令：${sub || '(空)'}（可用：--preflight [all|desktop-settings|keyboard] | desktop-settings | keyboard | all）`);
  return 2;
}

module.exports = { startIsolatedServer, stopIsolatedServer };

if (require.main === module) main().then((code) => { process.exitCode = code; }).catch((err) => {
  console.error(err && err.stack ? err.stack : err);
  process.exitCode = 1;
});
