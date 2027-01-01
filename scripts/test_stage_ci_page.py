#!/usr/bin/env python3
"""Offline unit tests for scripts/stage-ci-page.py (network calls blocked by default)."""
import contextlib
import hashlib
import importlib.util
import io
import json
from pathlib import Path
import re
import subprocess
import tempfile
import unittest
from unittest import mock
import zipfile

SPEC = importlib.util.spec_from_file_location("stage_ci_page", Path(__file__).with_name("stage-ci-page.py"))
st = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(st)

SHA1 = "1" * 40
SHA2 = "2" * 40
SHA3 = "3" * 40
SHA4 = "4" * 40
HASH_A = "a" * 64
HASH_B = "b" * 64


class OfflineTestCase(unittest.TestCase):
    """Block network wrappers unless a test explicitly mocks them."""

    BLOCKED = ("fetch_http_status", "curl_text", "curl_download", "gh_json", "load_merged_pr_index")

    def setUp(self):
        super().setUp()
        for name in self.BLOCKED:
            patcher = mock.patch.object(st, name, side_effect=AssertionError(f"unexpected network helper {name}"))
            patcher.start()
            self.addCleanup(patcher.stop)
        st._pr_cache.clear()


def make_entry(**kw):
    base = {
        "run_id": 1003,
        "run_number": 3,
        "run_attempt": 1,
        "sha": SHA3,
        "version": "0.6.0+ci.3",
        "created_at": "2027-01-01T13:35:00Z",
        "description": "",
        "size_bytes": 93400000,
        "sha256": HASH_A,
        "apk_hosted": True,
        "prev_run_id": 1002,
        "base_sha": SHA2,
        "base_label": "CI #2",
        "total_commits": 2,
        "merge_commits": 1,
        "same_as_prev": False,
        "compare_error": False,
        "prs": [{"number": 43, "title": "修复草稿弹窗", "body": "关联 #37。\n\n- 修复草稿弹窗"}],
        "commits": [{"sha": SHA1, "message": "新增草稿守卫\n\nRefs #37"}],
    }
    base.update(kw)
    return base


def make_run(run_id, number, attempt=1, sha=SHA1, **extra):
    r = {
        "id": run_id,
        "run_number": number,
        "run_attempt": attempt,
        "head_branch": "dev",
        "event": "workflow_dispatch",
        "status": "completed",
        "conclusion": "success",
        "head_sha": sha,
        "created_at": "2027-01-01T00:00:00Z",
    }
    r.update(extra)
    return r


def block_between(text, start_tag, end_tag):
    s = text.index(start_tag)
    e = text.index(end_tag, s)
    return text[s:e]


def write_fake_apk(tmp_root, name, payload):
    p = Path(tmp_root) / name
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_bytes(payload)
    return p


def meta_for(run, payload_size=900, desc="", prefix="0.6.0", sha=HASH_A):
    return {
        "version": f"{prefix}+ci.{run['run_number']}",
        "sha256": sha,
        "size_bytes": payload_size,
        "description": desc,
    }


def fake_cmp_result(prev_run=None):
    return {
        "prev_run_id": prev_run["id"] if prev_run else None,
        "base_sha": prev_run["head_sha"] if prev_run else SHA4,
        "base_label": f"CI #{prev_run['run_number']}" if prev_run else "master",
        "total_commits": 0,
        "merge_commits": 0,
        "same_as_prev": False,
        "compare_error": False,
        "prs": [],
        "commits": [],
    }


class CleanAndCacheTests(OfflineTestCase):
    def test_clean_text_strips_controls_keeps_cjk_and_newlines(self):
        raw = "  修复弹窗\x00\x07\x1b\u009b\n第二行\t缩进\r\nemoji 🎉  "
        self.assertEqual(st.clean_text(raw, 2000), "修复弹窗\n第二行\t缩进\nemoji 🎉")
        self.assertEqual(st.clean_text("abcdef", 3), "abc")
        self.assertEqual(st.clean_text(None, 10), "")
        self.assertEqual(st.clean_text(123, 10), "")

    def test_sanitize_cached_entry_rejects_traversal_and_unknown_version(self):
        self.assertIsNone(st.sanitize_cached_entry({"run_id": "x", "run_number": 3, "sha": SHA3}))
        self.assertIsNone(st.sanitize_cached_entry({"run_id": 10, "run_number": 3, "run_attempt": 1, "sha": "../../etc"}))

        dirty = {
            "run_id": 1001, "run_number": 1, "run_attempt": 1, "sha": SHA1,
            "version": "garbage-version", "sha256": HASH_A, "apk_hosted": True,
            "apk_path": "../../evil", "prev_run_id": None, "base_sha": SHA1, "base_label": "master",
            "prs": [{"number": "12", "title": "t\x00", "body": "b", "url": "javascript:alert(1)"}],
            "commits": [{"sha": SHA1, "message": "m"}, {"sha": "bad", "message": "x"}],
        }
        clean = st.sanitize_cached_entry(dirty)
        self.assertIsNotNone(clean)
        self.assertNotIn("apk_path", clean)
        self.assertEqual(clean["version"], "")
        self.assertEqual(st.display_version(clean), "CI #1")
        self.assertEqual(clean["prs"], [{"number": 12, "title": "t", "body": "b"}])
        self.assertEqual(len(clean["commits"]), 1)


class RenderTests(OfflineTestCase):
    def test_with_description_folds_raw_records(self):
        e = make_entry(description="这版专门验证草稿弹窗修复\n请装完连按两次返回试试")
        summary_html = st.render_history_item(e, True)
        self.assertIn('<details class="ci-raw">', summary_html)
        self.assertNotIn('<details class="ci-raw" open>', summary_html)
        fold = block_between(summary_html, '<details class="ci-raw">', "</details>")
        self.assertIn("关联 #37。", fold)
        self.assertIn("新增草稿守卫\n\nRefs #37", fold)
        outside_fold = summary_html.replace(fold, "")
        self.assertIn("这版专门验证草稿弹窗修复\n请装完连按两次返回试试", outside_fold)

    def test_without_description_renders_raw_directly_without_inner_fold(self):
        e = make_entry(description="")
        html_out = st.render_update_block(e)
        self.assertNotIn("<details", html_out)
        self.assertIn("未填写构建说明", html_out)
        self.assertIn("关联 #37。\n\n- 修复草稿弹窗", html_out)
        self.assertIn("新增草稿守卫\n\nRefs #37", html_out)
        self.assertIn('href="https://github.com/yang12535/kimipocket/pull/43"', html_out)
        self.assertIn(f'href="{st.URL}/commit/{SHA1}"', html_out)

    def test_xss_payloads_escaped_and_structure_intact(self):
        xss_desc = '正常前缀</div><script>alert("desc")</script><img src=x onerror=alert(1)>'
        xss_pr = '标题</summary><svg onload=alert(2)>"'
        xss_body = '正文</blockquote><script src="https://evil.example/x.js"></script>'
        xss_msg = '提交<script>alert(4)</script>\n第二行`code`'
        entries = [
            make_entry(description=xss_desc, prs=[{"number": 9, "title": xss_pr, "body": xss_body}],
                       commits=[{"sha": SHA1, "message": xss_msg}]),
            make_entry(run_id=1002, run_number=2, sha=SHA2, version="0.6.0+ci.2", description="",
                       apk_hosted=False, sha256="", size_bytes=0, prs=[{"number": 8, "title": xss_pr, "body": xss_body}]),
            make_entry(run_id=1001, run_number=1, sha=SHA1, version="0.6.0+ci.1", description="",
                       apk_hosted=True, sha256=HASH_B, size_bytes=93400000, base_sha=SHA4),
        ]
        with tempfile.TemporaryDirectory() as tmp:
            site = Path(tmp) / "ci"
            site.mkdir()
            (site / "index.html").write_text(Path("site/ci/index.html").read_text(encoding="utf-8"), encoding="utf-8")
            with mock.patch.object(st, "SITE", site):
                st.render(entries)
                st.write_history_json(entries)
            out = (site / "index.html").read_text(encoding="utf-8")

        self.assertNotIn("<script>alert", out)
        self.assertNotIn('src="https://evil.example', out)
        self.assertNotIn("<img src=x", out)
        self.assertNotIn("<svg onload", out)
        self.assertNotIn("javascript:", out)
        self.assertIn("&lt;script&gt;alert", out)
        self.assertEqual(len(re.findall(r"<summary\b", out)), out.count("</summary>"))
        for href in re.findall(r'href="([^"]+)"', out):
            self.assertTrue(
                href.startswith(("./", "../", "#")) or href.startswith(f"https://github.com/{st.REPO}/"),
                f"unexpected href: {href}",
            )
        self.assertNotIn("./builds/1002/kimipocket.apk", out)
        self.assertIn("./builds/1001/kimipocket.apk", out)
        self.assertIn("官网未留存此版本的安装包", out)

    def test_build_html_canonical_url_preserved(self):
        out = st.render_build_html([make_entry(description="验证中转站")])
        self.assertIn('href="./kimipocket.apk?v=' + HASH_A[:16] + '"', out)
        self.assertIn('download="kimipocket-0.6.0+ci.3.apk"', out)
        self.assertIn("验证中转站", out)

    def test_zero_commit_range_and_unknown_version_rendering(self):
        e = make_entry(total_commits=0, commits=[], prs=[], merge_commits=0, same_as_prev=True, version="")
        self.assertIn("没有新的提交差异", st.render_update_block(e))
        self.assertIn("CI #3", st.render_history_item(e, False))


class ArtifactMetadataTests(OfflineTestCase):
    def _zip_bytes(self, info_obj=None, bad_sum=False):
        apk_name = "kimipocket-0.6.0+ci.5.apk"
        apk_bytes = b"fake-apk-payload"
        sha = hashlib.sha256(apk_bytes).hexdigest()
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as z:
            z.writestr(apk_name, apk_bytes)
            z.writestr("SHA256SUMS", f"{'0' * 64 if bad_sum else sha}  {apk_name}\n")
            if info_obj is not None:
                z.writestr("build-info.json", json.dumps(info_obj, ensure_ascii=False).encode("utf-8"))
        return buf.getvalue()

    def _run_extract(self, zip_bytes):
        run = {"id": 999, "run_number": 5, "run_attempt": 1, "head_sha": SHA3}

        def fake_run(cmd, **kwargs):
            if cmd[:2] == ["gh", "api"]:
                kwargs["stdout"].write(zip_bytes)
                return subprocess.CompletedProcess(cmd, 0)
            raise AssertionError(f"unexpected subprocess: {cmd}")

        with tempfile.TemporaryDirectory() as tmp, mock.patch.object(st.subprocess, "run", side_effect=fake_run):
            apk = Path(tmp) / "out.apk"
            return st.extract_artifact(run, {"id": 42}, apk)

    def test_valid_build_info_extracted_and_checksum_checked(self):
        info = {"schema": 1, "run_id": 999, "run_number": 5, "sha": SHA3, "description": "测试说明"}
        self.assertEqual(self._run_extract(self._zip_bytes(info))["description"], "测试说明")

    def test_mismatched_build_info_rejected(self):
        for bad_info in (
            {"run_id": 999, "run_number": 4, "sha": SHA3, "description": "x"},
            {"run_id": 999, "run_number": 5, "sha": SHA1, "description": "x"},
            {"run_id": 888, "run_number": 5, "sha": SHA3, "description": "x"},
        ):
            with self.assertRaises(ValueError):
                self._run_extract(self._zip_bytes(bad_info))

    def test_bad_sha256sum_rejected_and_legacy_zip_without_info_ok(self):
        with self.assertRaises(ValueError):
            self._run_extract(self._zip_bytes(None, bad_sum=True))
        self.assertIsNone(self._run_extract(self._zip_bytes(None)))


class PipelineTests(OfflineTestCase):
    def test_select_runs_filters_and_dedups(self):
        runs = [
            make_run(104, 4, conclusion="failure"),
            make_run(1032, 3, attempt=2, sha=SHA3),
            make_run(1031, 3, attempt=1, sha=SHA2),
            make_run(102, 2, sha=SHA2, event="push"),
            make_run(101, 1, sha=SHA1, head_branch="master"),
            make_run(99, 0, sha="bad-sha"),
            make_run(105, 5, sha=SHA4, status="in_progress"),
        ]
        with mock.patch.object(st, "actions_api", return_value={"workflow_runs": runs}):
            selected = st.select_runs()
        self.assertEqual([(r["run_number"], r["run_attempt"]) for r in selected], [(3, 2)])

    def test_hosting_budget_and_cache_hit_behavior(self):
        runs = [make_run(100 + n, n) for n in (5, 4, 3, 2, 1)]
        for i, r in enumerate(runs):
            r["head_sha"] = f"{i + 1:040x}"

        def fake_latest(run, tmp_root, cached):
            p = write_fake_apk(tmp_root, f"l-{run['run_number']}.apk", b"0" * 1000)
            return meta_for(run, 1000, sha=HASH_A), p

        def fake_old(run, tmp_root, cached, allow_host=True, fallback_desc=''):
            p = write_fake_apk(tmp_root, f"o-{run['run_number']}.apk", b"1" * 1000)
            return meta_for(run, 1000, desc=f"说明 {run['run_number']}", sha=HASH_B), p

        def fake_changes(run, prev_run):
            res = fake_cmp_result(prev_run)
            res.update(total_commits=1, commits=[{"sha": run["head_sha"], "message": f"commit {run['id']}"}])
            return res

        with tempfile.TemporaryDirectory() as tmp:
            site = Path(tmp)
            common = dict(
                SITE=site, MAX_HOSTED_APKS=3, MAX_HOSTED_BYTES=10 * 1024 * 1024,
                stage_latest=mock.Mock(side_effect=fake_latest),
                stage_hosted_old=mock.Mock(side_effect=fake_old),
            )
            with mock.patch.multiple(st, **common), mock.patch.object(st, "compute_changes", side_effect=fake_changes) as mc:
                entries1 = st.build_entries(runs, {})
                self.assertEqual([e["apk_hosted"] for e in entries1], [True, True, True, False, False])
                self.assertEqual(mc.call_count, 5)

            cache2 = {}
            for item in entries1:
                clean = st.sanitize_cached_entry(item)
                cache2[(clean["run_id"], clean["run_attempt"])] = clean

            runs2 = [make_run(106, 6, sha="6" * 40)] + runs
            with mock.patch.multiple(st, **common), mock.patch.object(st, "compute_changes", side_effect=fake_changes) as mc2:
                entries2 = st.build_entries(runs2, cache2)
                self.assertEqual(mc2.call_count, 1)  # only new build #6 computed range
                by_num = {e["run_number"]: e for e in entries2}
                self.assertEqual(by_num[5]["description"], "说明 5")
                self.assertEqual(by_num[5]["apk_hosted"], True)
                self.assertEqual(by_num[1]["apk_hosted"], False)

    def test_byte_budget_never_places_excess_apk_in_site(self):
        runs = [make_run(100 + n, n) for n in (3, 2, 1)]
        for i, r in enumerate(runs):
            r["head_sha"] = f"{i + 1:040x}"
        with tempfile.TemporaryDirectory() as tmp:
            site = Path(tmp)

            def fake_latest(run, tmp_root, cached):
                return meta_for(run, 900, sha=HASH_A), write_fake_apk(tmp_root, "l.apk", b"0" * 900)

            def fake_old(run, tmp_root, cached, allow_host=True, fallback_desc=''):
                return meta_for(run, 900, sha=HASH_B), write_fake_apk(tmp_root, f"o-{run['run_number']}.apk", b"0" * 900)

            with mock.patch.multiple(
                st, SITE=site, MAX_HOSTED_APKS=8, MAX_HOSTED_BYTES=1000,
                stage_latest=mock.Mock(side_effect=fake_latest),
                stage_hosted_old=mock.Mock(side_effect=fake_old),
            ), mock.patch.object(st, "compute_changes", side_effect=lambda r, p: fake_cmp_result(p)):
                entries = st.build_entries(runs, {})
            self.assertEqual([e["apk_hosted"] for e in entries], [True, False, False])
            self.assertEqual([p for p in site.rglob("*") if p.is_file()], [site / "kimipocket.apk"])

    def test_all_old_stage_hosted_old_failures_still_write_valid_json(self):
        runs = [make_run(1002, 2, sha=SHA2), make_run(1001, 1, sha=SHA1)]
        with tempfile.TemporaryDirectory() as tmp:
            site = Path(tmp)
            (site / "index.html").write_text("<!-- build -->a<!-- /build --><!-- history -->b<!-- /history -->", encoding="utf-8")

            def fake_latest(run, tmp_root, cached):
                return meta_for(run, 500, sha=HASH_A), write_fake_apk(tmp_root, "l.apk", b"0" * 500)

            cmp_res = fake_cmp_result(None)
            cmp_res.update(total_commits=1, prs=[{"number": 7, "title": "旧 PR", "body": "原文"}])
            with mock.patch.multiple(
                st, SITE=site, stage_latest=mock.Mock(side_effect=fake_latest),
                stage_hosted_old=mock.Mock(side_effect=lambda r, tr, c, a=True, fd="": (st.cached_only_meta(c, fd), None)),
            ), mock.patch.object(st, "compute_changes", return_value=cmp_res), contextlib.redirect_stdout(io.StringIO()):
                entries = st.build_entries(runs, {})
                st.render(entries)
                st.write_history_json(entries)
            self.assertEqual([e["apk_hosted"] for e in entries], [True, False])
            out = (site / "index.html").read_text(encoding="utf-8")
            self.assertIn("官网未留存此版本的安装包", out)
            self.assertIn("旧 PR", out)
            saved = json.loads((site / "history.json").read_text(encoding="utf-8"))
            self.assertEqual(len(saved["builds"]), 2)

    def test_warm_cache_roundtrip_writes_valid_history_json(self):
        runs = [make_run(1003, 3, sha=SHA3), make_run(1002, 2, sha=SHA2), make_run(1001, 1, sha=SHA1)]
        tpl_html = "<!-- build -->a<!-- /build --><!-- history -->b<!-- /history -->"
        with tempfile.TemporaryDirectory() as tmp:
            site = Path(tmp)
            (site / "index.html").write_text(tpl_html, encoding="utf-8")

            def fake_latest(run, tmp_root, cached):
                return meta_for(run, 500, sha=HASH_A), write_fake_apk(tmp_root, "l.apk", b"0" * 500)

            def fake_old(run, tmp_root, cached, allow_host=True, fallback_desc=''):
                return meta_for(run, 500, sha=HASH_B), write_fake_apk(tmp_root, f"o-{run['run_number']}.apk", b"0" * 500)

            cmp_res = fake_cmp_result(None)
            cmp_res.update(total_commits=1, commits=[{"sha": SHA1, "message": "m"}])
            common = dict(
                SITE=site, stage_latest=mock.Mock(side_effect=fake_latest),
                stage_hosted_old=mock.Mock(side_effect=fake_old),
            )
            with mock.patch.multiple(st, **common), mock.patch.object(st, "compute_changes", return_value=cmp_res):
                cold = st.build_entries(runs, {})
                st.render(cold)
                st.write_history_json(cold)

            raw_cache = json.loads((site / "history.json").read_text(encoding="utf-8"))
            self.assertTrue(all("prev_run_id" in b for b in raw_cache["builds"]))
            cache = {}
            for b in raw_cache["builds"]:
                clean = st.sanitize_cached_entry(b)
                cache[(clean["run_id"], clean["run_attempt"])] = clean

            (site / "index.html").write_text(tpl_html, encoding="utf-8")
            with mock.patch.multiple(st, **common), \
                 mock.patch.object(st, "compute_changes", side_effect=AssertionError("should be cache hit")):
                warm = st.build_entries(runs, cache)
                st.render(warm)
                st.write_history_json(warm)
            warm_json = json.loads((site / "history.json").read_text(encoding="utf-8"))
            self.assertEqual(len(warm_json["builds"]), 3)
            self.assertEqual(warm_json["builds"][0]["prev_run_id"], 1002)
            self.assertIsNone(warm_json["builds"][2]["prev_run_id"])


class CodexReviewRegressionTests(OfflineTestCase):
    """Regression tests for the four P2 findings from Codex review on PR #44."""

    def test_1_previous_latest_recovered_from_root_apk_url(self):
        prev_bytes = b"previous-latest-apk-bytes"
        new_bytes = b"newer-latest-apk-bytes"
        prev_sha = hashlib.sha256(prev_bytes).hexdigest()

        run4, run3 = make_run(2004, 4, sha=SHA4), make_run(2003, 3, sha=SHA3)
        urls = {f"{st.PAGES_BASE_URL}/kimipocket.apk": prev_bytes}  # live CDN still serves #3 during this build

        def fake_curl(url, dest, timeout=240):
            if url not in urls:
                raise subprocess.CalledProcessError(22, ["curl", url])
            Path(dest).parent.mkdir(parents=True, exist_ok=True)
            Path(dest).write_bytes(urls[url])

        def fake_find(run):
            return {"id": 999} if run["run_number"] == 4 else None  # only #4 has live artifact

        def fake_extract(run, artifact, dest):
            Path(dest).write_bytes(new_bytes)
            return {"description": "新版说明", "run_id": run["id"], "run_number": run["run_number"], "sha": run["head_sha"]}

        def fake_verify(apk, number):
            content = Path(apk).read_bytes()
            if (number == 4 and content != new_bytes) or (number == 3 and content != prev_bytes):
                raise ValueError("wrong apk bytes for version")
            return f"0.6.0+ci.{number}"

        cache_entry = st.sanitize_cached_entry(dict(
            make_entry(run_id=2003, run_number=3, sha=SHA3, sha256=prev_sha, size_bytes=len(prev_bytes), description="上一版说明"),
        ))
        cache = {(2003, 1): cache_entry}
        with tempfile.TemporaryDirectory() as tmp, \
             mock.patch.multiple(st, SITE=Path(tmp) / "site", find_live_artifact=mock.Mock(side_effect=fake_find),
                                curl_download=mock.Mock(side_effect=fake_curl), verify=mock.Mock(side_effect=fake_verify),
                                extract_artifact=mock.Mock(side_effect=fake_extract)), \
             mock.patch.object(st, "compute_changes", side_effect=lambda r, p: fake_cmp_result(p)), \
             contextlib.redirect_stdout(io.StringIO()):
            entries = st.build_entries([run4, run3], cache)
            saved_old_apk = (Path(tmp) / "site" / "builds" / "2003" / "kimipocket.apk").read_bytes()

        self.assertEqual([e["apk_hosted"] for e in entries], [True, True])
        self.assertEqual(entries[1]["sha256"], prev_sha)
        self.assertEqual(entries[1]["description"], "上一版说明")
        self.assertEqual(saved_old_apk, prev_bytes)

    def test_2_compare_error_cache_is_not_reused_and_retries(self):
        runs = [make_run(1002, 2, sha=SHA2), make_run(1001, 1, sha=SHA1)]
        c2 = st.sanitize_cached_entry(make_entry(run_id=1002, run_number=2, sha=SHA2, prev_run_id=1001, compare_error=False))
        c1 = st.sanitize_cached_entry(make_entry(run_id=1001, run_number=1, sha=SHA1, prev_run_id=None, compare_error=True))
        cache = {(1002, 1): c2, (1001, 1): c1}

        cmp_ok = fake_cmp_result(runs[1])
        cmp_ok.update(prev_run_id=1002, prs=[{"number": 7, "title": "恢复后抓到的 PR", "body": ""}])

        def fake_latest(run, tmp_root, cached):
            return meta_for(run, 10, sha=HASH_A), write_fake_apk(tmp_root, "l.apk", b"0" * 10)

        def fake_old(run, tmp_root, cached, allow_host=True, fallback_desc=''):
            return meta_for(run, 10, sha=HASH_B), write_fake_apk(tmp_root, "o.apk", b"0" * 10)

        with tempfile.TemporaryDirectory() as tmp, \
             mock.patch.multiple(st, SITE=Path(tmp), stage_latest=mock.Mock(side_effect=fake_latest),
                                stage_hosted_old=mock.Mock(side_effect=fake_old)), \
             mock.patch.object(st, "compute_changes", return_value=cmp_ok) as mc:
            entries = st.build_entries(runs, cache)

        self.assertEqual(mc.call_count, 1)  # only compare_error=True entry retried
        self.assertFalse(entries[1]["compare_error"])
        self.assertEqual(entries[1]["prs"][0]["number"], 7)

    def test_3_over_cap_builds_still_read_real_version_and_description(self):
        runs = [
            make_run(1004, 4, sha="4" * 40),
            make_run(1003, 3, sha="3" * 40),
            make_run(1002, 2, sha="2" * 40),
            make_run(1001, 1, sha="1" * 40),
        ]
        versions = {4: "0.7.0+ci.4", 3: "0.6.0+ci.3", 1: "0.5.9+ci.1"}
        descs = {4: "最新说明", 3: "旧三说明", 1: "最老说明"}

        def fake_find(run):
            return None if run["run_number"] == 2 else {"id": int(run["id"])}

        def fake_extract(run, artifact, apk):
            Path(apk).parent.mkdir(parents=True, exist_ok=True)
            Path(apk).write_bytes(f"apk-{run['run_number']}".encode() * 100)
            return {"description": descs[run["run_number"]], "run_number": run["run_number"], "sha": run["head_sha"], "run_id": run["id"]}

        with tempfile.TemporaryDirectory() as tmp, \
             mock.patch.multiple(
                 st, SITE=Path(tmp), MAX_HOSTED_APKS=1, MAX_HOSTED_BYTES=10**9,
                 find_live_artifact=mock.Mock(side_effect=fake_find),
                 extract_artifact=mock.Mock(side_effect=fake_extract),
                 verify=mock.Mock(side_effect=lambda apk, number: versions[number]),
             ), mock.patch.object(st, "compute_changes", side_effect=lambda r, p: fake_cmp_result(p)), \
             contextlib.redirect_stdout(io.StringIO()):
            entries = st.build_entries(runs, {})

        by_num = {e["run_number"]: e for e in entries}
        self.assertEqual(by_num[4]["apk_hosted"], True)
        self.assertEqual(by_num[3]["apk_hosted"], False)
        self.assertEqual(by_num[3]["version"], "0.6.0+ci.3")  # real version, never 0.7.0+ci.3
        self.assertEqual(by_num[3]["description"], "旧三说明")
        self.assertEqual(by_num[2]["version"], "")
        self.assertEqual(st.display_version(by_num[2]), "CI #2")
        self.assertEqual(by_num[1]["version"], "0.5.9+ci.1")
        self.assertEqual(by_num[1]["description"], "最老说明")

    def test_4_failed_verification_leaves_no_rejected_apk_in_site(self):
        runs = [make_run(1002, 2, sha=SHA2), make_run(1001, 1, sha=SHA1)]

        def fake_find(run):
            return {"id": 1}  # both have live artifacts, but #1 has wrong signer

        def fake_extract(run, artifact, apk):
            Path(apk).parent.mkdir(parents=True, exist_ok=True)
            Path(apk).write_bytes(f"apk-bytes-for-{run['run_number']}".encode())
            return {"description": f"desc-{run['run_number']}"}

        def fake_verify(apk, number):
            if number == 1:
                raise ValueError("Unexpected APK signer")
            return f"0.6.0+ci.{number}"

        with tempfile.TemporaryDirectory() as tmp:
            site = Path(tmp) / "site"
            site.mkdir()
            with mock.patch.multiple(
                st, SITE=site, find_live_artifact=mock.Mock(side_effect=fake_find),
                extract_artifact=mock.Mock(side_effect=fake_extract), verify=mock.Mock(side_effect=fake_verify),
            ), mock.patch.object(st, "compute_changes", side_effect=lambda r, p: fake_cmp_result(p)), \
                 contextlib.redirect_stdout(io.StringIO()):
                entries = st.build_entries(runs, {})

            self.assertEqual([e["apk_hosted"] for e in entries], [True, False])
            files = sorted(str(p.relative_to(site)) for p in site.rglob("*") if p.is_file())
            self.assertEqual(files, ["kimipocket.apk"])  # only verified latest APK in site/


class ComputeChangesTests(OfflineTestCase):
    def test_merge_filter_and_pr_association(self):
        merge_commit = {"sha": SHA4, "commit": {"message": "Merge pull request #40 from yang12535/fix/x\n\n修复返回层级"}}
        direct = {"sha": SHA1, "commit": {"message": "直接修复一个细节\n\n补充说明"}}
        compare = {"total_commits": 2, "merge_base_commit": {"sha": SHA2}, "commits": [direct, merge_commit]}

        def fake_repo_api(path):
            if path.startswith("compare/"):
                return compare
            if path == f"commits/{SHA1}/pulls":
                return []
            if path == "pulls/40":
                return {"number": 40, "title": "修复返回层级", "body": "PR 原文正文", "merged_at": "2027-01-01T00:00:00Z"}
            raise AssertionError(path)

        with mock.patch.object(st, "repo_api", side_effect=fake_repo_api), \
             mock.patch.object(st, "load_merged_pr_index", return_value={}):
            res = st.compute_changes({"head_sha": SHA3}, {"id": 10, "run_number": 2, "head_sha": SHA2})

        self.assertEqual(res["base_sha"], SHA2)
        self.assertEqual(res["base_label"], "CI #2")
        self.assertEqual([p["number"] for p in res["prs"]], [40])
        self.assertEqual(res["prs"][0]["body"], "PR 原文正文")
        self.assertEqual([c["sha"] for c in res["commits"]], [SHA1])
        self.assertEqual(res["merge_commits"], 1)

    def test_compare_api_failure_degrades_without_raising(self):
        with mock.patch.object(st, "repo_api", side_effect=subprocess.CalledProcessError(1, "gh")), \
             contextlib.redirect_stdout(io.StringIO()):
            res = st.compute_changes({"head_sha": SHA3}, None)
        self.assertTrue(res["compare_error"])
        out = st.render_update_block(make_entry(compare_error=True, prs=[], commits=[]))
        self.assertIn("自动对比区间提交失败", out)


class AtomicDownloadTests(OfflineTestCase):
    BLOCKED = ("fetch_http_status", "curl_text", "gh_json", "load_merged_pr_index")

    def test_partial_download_does_not_clobber_existing_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            dest = Path(tmp) / "kimipocket.apk"
            dest.write_bytes(b"KNOWN-GOOD")

            def failing_curl(cmd, **kw):
                Path(cmd[cmd.index("-o") + 1]).write_bytes(b"PARTIAL-BAD")
                raise subprocess.CalledProcessError(18, cmd)

            with mock.patch.object(st.subprocess, "run", side_effect=failing_curl):
                with self.assertRaises(subprocess.CalledProcessError):
                    st.curl_download("https://example.invalid/a.apk", dest)

            self.assertEqual(dest.read_bytes(), b"KNOWN-GOOD")
            self.assertEqual([x.name for x in Path(tmp).iterdir() if ".part-" in x.name], [])

    def test_curl_ignores_user_curlrc(self):
        seen = []

        def ok_curl(cmd, **kw):
            seen.append(cmd)
            Path(cmd[cmd.index("-o") + 1]).write_bytes(b"OK")
            return subprocess.CompletedProcess(cmd, 0)

        with tempfile.TemporaryDirectory() as tmp, mock.patch.object(st.subprocess, "run", side_effect=ok_curl):
            dest = Path(tmp) / "a.bin"
            st.curl_download("https://example.invalid/a.bin", dest)
            self.assertEqual(dest.read_bytes(), b"OK")
        self.assertEqual(seen[0][:2], ["curl", "-q"])


class HistoryCacheTrustTests(OfflineTestCase):
    def setUp(self):
        super().setUp()
        buf = contextlib.redirect_stdout(io.StringIO())
        buf.__enter__()
        self.addCleanup(buf.__exit__, None, None, None)

    def test_404_is_trusted_empty_cache(self):
        with mock.patch.object(st, "fetch_http_status", return_value=(404, None)):
            cache, trusted = st.load_previous_cache()
        self.assertTrue(trusted)
        self.assertEqual(cache, {})

    def test_503_retries_then_untrusted(self):
        with mock.patch.object(st, "fetch_http_status", return_value=(503, None)) as m, \
             mock.patch.object(st.time, "sleep"):
            cache, trusted = st.load_previous_cache(retries=3)
        self.assertFalse(trusted)
        self.assertEqual(cache, {})
        self.assertEqual(m.call_count, 3)

    def test_200_malformed_json_untrusted_and_valid_200_trusted(self):
        with mock.patch.object(st, "fetch_http_status", return_value=(200, "not json")), \
             mock.patch.object(st.time, "sleep"):
            _, trusted_bad = st.load_previous_cache(retries=2)
        self.assertFalse(trusted_bad)

        valid = json.dumps({"schema": 1, "builds": [make_entry()]})
        with mock.patch.object(st, "fetch_http_status", return_value=(200, valid)):
            cache, trusted_ok = st.load_previous_cache()
        self.assertTrue(trusted_ok)
        self.assertIn((1003, 1), cache)

    def test_main_refuses_to_publish_when_cache_untrusted(self):
        run = make_run(2005, 5, sha=SHA3)
        with tempfile.TemporaryDirectory() as tmp:
            site = Path(tmp) / "ci"
            site.mkdir()
            (site / "index.html").write_text("ORIGINAL TEMPLATE", encoding="utf-8")
            with mock.patch.multiple(st, SITE=site, select_runs=mock.Mock(return_value=[run]),
                                    load_previous_cache=mock.Mock(return_value=({}, False)),
                                    build_entries=mock.Mock(side_effect=AssertionError("must not stage"))):
                with self.assertRaises(RuntimeError):
                    st.main()
            self.assertEqual((site / "index.html").read_text(encoding="utf-8"), "ORIGINAL TEMPLATE")

    def test_5_no_cached_sha_does_not_guess_cdn_when_artifact_expired(self):
        # Without exact-attempt cached sha256 and with artifact expired, an unproven CDN file
        # at /builds/<run_id>/ must not be adopted (could belong to a different run_attempt).
        run5 = make_run(2005, 5, sha="5" * 40)
        urls = {f"{st.PAGES_BASE_URL}/builds/2005/kimipocket.apk": b"SOME-CDN-APK"}
        with mock.patch.multiple(
            st, find_live_artifact=mock.Mock(return_value=None),
            curl_download=mock.Mock(side_effect=lambda u, d, timeout=240: Path(d).write_bytes(urls[u])),
        ):
            with tempfile.TemporaryDirectory() as tmp:
                meta, tmp_apk = st.stage_hosted_old(run5, tmp, cached=None)
        self.assertIsNone(tmp_apk)
        self.assertEqual(meta["version"], "")

    def test_5_cached_sha_recovers_from_pages_cdn_and_rejects_wrong_bytes(self):
        run5 = make_run(2005, 5, sha="5" * 40)
        good_bytes = b"REAL-SIGNED-CI-5-APK"
        good_sha = hashlib.sha256(good_bytes).hexdigest()
        urls = {f"{st.PAGES_BASE_URL}/builds/2005/kimipocket.apk": good_bytes}

        def fake_curl(url, dest, timeout=240):
            if url not in urls:
                raise subprocess.CalledProcessError(22, ["curl", url])
            Path(dest).parent.mkdir(parents=True, exist_ok=True)
            Path(dest).write_bytes(urls[url])

        def fake_verify(apk, number):
            if Path(apk).read_bytes() != good_bytes or number != 5:
                raise ValueError("Unexpected APK bytes")
            return "0.6.0+ci.5"

        cached = st.sanitize_cached_entry(make_entry(run_id=2005, run_number=5, sha=run5["head_sha"], sha256=good_sha, description="缓存说明"))
        with mock.patch.multiple(
            st, find_live_artifact=mock.Mock(return_value=None),
            curl_download=mock.Mock(side_effect=fake_curl), verify=mock.Mock(side_effect=fake_verify),
        ):
            with tempfile.TemporaryDirectory() as tmp:
                meta, tmp_apk = st.stage_hosted_old(run5, tmp, cached, allow_host=True)
        self.assertIsNotNone(tmp_apk)
        self.assertEqual(meta["sha256"], good_sha)
        self.assertEqual(meta["description"], "缓存说明")

    def test_5_wrong_cdn_bytes_fall_back_to_artifact_and_never_leave_bad_file(self):
        run5 = make_run(2005, 5, sha="5" * 40)
        good_bytes = b"REAL-ARTIFACT-APK-CI5"
        good_sha = hashlib.sha256(good_bytes).hexdigest()
        urls = {f"{st.PAGES_BASE_URL}/builds/2005/kimipocket.apk": b"TAMPERED"}

        def fake_curl(url, dest, timeout=240):
            if url not in urls:
                raise subprocess.CalledProcessError(22, ["curl", url])
            Path(dest).parent.mkdir(parents=True, exist_ok=True)
            Path(dest).write_bytes(urls[url])

        def fake_verify(apk, number):
            if Path(apk).read_bytes() != good_bytes:
                raise ValueError("Unexpected APK signer")
            return "0.6.0+ci.5"

        def fake_extract(run, artifact, apk):
            Path(apk).parent.mkdir(parents=True, exist_ok=True)
            Path(apk).write_bytes(good_bytes)
            return {"description": "来自最新artifact的说明"}

        cached = st.sanitize_cached_entry(make_entry(run_id=2005, run_number=5, sha=run5["head_sha"], sha256=good_sha))
        with mock.patch.multiple(
            st, find_live_artifact=mock.Mock(return_value={"id": 77}),
            extract_artifact=mock.Mock(side_effect=fake_extract),
            curl_download=mock.Mock(side_effect=fake_curl), verify=mock.Mock(side_effect=fake_verify),
        ):
            with tempfile.TemporaryDirectory() as tmp:
                meta, tmp_apk = st.stage_hosted_old(run5, tmp, cached, allow_host=True)
        self.assertIsNotNone(tmp_apk)
        self.assertEqual(meta["sha256"], good_sha)
        self.assertEqual(meta["description"], "来自最新artifact的说明")


class CodexRoundThreeTests(OfflineTestCase):
    def setUp(self):
        super().setUp()
        buf = contextlib.redirect_stdout(io.StringIO())
        buf.__enter__()
        self.addCleanup(buf.__exit__, None, None, None)

    def test_6_transient_cdn_failure_for_previously_hosted_apk_aborts_deploy(self):
        # history.json trusted and says run 1 was hosted on Pages; run 1's GitHub artifact expired;
        # CDN download fails (simulated timeout); deploy MUST abort, preserving live Pages site.
        old_bytes = b"ONLY-SURVIVING-COPY-OF-CI1"
        old_sha = hashlib.sha256(old_bytes).hexdigest()
        runs = [make_run(2002, 2, sha=SHA2), make_run(2001, 1, sha=SHA1)]

        cached1 = st.sanitize_cached_entry(make_entry(
            run_id=2001, run_number=1, sha=SHA1, version="0.6.0+ci.1", sha256=old_sha, size_bytes=len(old_bytes), apk_hosted=True,
        ))
        cache = {(2001, 1): cached1}

        with tempfile.TemporaryDirectory() as tmp:
            site = Path(tmp) / "site"
            (site / "builds" / "2001").mkdir(parents=True)
            (site / "index.html").write_text("PREVIOUS SITE INDEX", encoding="utf-8")
            (site / "builds" / "2001" / "kimipocket.apk").write_bytes(old_bytes)

            with mock.patch.multiple(
                st, SITE=site, selected=mock.Mock(),  # placeholder overridden below
            ) if False else mock.patch.multiple(
                st, SITE=site,
                select_runs=mock.Mock(return_value=runs),
                load_previous_cache=mock.Mock(return_value=(cache, True)),
                find_live_artifact=mock.Mock(side_effect=lambda r: {"id": 9} if r["run_number"] == 2 else None),
                extract_artifact=mock.Mock(side_effect=lambda r, a, d: (Path(d).write_bytes(b"NEW-CI2-APK"), {"description": "新版"})[1]),
                verify=mock.Mock(side_effect=lambda apk, n: f"0.6.0+ci.{n}"),
                curl_download=mock.Mock(side_effect=subprocess.CalledProcessError(28, ["curl", "timeout"])),
            ):
                with self.assertRaises(st.HistoryPreservationError):
                    st.main()

            # Old Pages files in local site/ staging were not replaced with a stripped history.
            self.assertEqual((site / "index.html").read_text(encoding="utf-8"), "PREVIOUS SITE INDEX")
            self.assertEqual((site / "builds" / "2001" / "kimipocket.apk").read_bytes(), old_bytes)

    def test_7_rerun_new_attempt_reads_its_own_artifact_not_attempt1_cdn_apk(self):
        # Run id=3005 run_number=5 had attempt 1 hosted at /ci/builds/3005/ with APK_A and desc A.
        # Now attempt 2 is latest (or historical) — cache key (3005, 2) misses.
        # Attempt 2 artifact IS live with build-info description B and APK_B bytes.
        apk_a = b"ATTEMPT-1-APK-BYTES"
        apk_b = b"ATTEMPT-2-APK-BYTES"
        sha_b = hashlib.sha256(apk_b).hexdigest()

        run5_att2 = make_run(3005, 5, attempt=2, sha=SHA3)
        run4 = make_run(3004, 4, sha=SHA4)
        # Put run 5 attempt 2 as non-latest (run 6 newest) to exercise build_entries historical path
        run6 = make_run(3006, 6, sha="6" * 40)

        def fake_find(run):
            if run["run_number"] == 6:
                return {"id": 6006}
            if run["run_number"] == 5:
                return {"id": 5005}  # attempt-2 artifact live
            return None

        def fake_extract(run, artifact, apk):
            Path(apk).parent.mkdir(parents=True, exist_ok=True)
            Path(apk).write_bytes(apk_b if run["run_number"] == 5 else b"RUN-6-APK")
            desc = "第二次运行的说明" if run["run_number"] == 5 else "第六次说明"
            return {"description": desc}

        def fake_verify(apk, number):
            return f"0.6.0+ci.{number}"

        c_att1 = st.sanitize_cached_entry(dict(
            make_entry(run_id=3005, run_number=5, run_attempt=1, sha=SHA3, version="0.6.0+ci.5",
                       sha256=hashlib.sha256(apk_a).hexdigest(), description="第一次运行的说明"),
            apk_hosted=True,
        ))
        cache = {(3005, 1): c_att1}

        def fake_curl(url, dest, timeout=240):
            # CDN /ci/builds/3005/ still holds attempt 1's APK — must NOT be used for attempt 2!
            if url.endswith("/builds/3005/kimipocket.apk"):
                Path(dest).write_bytes(apk_a)
                return
            raise subprocess.CalledProcessError(22, ["curl", url])

        with tempfile.TemporaryDirectory() as tmp, \
             mock.patch.multiple(
                 st, SITE=Path(tmp) / "site",
                 find_live_artifact=mock.Mock(side_effect=fake_find),
                 extract_artifact=mock.Mock(side_effect=fake_extract),
                 verify=mock.Mock(side_effect=fake_verify),
                 curl_download=mock.Mock(side_effect=fake_curl),
                 stage_latest=mock.Mock(side_effect=lambda r, tr, c: (
                     {"version": "0.6.0+ci.6", "sha256": "6" * 64, "size_bytes": 8, "description": "第六次说明"},
                     write_fake_apk(tr, "l6.apk", b"RUN-6-APK"),
                 )),
             ), mock.patch.object(st, "compute_changes", side_effect=lambda r, p: fake_cmp_result(p)):
            entries = st.build_entries([run6, run5_att2], cache)
            saved_apk_bytes = (Path(tmp) / "site" / "builds" / "3005" / "kimipocket.apk").read_bytes()

        e5 = entries[1]
        self.assertEqual(e5["sha256"], sha_b)  # attempt 2's sha, NOT attempt 1's
        self.assertNotEqual(e5["sha256"], hashlib.sha256(apk_a).hexdigest())
        self.assertEqual(e5["description"], "第二次运行的说明")
        self.assertEqual(saved_apk_bytes, apk_b)


if __name__ == "__main__":
    unittest.main()
