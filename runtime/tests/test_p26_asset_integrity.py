#!/usr/bin/env python3
"""Issue #36 P2-6 asset integrity / fetch-assets / doc filter / snapshot tests.

All tests run in isolated temp dirs and use a local mock HTTP server.
No network, no real Release download, no phone access, no runtime.pkg required.
"""
import gzip
import hashlib
import http.server
import json
import os
import pathlib
import re
import shutil
import signal
import subprocess
import sys
import tarfile
import tempfile
import threading
import time
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
VERIFY_SCRIPT = REPO_ROOT / "runtime" / "verify-assets.sh"
FETCH_SCRIPT = REPO_ROOT / "fetch-assets.sh"
EXTRACT_SCRIPT = REPO_ROOT / "runtime" / "extract-phone-runtime.sh"
SNAPSHOT_SCRIPT = REPO_ROOT / "runtime" / "generate-build-input-snapshot.py"


def sha256(b: bytes) -> str:
    return hashlib.sha256(b).hexdigest()


def gz_bytes(payload: bytes) -> bytes:
    return gzip.compress(payload, mtime=0)


ENGINE = gz_bytes(b"ENGINE")


class VerifyAssetsScriptTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        base = pathlib.Path(self.tmp.name)
        self.assets = base / "assets"
        self.assets.mkdir()
        self.manifest = base / "runtime.sha256"
        self.rt = gz_bytes(b"runtime content v1")
        self.kh = gz_bytes(b"kimihome content v1")
        (self.assets / "runtime.pkg").write_bytes(self.rt)
        (self.assets / "kimihome.pkg").write_bytes(self.kh)
        (self.assets / "engine.pkg").write_bytes(ENGINE)
        self.write_manifest()

    def write_manifest(self, rt_hash=None, kh_hash=None, extra=""):
        rt_hash = rt_hash or sha256(self.rt)
        kh_hash = kh_hash or sha256(self.kh)
        text = f"{rt_hash}  runtime.pkg\n{kh_hash}  kimihome.pkg\n{sha256(ENGINE)}  engine.pkg\n{extra}"
        self.manifest.write_text(text)
        (self.assets / "runtime.sha256").write_text(text)

    def run_verify(self):
        return subprocess.run(
            ["bash", str(VERIFY_SCRIPT), str(self.assets), str(self.manifest)],
            capture_output=True, text=True, timeout=30,
        )

    def test_valid_assets_pass(self):
        p = self.run_verify()
        self.assertEqual(p.returncode, 0, p.stderr)
        self.assertIn("runtime.pkg SHA-256 校验通过", p.stdout)
        self.assertIn("kimihome.pkg SHA-256 校验通过", p.stdout)

    def test_star_prefix_crlf_and_comments_pass(self):
        raw = ("# comment\r\n" + sha256(self.rt) + " *runtime.pkg\r\n" + sha256(self.kh).upper() + " *kimihome.pkg\r\n" + sha256(ENGINE) + " *engine.pkg\r\n").encode()
        self.manifest.write_bytes(raw)
        (self.assets / "runtime.sha256").write_bytes(raw)
        p = self.run_verify()
        self.assertEqual(p.returncode, 0, p.stderr)

    def test_missing_or_wrong_engine_fails(self):
        path = self.assets / "engine.pkg"
        path.unlink()
        self.assertNotEqual(self.run_verify().returncode, 0)
        path.write_bytes(gz_bytes(b"tampered"))
        self.assertNotEqual(self.run_verify().returncode, 0)

    def test_missing_runtime_pkg_fails_with_guidance(self):
        (self.assets / "runtime.pkg").unlink()
        p = self.run_verify()
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("runtime.pkg", p.stderr)
        self.assertIn("./fetch-assets.sh", p.stderr)
        self.assertIn("GITHUB_TOKEN", p.stderr)

    def test_missing_kimihome_pkg_fails(self):
        (self.assets / "kimihome.pkg").unlink()
        p = self.run_verify()
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("kimihome.pkg", p.stderr)

    def test_wrong_runtime_hash_fails_and_prints_expected_actual(self):
        (self.assets / "runtime.pkg").write_bytes(gz_bytes(b"tampered"))
        p = self.run_verify()
        self.assertNotEqual(p.returncode, 0)
        self.assertIn(sha256(self.rt), p.stderr)
        self.assertIn(sha256(gz_bytes(b"tampered")), p.stderr)

    def test_wrong_kimihome_hash_fails(self):
        (self.assets / "kimihome.pkg").write_bytes(b"corrupted not gzip")
        p = self.run_verify()
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("kimihome.pkg SHA-256", p.stderr)

    def test_manifest_missing_kimihome_entry_fails(self):
        self.manifest.write_text(f"{sha256(self.rt)}  runtime.pkg\n")
        (self.assets / "runtime.sha256").write_text(self.manifest.read_text())
        p = self.run_verify()
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("kimihome.pkg", p.stderr)

    def test_manifest_conflicting_entries_fail_closed(self):
        self.write_manifest(extra=f"{sha256(self.kh)}  kimihome.pkg\n")
        (self.manifest).write_text(
            f"{sha256(self.rt)}  runtime.pkg\n{sha256(self.kh)}  kimihome.pkg\n{'0'*64}  kimihome.pkg\n{sha256(ENGINE)}  engine.pkg\n"
        )
        p = self.run_verify()
        self.assertNotEqual(p.returncode, 0)

    def test_drifted_bundled_manifest_fails_closed(self):
        (self.assets / "runtime.sha256").write_text("0" * 64 + "  runtime.pkg\n")
        p = self.run_verify()
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("字节不一致", p.stderr)

    def test_missing_manifest_fails(self):
        self.manifest.unlink()
        p = self.run_verify()
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("缺少可信哈希清单", p.stderr)

    def test_allow_missing_only_passes_missing_but_rejects_wrong_hash(self):
        (self.assets / "runtime.pkg").unlink()
        (self.assets / "kimihome.pkg").unlink()
        p = subprocess.run(
            ["bash", str(VERIFY_SCRIPT), str(self.assets), str(self.manifest), "--allow-missing-only"],
            capture_output=True, text=True, timeout=30,
        )
        self.assertEqual(p.returncode, 0, p.stderr)
        self.assertIn("放行缺失", p.stderr)

        # 放一个存在但哈希错的包：--allow-missing-only 也必须硬拒
        (self.assets / "runtime.pkg").write_bytes(gz_bytes(b"wrong present runtime"))
        p2 = subprocess.run(
            ["bash", str(VERIFY_SCRIPT), str(self.assets), str(self.manifest), "--allow-missing-only"],
            capture_output=True, text=True, timeout=30,
        )
        self.assertNotEqual(p2.returncode, 0)
        self.assertIn("拒绝", p2.stderr)

    def test_repo_tracked_and_bundled_manifest_bytes_match_in_ci(self):
        repo_manifest = REPO_ROOT / "runtime" / "runtime.sha256"
        bundled = REPO_ROOT / "android" / "app" / "src" / "main" / "assets" / "runtime.sha256"
        self.assertEqual(repo_manifest.read_bytes(), bundled.read_bytes())


class MockReleaseServer:
    """Local HTTP server serving release JSON, pkg assets, sidecars, and SHA256SUMS."""

    def __init__(self):
        self.files = {}       # path -> (status, dict headers, bytes)
        self.hits = {}        # path -> count
        self.flaky429 = {}    # path -> remaining 429 responses
        outer = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                path = self.path.split("?", 1)[0]
                outer.hits[path] = outer.hits.get(path, 0) + 1
                if outer.flaky429.get(path, 0) > 0:
                    outer.flaky429[path] -= 1
                    body = b"too many requests"
                    self.send_response(429)
                    self.send_header("Retry-After", "1")
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                    return
                if path in outer.files:
                    status, headers, body = outer.files[path]
                    if status == "SLEEP":
                        time.sleep(float(headers["seconds"]))
                        self.send_response(200)
                        self.end_headers()
                        self.wfile.write(headers.get("body", b"x"))
                        return
                    self.send_response(status)
                    for k, v in headers.items():
                        self.send_header(k, v)
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                else:
                    self.send_response(404)
                    self.send_header("Content-Length", "2")
                    self.end_headers()
                    self.wfile.write(b"nf")

            def log_message(self, *args):
                pass

        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)

    @property
    def base(self):
        return f"http://127.0.0.1:{self.server.server_port}"

    def start(self):
        self.thread.start()

    def stop(self):
        self.server.shutdown()
        self.server.server_close()

    def configure_release(self, rt_bytes, kh_bytes, sidecar=True, sums=None, sums_name="SHA256SUMS",
                          rt_hash_override=None, kh_hash_override=None, include_rt=True, include_kh=True):
        version_tag = "v0.5.5-spdev.4"
        rt_name = f"runtime-{version_tag[1:]}.pkg"
        kh_name = f"kimihome-{version_tag[1:]}.pkg"
        rt_url = f"{self.base}/dl/{rt_name}"
        kh_url = f"{self.base}/dl/{kh_name}"
        engine = f"engine-{version_tag[1:]}.pkg"
        assets = [{"name": engine, "size": len(ENGINE), "browser_download_url": f"{self.base}/dl/{engine}"}]
        self.files[f"/dl/{engine}"] = (200, {}, ENGINE)
        self.files[f"/dl/{engine}.sha256"] = (200, {}, sha256(ENGINE).encode())
        if include_rt:
            assets.append({"name": rt_name, "size": len(rt_bytes), "browser_download_url": rt_url})
            self.files[f"/dl/{rt_name}"] = (200, {}, rt_bytes)
            if sidecar:
                rh = rt_hash_override or sha256(rt_bytes)
                self.files[f"/dl/{rt_name}.sha256"] = (200, {}, f"{rh}  {rt_name}\n".encode())
        if include_kh:
            assets.append({"name": kh_name, "size": len(kh_bytes), "browser_download_url": kh_url})
            self.files[f"/dl/{kh_name}"] = (200, {}, kh_bytes)
            if sidecar:
                kh = kh_hash_override or sha256(kh_bytes)
                self.files[f"/dl/{kh_name}.sha256"] = (200, {}, f"{kh}  {kh_name}\n".encode())
        if sums is not None:
            assets.append({"name": sums_name, "size": len(sums), "browser_download_url": f"{self.base}/dl/{sums_name}"})
            self.files[f"/dl/{sums_name}"] = (200, {}, sums.encode() if isinstance(sums, str) else sums)
        release = {"tag_name": version_tag, "assets": assets}
        self.files[f"/repos/yang12535/kimipocket/releases/tags/{version_tag}"] = (
            200, {"Content-Type": "application/json"}, json.dumps(release).encode()
        )


class FetchAssetsScriptTest(unittest.TestCase):
    def setUp(self):
        self.srv = MockReleaseServer()
        self.srv.start()
        self.addCleanup(self.srv.stop)
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.repo = pathlib.Path(self.tmp.name) / "repo"
        (self.repo / "android" / "app" / "src" / "main" / "assets").mkdir(parents=True)
        (self.repo / "runtime").mkdir()
        (self.repo / "android" / "app" / "src" / "main" / "java" / "com" / "kimbox").mkdir(parents=True)
        shutil.copy2(FETCH_SCRIPT, self.repo / "fetch-assets.sh")
        (self.repo / "android" / "app" / "build.gradle.kts").write_text('versionName = "0.5.5-spdev.4"\n')
        (self.repo / "android/app/src/main/java/com/kimbox/RuntimeInstaller.kt").write_text(
            "    private const val RUNTIME_VERSION = 10\n    private const val SEED_VERSION = 8\n"
        )
        self.assets = self.repo / "android" / "app" / "src" / "main" / "assets"
        self.manifest = self.repo / "runtime" / "runtime.sha256"
        self.bundled_manifest = self.assets / "runtime.sha256"

        # 可信清单锚定的包 vs 本地当前旧包（内容不同以便观察是否被替换）
        self.trusted_rt = gz_bytes(b"TRUSTED-RUNTIME-v10")
        self.trusted_kh = gz_bytes(b"TRUSTED-KIMIHOME-v8")
        self.old_rt = gz_bytes(b"LOCAL-OLD-RUNTIME")
        self.old_kh = gz_bytes(b"LOCAL-OLD-KIMIHOME")
        self.trusted_manifest_text = f"{sha256(self.trusted_rt)}  runtime.pkg\n{sha256(self.trusted_kh)}  kimihome.pkg\n{sha256(ENGINE)}  engine.pkg\n"
        self.reset_state(with_files=True, manifest_hashes=self.trusted_manifest_text)

    def reset_state(self, with_files=True, manifest_hashes=None, with_manifests=True):
        for p in list(self.assets.iterdir()):
            if p.name != "terminal" and (p.is_file() or p.is_symlink()):
                p.unlink()
        for mp in (self.manifest, self.bundled_manifest):
            if mp.exists():
                mp.unlink()
        if with_files:
            (self.assets / "engine.pkg").write_bytes(b"old engine")
            (self.assets / "runtime.pkg").write_bytes(self.old_rt)
            (self.assets / "kimihome.pkg").write_bytes(self.old_kh)
        if with_manifests:
            text = manifest_hashes if manifest_hashes is not None else self.trusted_manifest_text
            self.manifest.write_text(text)
            self.bundled_manifest.write_text(text)

    def snapshot_state(self):
        files = sorted(p.name for p in self.assets.iterdir() if p.name != "terminal")
        data = {name: (self.assets / name).read_bytes() for name in files}
        manifest_bytes = self.manifest.read_bytes() if self.manifest.exists() else None
        return files, data, manifest_bytes

    def assert_no_temp_artifacts(self):
        for folder in (self.assets, self.manifest.parent, self.repo):
            for p in folder.rglob("*"):
                if ".part" in p.name or ".bak" in p.name or p.name.startswith(".fetch-assets"):
                    self.fail(f"unexpected temp artifact left: {p}")

    def run_fetch(self, args=None, extra_env=None):
        env = dict(os.environ)
        env.pop("GITHUB_TOKEN", None)
        env["GITHUB_API_BASE_URL"] = self.srv.base
        if extra_env:
            env.update(extra_env)
        return subprocess.run(
            ["bash", str(self.repo / "fetch-assets.sh")] + (args or []),
            capture_output=True, text=True, timeout=60, env=env,
        )

    def test_01_default_fetch_matching_manifest_publishes_pkgs_and_never_touches_manifest(self):
        self.srv.configure_release(self.trusted_rt, self.trusted_kh)
        p = self.run_fetch(["0.5.5-spdev.4"])
        self.assertEqual(p.returncode, 0, p.stdout + p.stderr)
        self.assertEqual((self.assets / "runtime.pkg").read_bytes(), self.trusted_rt)
        self.assertEqual((self.assets / "kimihome.pkg").read_bytes(), self.trusted_kh)
        self.assertEqual(self.manifest.read_text(), self.trusted_manifest_text)
        self.assertEqual(self.bundled_manifest.read_text(), self.trusted_manifest_text)
        self.assertIn("默认模式不修改任何清单文件", p.stdout)
        self.assert_no_temp_artifacts()

    def test_engine_cannot_self_authorize_or_publish_partial_assets(self):
        self.srv.configure_release(self.trusted_rt, self.trusted_kh)
        before = self.snapshot_state()
        path = "/dl/engine-0.5.5-spdev.4.pkg"
        wrong = gz_bytes(b"substitute")
        self.srv.files[path] = (200, {}, wrong)
        self.srv.files[path + ".sha256"] = (200, {}, sha256(wrong).encode())
        p = self.run_fetch()
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("engine.pkg", p.stderr)
        self.assertEqual(before, self.snapshot_state())
        self.assert_no_temp_artifacts()

    def test_02_arbitrary_older_tag_cannot_self_authorize(self):
        old_rt = gz_bytes(b"OLD-RELEASE-0.5.1-runtime")
        old_kh = gz_bytes(b"OLD-RELEASE-0.5.1-kimihome")
        # 让 mock 服务器服务 v0.5.1 tag（自报 .sha256 完全自洽，但与本源码清单不配套）
        version_tag = "v0.5.1"
        rt_name = "runtime-0.5.1.pkg"
        kh_name = "kimihome-0.5.1.pkg"
        self.srv.files[f"/repos/yang12535/kimipocket/releases/tags/{version_tag}"] = (
            200, {"Content-Type": "application/json"}, json.dumps({
                "tag_name": version_tag,
                "assets": [
                    {"name": rt_name, "size": len(old_rt), "browser_download_url": f"{self.srv.base}/dl/{rt_name}"},
                    {"name": kh_name, "size": len(old_kh), "browser_download_url": f"{self.srv.base}/dl/{kh_name}"},
                ],
            }).encode(),
        )
        self.srv.files[f"/dl/{rt_name}"] = (200, {}, old_rt)
        self.srv.files[f"/dl/{kh_name}"] = (200, {}, old_kh)
        self.srv.files[f"/dl/{rt_name}.sha256"] = (200, {}, f"{sha256(old_rt)}  {rt_name}\n".encode())
        self.srv.files[f"/dl/{kh_name}.sha256"] = (200, {}, f"{sha256(old_kh)}  {kh_name}\n".encode())

        before = self.snapshot_state()
        p = self.run_fetch(["0.5.1"])
        self.assertNotEqual(p.returncode, 0, "older tag self-authorized and overwrote manifest!")
        self.assertIn("与已跟踪可信清单", p.stderr)
        self.assertIn("--update-manifest", p.stderr)
        self.assertEqual(self.snapshot_state(), before, "mismatched release must not modify pkgs or manifests")
        self.assert_no_temp_artifacts()

    def test_03_update_manifest_rejects_tag_not_matching_source_versionName(self):
        self.srv.configure_release(self.old_rt, self.old_kh)  # v0.5.5-spdev.4 assets would be different bytes
        before = self.snapshot_state()
        p = self.run_fetch(["--update-manifest", "0.5.1"])
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("versionName", p.stderr)
        self.assertEqual(self.snapshot_state(), before)
        self.assert_no_temp_artifacts()

    def test_04_explicit_update_manifest_matching_version_updates_both_manifests_with_reminder(self):
        new_rt = gz_bytes(b"NEW-RUNTIME-FOR-RELEASE")
        new_kh = gz_bytes(b"NEW-KIMIHOME-FOR-RELEASE")
        self.srv.configure_release(new_rt, new_kh)
        p = self.run_fetch(["--update-manifest"])
        self.assertEqual(p.returncode, 0, p.stdout + p.stderr)
        expected_m = f"{sha256(new_rt)}  runtime.pkg\n{sha256(new_kh)}  kimihome.pkg\n{sha256(ENGINE)}  engine.pkg\n"
        self.assertEqual(self.manifest.read_text(), expected_m)
        self.assertEqual(self.bundled_manifest.read_text(), expected_m)
        self.assertEqual((self.assets / "runtime.pkg").read_bytes(), new_rt)
        self.assertEqual((self.assets / "kimihome.pkg").read_bytes(), new_kh)
        self.assertIn("RUNTIME_VERSION", p.stdout)
        self.assert_no_temp_artifacts()

    def test_05_crlf_sums_conflicting_same_name_entries_rejected(self):
        # 用可信清单匹配的包作为内容，构造 CRLF SHA256SUMS 同名两行不同哈希（真实哈希排在字典序前面）
        rt_h = sha256(self.trusted_rt)
        kh_h = sha256(self.trusted_kh)
        conflict_rt = "f" * 64 if rt_h < "f" * 64 else "0" * 64
        rt_name = "runtime-0.5.5-spdev.4.pkg"
        kh_name = "kimihome-0.5.5-spdev.4.pkg"
        sums = (
            f"{rt_h}  {rt_name}\r\n"
            f"{conflict_rt}  {rt_name}\r\n"
            f"{kh_h}  {kh_name}\r\n"
        )
        self.srv.configure_release(self.trusted_rt, self.trusted_kh, sidecar=False, sums=sums)
        before = self.snapshot_state()
        p = self.run_fetch([])
        self.assertNotEqual(p.returncode, 0, p.stdout + p.stderr)
        self.assertIn("冲突", p.stderr)
        self.assertEqual(self.snapshot_state(), before)
        self.assert_no_temp_artifacts()

    def test_06_sums_only_star_prefix_and_crlf_clean_lines_pass(self):
        rt_name = "runtime-0.5.5-spdev.4.pkg"
        kh_name = "kimihome-0.5.5-spdev.4.pkg"
        sums = f"{sha256(self.trusted_rt)} *{rt_name}\r\n{sha256(self.trusted_kh)} *{kh_name}\r\n"
        self.srv.configure_release(self.trusted_rt, self.trusted_kh, sidecar=False, sums=sums)
        p = self.run_fetch([])
        self.assertEqual(p.returncode, 0, p.stdout + p.stderr)
        self.assertEqual((self.assets / "runtime.pkg").read_bytes(), self.trusted_rt)
        self.assert_no_temp_artifacts()

    def test_07_lead_scenarios_sidecar_conflict_and_corrupt_and_missing_and_nongzip(self):
        # sidecar 与 SHA256SUMS 冲突 -> 拒
        sums = f"{'0'*64}  runtime-0.5.5-spdev.4.pkg\n"
        self.srv.configure_release(self.trusted_rt, self.trusted_kh, sidecar=True, sums=sums)
        before = self.snapshot_state()
        p = self.run_fetch([])
        self.assertNotEqual(p.returncode, 0)
        self.assertEqual(self.snapshot_state(), before)

        # 损坏 sidecar (HTTP 200 非 hex) -> 拒，不回退到合法 SHA256SUMS
        good_sums = f"{sha256(self.trusted_rt)}  runtime-0.5.5-spdev.4.pkg\n{sha256(self.trusted_kh)}  kimihome-0.5.5-spdev.4.pkg\n"
        self.srv.files.clear()
        self.srv.configure_release(self.trusted_rt, self.trusted_kh, sidecar=True, sums=good_sums)
        self.srv.files["/dl/runtime-0.5.5-spdev.4.pkg.sha256"] = (200, {}, b"<html>error</html>\n")
        p2 = self.run_fetch([])
        self.assertNotEqual(p2.returncode, 0)
        self.assertIn("sidecar", p2.stderr)
        self.assertEqual(self.snapshot_state(), before)

        # 既无 sidecar 也无 SHA256SUMS -> 拒
        self.srv.files.clear()
        self.srv.configure_release(self.trusted_rt, self.trusted_kh, sidecar=False, sums=None)
        p3 = self.run_fetch([])
        self.assertNotEqual(p3.returncode, 0)
        self.assertIn("无哈希包", p3.stderr)
        self.assertEqual(self.snapshot_state(), before)

        # 非 gzip 内容（哈希匹配其自报值）-> 拒
        non_gz = b"plain not gzip runtime"
        self.srv.files.clear()
        self.srv.configure_release(non_gz, self.trusted_kh, sidecar=True)
        # 非 gzip 哈希也与可信清单不一致，但应先在魔数检查拦截
        p4 = self.run_fetch([])
        self.assertNotEqual(p4.returncode, 0)
        self.assertIn("非 gzip", p4.stderr)
        self.assertEqual(self.snapshot_state(), before)
        self.assert_no_temp_artifacts()

    def test_08_runtime_good_but_kimihome_untrusted_hash_no_partial_publish(self):
        # kimihome Release 自报哈希匹配它自己的坏内容，但与可信清单不一致 -> 两包都不发布
        rogue_kh = gz_bytes(b"rogue kimihome")
        self.srv.configure_release(self.trusted_rt, rogue_kh)
        before = self.snapshot_state()
        p = self.run_fetch([])
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("与已跟踪可信清单", p.stderr)
        self.assertEqual(self.snapshot_state(), before)
        self.assert_no_temp_artifacts()

    def _install_mv_wrapper(self):
        bindir = pathlib.Path(self.tmp.name) / "mockbin"
        bindir.mkdir(exist_ok=True)
        wrapper = bindir / "mv"
        wrapper.write_text(
            "#!/usr/bin/env bash\n"
            "set -euo pipefail\n"
            'cnt_file="$MOCK_MV_DIR/count"\n'
            'n=$(( $(cat "$cnt_file" 2>/dev/null || echo 0) + 1 ))\n'
            'echo "$n" > "$cnt_file"\n'
            'mode="${MOCK_MV_MODE:-}"\n'
            'if [ -n "$mode" ]; then\n'
            '  case "$mode" in\n'
            '    fail_once_at:*) [ "$n" = "${mode#fail_once_at:}" ] && { echo "injected mv failure at call $n" >&2; exit 1; } ;;\n'
            '    fail_all_dest:*)\n'
            '      want="${mode#fail_all_dest:}"\n'
            '      if [ "${@: -1}" = "$want" ]; then echo "injected persistent mv failure to $want" >&2; exit 1; fi ;;\n'
            "  esac\n"
            "fi\n"
            'exec /bin/mv "$@"\n'
        )
        wrapper.chmod(0o755)
        return bindir

    def test_09_injected_mv_failure_at_every_publication_stage_default_mode(self):
        bindir = self._install_mv_wrapper()
        self.srv.configure_release(self.trusted_rt, self.trusted_kh)
        for with_files, max_calls in ((True, 6), (False, 3)):
            for fail_at in range(1, max_calls + 1):
                self.reset_state(with_files=with_files)
                before = self.snapshot_state()
                mv_dir = pathlib.Path(self.tmp.name) / f"mv-def-{with_files}-{fail_at}"
                mv_dir.mkdir()
                env = {
                    "PATH": str(bindir) + ":" + os.environ["PATH"],
                    "MOCK_MV_DIR": str(mv_dir),
                    "MOCK_MV_MODE": f"fail_once_at:{fail_at}",
                }
                p = self.run_fetch([], extra_env=env)
                self.assertNotEqual(p.returncode, 0, f"mv failure at {fail_at} unexpectedly succeeded")
                after = self.snapshot_state()
                if with_files:
                    self.assertEqual(after, before, f"rollback mismatch with pre-existing at mv call {fail_at}: {after[0]}")
                else:
                    self.assertNotIn("engine.pkg", after[1])
                    self.assertNotIn("runtime.pkg", after[1], f"leftover new runtime.pkg after failed publish {fail_at}")
                    self.assertNotIn("kimihome.pkg", after[1], f"leftover new kimihome.pkg after failed publish {fail_at}")
                    self.assertEqual(after[2], before[2])
                self.assert_no_temp_artifacts()

    def test_10_injected_mv_failure_at_every_publication_stage_update_mode(self):
        bindir = self._install_mv_wrapper()
        self.srv.configure_release(self.trusted_rt, self.trusted_kh)
        for with_files, with_manifests, max_calls in ((True, True, 10), (False, False, 5), (False, True, 7)):
            for fail_at in range(1, max_calls + 1):
                self.reset_state(with_files=with_files, with_manifests=with_manifests)
                # with_manifests=False 时 --update-manifest 不要求预先有清单
                before = self.snapshot_state()
                mv_dir = pathlib.Path(self.tmp.name) / f"mv-upd-{with_files}-{with_manifests}-{fail_at}"
                mv_dir.mkdir()
                env = {
                    "PATH": str(bindir) + ":" + os.environ["PATH"],
                    "MOCK_MV_DIR": str(mv_dir),
                    "MOCK_MV_MODE": f"fail_once_at:{fail_at}",
                }
                p = self.run_fetch(["--update-manifest"], extra_env=env)
                self.assertNotEqual(p.returncode, 0, f"mv failure at {fail_at} unexpectedly succeeded ({with_files},{with_manifests})")
                after = self.snapshot_state()
                self.assertEqual(after, before, f"update-mode rollback mismatch at mv call {fail_at} ({with_files},{with_manifests}): files {after[0]}")
                self.assert_no_temp_artifacts()

    def test_11_failed_restore_preserves_bak_backup_for_manual_recovery(self):
        bindir = self._install_mv_wrapper()
        self.srv.configure_release(self.trusted_rt, self.trusted_kh)
        self.reset_state(with_files=True)
        kh_target = self.assets / "kimihome.pkg"
        # 所有以 kimihome.pkg 为目标的 mv 都失败：包括发布时的 part->target 和回滚时的 bak->target
        mv_dir = pathlib.Path(self.tmp.name) / "mv-restore-fail"
        mv_dir.mkdir()
        env = {
            "PATH": str(bindir) + ":" + os.environ["PATH"],
            "MOCK_MV_DIR": str(mv_dir),
            "MOCK_MV_MODE": f"fail_all_dest:{kh_target}",
        }
        p = self.run_fetch(["--update-manifest"], extra_env=env)
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("备份已保留", p.stderr)
        baks = list(self.assets.glob(".kimihome.pkg.bak.*"))
        self.assertEqual(len(baks), 1, f"expected preserved .bak backup, found {list(self.assets.iterdir())}")
        self.assertEqual(baks[0].read_bytes(), self.old_kh, ".bak content must be the original file")
        # 其它已发布目标应已回滚到旧字节
        self.assertEqual((self.assets / "runtime.pkg").read_bytes(), self.old_rt)
        self.assertEqual(self.manifest.read_text(), self.trusted_manifest_text)

    def test_12_api_rate_limit_403_and_transient_429_and_sigterm_cleanup(self):
        api_path = "/repos/yang12535/kimipocket/releases/tags/v0.5.5-spdev.4"
        # 403 rate limit: 1 hit fail fast, GITHUB_TOKEN hint
        self.srv.files[api_path] = (403, {"X-RateLimit-Remaining": "0"}, b"rate limit")
        before = self.snapshot_state()
        p = self.run_fetch([])
        self.assertNotEqual(p.returncode, 0)
        self.assertIn("GITHUB_TOKEN", p.stderr)
        self.assertIn("X-RateLimit-Remaining=0", p.stderr)
        self.assertEqual(self.srv.hits.get(api_path, 0), 1)
        self.assertEqual(self.snapshot_state(), before)

        # 429 transient retry recovery
        self.srv.files.clear()
        self.srv.hits.clear()
        self.srv.flaky429.clear()
        self.srv.configure_release(self.trusted_rt, self.trusted_kh)
        self.srv.flaky429[api_path] = 1
        p2 = self.run_fetch([])
        self.assertEqual(p2.returncode, 0, p2.stdout + p2.stderr)
        self.assertEqual(self.srv.hits.get(api_path, 0), 2)

        # SIGTERM cleanup while kimihome delayed
        self.srv.files["/dl/kimihome-0.5.5-spdev.4.pkg"] = ("SLEEP", {"seconds": 3.0, "body": self.trusted_kh}, b"")
        self.reset_state(with_files=True)
        before_sig = self.snapshot_state()
        env = dict(os.environ)
        env.pop("GITHUB_TOKEN", None)
        env["GITHUB_API_BASE_URL"] = self.srv.base
        kh_dl_path = "/dl/kimihome-0.5.5-spdev.4.pkg"
        kh_hits_before = self.srv.hits.get(kh_dl_path, 0)
        proc = subprocess.Popen(
            ["bash", str(self.repo / "fetch-assets.sh"), "0.5.5-spdev.4"],
            cwd=str(self.repo), env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
        deadline = time.time() + 10
        while time.time() < deadline and self.srv.hits.get(kh_dl_path, 0) < kh_hits_before + 1:
            time.sleep(0.05)
        self.assertGreaterEqual(self.srv.hits.get(kh_dl_path, 0), kh_hits_before + 1)
        proc.send_signal(signal.SIGTERM)
        proc.communicate(timeout=15)
        self.assertEqual(proc.returncode, 143)
        self.assertEqual(self.snapshot_state(), before_sig)
        self.assert_no_temp_artifacts()


class ExtractDocFilterTest(unittest.TestCase):
    def test_filter_preserves_licenses_and_drops_bulky_docs(self):
        script_text = EXTRACT_SCRIPT.read_text()
        m = re.search(r"# BEGIN RUNTIME-DOC-FILTER\n(.*?)# END RUNTIME-DOC-FILTER", script_text, re.S)
        self.assertIsNotNone(m, "filter markers missing")
        block = m.group(1)
        pfx = "/data/data/com.termux/files/usr"
        inputs = [
            f"{pfx}/share/doc/pkg/copyright",
            f"{pfx}/share/doc/pkg/copyright.1",
            f"{pfx}/share/doc/pkg2/copyright.2",
            f"{pfx}/share/doc/pkg/LICENSE",
            f"{pfx}/share/doc/pkg/LICENSE.txt",
            f"{pfx}/share/doc/pkg/LICENSE-MIT",
            f"{pfx}/share/doc/pkg/LICENCE",
            f"{pfx}/share/doc/pkg/COPYING",
            f"{pfx}/share/doc/pkg/COPYING.LIB",
            f"{pfx}/share/doc/pkg/NOTICE",
            f"{pfx}/share/doc/pkg/notice",
            f"{pfx}/share/doc/pkg/LICENSES/Apache-2.0.txt",
            f"{pfx}/share/doc/pkg/licenses/mit.txt",
            f"{pfx}/share/doc/termux-licenses/copyright",
            f"{pfx}/share/doc/pkg/libunistring_17.html",
            f"{pfx}/share/doc/pkg/changelog",
            f"{pfx}/share/doc/pkg/changelog.Debian.gz",
            f"{pfx}/share/doc/pkg/README",
            f"{pfx}/share/doc/pkg/examples/demo.c",
            f"{pfx}/share/man/man1/bash.1.gz",
            f"{pfx}/share/info/bash.info.gz",
            f"{pfx}/var/lib/dpkg/status",
            f"{pfx}/share/LICENSES/MIT.txt",
            f"{pfx}/bin/bash",
            f"{pfx}/lib/node_modules/@moonshot-ai/kimi-code/package.json",
        ]
        with tempfile.TemporaryDirectory() as d:
            list_file = pathlib.Path(d) / "rtfiles.txt"
            list_file.write_text("\n".join(inputs) + "\n")
            harness = f'LIST="{list_file}"\n{block}\ncat "$LIST.f"\n'
            p = subprocess.run(["bash", "-e", "-c", harness], capture_output=True, text=True, timeout=20)
            self.assertEqual(p.returncode, 0, p.stderr)
            kept = set(p.stdout.splitlines())

        expected_kept = {
            f"{pfx}/share/doc/pkg/copyright",
            f"{pfx}/share/doc/pkg/copyright.1",
            f"{pfx}/share/doc/pkg2/copyright.2",
            f"{pfx}/share/doc/pkg/LICENSE",
            f"{pfx}/share/doc/pkg/LICENSE.txt",
            f"{pfx}/share/doc/pkg/LICENSE-MIT",
            f"{pfx}/share/doc/pkg/LICENCE",
            f"{pfx}/share/doc/pkg/COPYING",
            f"{pfx}/share/doc/pkg/COPYING.LIB",
            f"{pfx}/share/doc/pkg/NOTICE",
            f"{pfx}/share/doc/pkg/notice",
            f"{pfx}/share/doc/pkg/LICENSES/Apache-2.0.txt",
            f"{pfx}/share/doc/pkg/licenses/mit.txt",
            f"{pfx}/share/doc/termux-licenses/copyright",
            f"{pfx}/share/LICENSES/MIT.txt",
            f"{pfx}/bin/bash",
            f"{pfx}/lib/node_modules/@moonshot-ai/kimi-code/package.json",
        }
        self.assertEqual(kept, expected_kept)


class SnapshotGeneratorTest(unittest.TestCase):
    def make_fixture(self, base: pathlib.Path):
        pkg = base / "runtime.pkg"
        status = (
            "Package: alpha\nVersion: 1.2-3\nArchitecture: aarch64\nStatus: install ok installed\n\n"
            "Package: beta\nVersion: 4.5-6\nArchitecture: all\nStatus: install ok installed\n\n"
            "Package: removed\nVersion: 0.1\nArchitecture: all\nStatus: deinstall ok config-files\n"
        )
        sources = "deb https://example.invalid/termux stable main\n"
        files = {
            "usr/var/lib/dpkg/status": status.encode(),
            "usr/etc/apt/sources.list": sources.encode(),
            "usr/lib/node_modules/@moonshot-ai/kimi-code/package.json": b'{"name":"@moonshot-ai/kimi-code","version":"2.11.0","license":"MIT"}',
            "usr/lib/node_modules/@moonshot-ai/kimi-code/dist/main.mjs": b"// bundle",
            "usr/lib/node_modules/@moonshot-ai/kimi-code/lib/helper/package.json": b'{"name":"nested","version":"9.9.9"}',
            "usr/lib/node_modules/npm/package.json": b'{"name":"npm","version":"11.16.0","license":"Artistic-2.0"}',
            "usr/lib/node_modules/npm/node_modules/semver/package.json": b'{"name":"semver","version":"7.0.0"}',
        }
        import io
        with tarfile.open(pkg, "w:gz") as tf:
            for name, data in files.items():
                info = tarfile.TarInfo(name)
                info.size = len(data)
                tf.addfile(info, io.BytesIO(data))
        tarball = base / "kimi-code-2.11.0.tgz"
        with tarfile.open(tarball, "w:gz") as tf:
            data = b'{"name":"@moonshot-ai/kimi-code","version":"2.11.0"}'
            info = tarfile.TarInfo("package/package.json")
            info.size = len(data)
            tf.addfile(info, io.BytesIO(data))
        return pkg, tarball

    def test_snapshot_fail_safe_and_check_modes(self):
        with tempfile.TemporaryDirectory() as d:
            base = pathlib.Path(d)
            pkg, tarball = self.make_fixture(base)
            out = base / "snapshot.json"
            base_cmd = [sys.executable, "-B", str(SNAPSHOT_SCRIPT), "--runtime-pkg", str(pkg), "--output", str(out)]

            # 1) 未传 tarball 且无既有快照 -> 失败且不创建输出文件（绝不写 null）
            p0 = subprocess.run(base_cmd, capture_output=True, text=True, timeout=30)
            self.assertNotEqual(p0.returncode, 0)
            self.assertFalse(out.exists(), "must not write snapshot without verified tarball info")
            self.assertIn("kimi_code_tarball", p0.stderr)

            # 2) 显式传入不存在 tarball 路径 -> 失败且不创建输出
            p_missing = subprocess.run(base_cmd + ["--kimi-npm-tarball", str(base / "nope.tgz")], capture_output=True, text=True, timeout=30)
            self.assertNotEqual(p_missing.returncode, 0)
            self.assertFalse(out.exists())

            # 3) 传入真 tarball -> 写入有效快照（含实测 sha256）
            p1 = subprocess.run(base_cmd + ["--kimi-npm-tarball", str(tarball)], capture_output=True, text=True, timeout=30)
            self.assertEqual(p1.returncode, 0, p1.stderr)
            first = out.read_text()
            snap = json.loads(first)
            self.assertEqual(snap["apt"]["installed_package_count"], 2)
            self.assertEqual([p["name"] for p in snap["apt"]["installed_packages"]], ["alpha", "beta"])
            self.assertFalse(snap["apt"]["mirror_snapshot_locked"])
            self.assertEqual(snap["npm"]["installed_package_root_count"], 3)
            self.assertEqual(snap["npm"]["kimi_code_tarball"]["sha256"], sha256(tarball.read_bytes()))

            # 4) 之后默认不带 tarball 运行：安全沿用已有有效哈希，字节不丢且幂等
            p2 = subprocess.run(base_cmd, capture_output=True, text=True, timeout=30)
            self.assertEqual(p2.returncode, 0, p2.stderr)
            self.assertEqual(out.read_text(), first, "default write must preserve verified tarball block without null")

            # 5) --check 不带 tarball 也能通过（无需下载/重新提供 tarball）
            chk = subprocess.run(base_cmd + ["--check"], capture_output=True, text=True, timeout=30)
            self.assertEqual(chk.returncode, 0, chk.stderr)

            # 6) --check 在 runtime.pkg 不存在时核对内部一致性也通过
            chk_nort = subprocess.run(base_cmd + ["--check", "--runtime-pkg", str(base / "missing.pkg")], capture_output=True, text=True, timeout=30)
            self.assertEqual(chk_nort.returncode, 0, chk_nort.stderr)

            # 7) 既有快照被篡改/字段变 null 时：默认写安全失败且不破坏原文件，内部 --check 也报错
            corrupted = dict(snap)
            corrupted["npm"] = dict(snap["npm"], kimi_code_tarball=None)
            out.write_text(json.dumps(corrupted, ensure_ascii=False, indent=2) + "\n")
            before_bad = out.read_text()
            p_bad = subprocess.run(base_cmd, capture_output=True, text=True, timeout=30)
            self.assertNotEqual(p_bad.returncode, 0)
            self.assertEqual(out.read_text(), before_bad, "failed generation must never overwrite existing snapshot")
            chk_bad = subprocess.run(base_cmd + ["--check", "--runtime-pkg", str(base / "missing.pkg")], capture_output=True, text=True, timeout=30)
            self.assertNotEqual(chk_bad.returncode, 0)

            # 8) --check 检测普通字段篡改
            out.write_text(first.replace('"alpha"', '"gamma"', 1))
            chk_tamper = subprocess.run(base_cmd + ["--check"], capture_output=True, text=True, timeout=30)
            self.assertNotEqual(chk_tamper.returncode, 0)

            # 9) tarball 版本与运行时内安装版本不一致 -> 拒绝
            bad_tar = base / "bad.tgz"
            import io
            with tarfile.open(bad_tar, "w:gz") as tf:
                data = b'{"name":"@moonshot-ai/kimi-code","version":"9.9.9"}'
                info = tarfile.TarInfo("package/package.json")
                info.size = len(data)
                tf.addfile(info, io.BytesIO(data))
            p_v = subprocess.run(base_cmd + ["--kimi-npm-tarball", str(bad_tar)], capture_output=True, text=True, timeout=30)
            self.assertNotEqual(p_v.returncode, 0)


if __name__ == "__main__":
    unittest.main(verbosity=2)
