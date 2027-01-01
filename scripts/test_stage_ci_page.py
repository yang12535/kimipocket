#!/usr/bin/env python3
"""Offline unit tests for scripts/stage-ci-page.py (no Android SDK or network needed)."""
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


class CleanAndCacheTests(unittest.TestCase):
    def test_clean_text_strips_controls_keeps_cjk_and_newlines(self):
        raw = "  修复弹窗\x00\x07\x1b\u009b\n第二行\t缩进\r\nemoji 🎉  "
        cleaned = st.clean_text(raw, 2000)
        self.assertEqual(cleaned, "修复弹窗\n第二行\t缩进\nemoji 🎉")
        self.assertEqual(st.clean_text("abcdef", 3), "abc")
        self.assertEqual(st.clean_text(None, 10), "")
        self.assertEqual(st.clean_text(123, 10), "")

    def test_sanitize_cached_entry_rejects_traversal_and_bad_types(self):
        bad = {
            "run_id": "not-a-number",
            "run_number": 3,
            "run_attempt": 1,
            "sha": SHA3,
        }
        self.assertIsNone(st.sanitize_cached_entry(bad))
        bad_sha = dict(bad, run_id=10, sha="../../etc/passwd")
        self.assertIsNone(st.sanitize_cached_entry(bad_sha))

        dirty = {
            "run_id": 1001,
            "run_number": 1,
            "run_attempt": 1,
            "sha": SHA1,
            "version": "1.2.3+ci.1",
            "sha256": HASH_A,
            "apk_hosted": True,
            "apk_path": "../../evil",
            "prev_run_id": None,
            "base_sha": SHA1,
            "base_label": "master",
            "prs": [{"number": "12", "title": "t\x00", "body": "b", "url": "javascript:alert(1)"}],
            "commits": [{"sha": SHA1, "message": "m"}, {"sha": "bad", "message": "x"}],
        }
        clean = st.sanitize_cached_entry(dirty)
        self.assertIsNotNone(clean)
        self.assertNotIn("apk_path", clean)
        self.assertNotIn("url", clean["prs"][0])
        self.assertEqual(clean["prs"], [{"number": 12, "title": "t", "body": "b"}])
        self.assertEqual(len(clean["commits"]), 1)


class RenderTests(unittest.TestCase):
    def test_with_description_folds_raw_records(self):
        e = make_entry(description="这版专门验证草稿弹窗修复\n请装完连按两次返回试试")
        summary_html = st.render_history_item(e, True)
        self.assertIn("<details class=\"ci-raw\">", summary_html)
        self.assertNotIn("<details class=\"ci-raw\" open>", summary_html)
        fold = block_between(summary_html, '<details class="ci-raw">', "</details>")
        # Raw PR body & commit message live inside the fold, description outside it.
        self.assertIn("关联 #37。", fold)
        self.assertIn("新增草稿守卫\n\nRefs #37", fold)
        outside_fold = summary_html.replace(fold, "")
        self.assertIn("这版专门验证草稿弹窗修复\n请装完连按两次返回试试", outside_fold)

    def test_without_description_renders_raw_directly_without_inner_fold(self):
        e = make_entry(description="", description_note="ignored")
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
        # Every <summary> still matches exactly one </summary> (payload tried to close it early).
        self.assertEqual(len(re.findall(r"<summary\b", out)), out.count("</summary>"))
        for href in re.findall(r'href="([^"]+)"', out):
            self.assertTrue(
                href.startswith(("./", "../", "#", f"https://github.com/{st.REPO}/"))
                or href.startswith("https://github.com/yang12535/kimipocket"),
                f"unexpected href: {href}",
            )
        # Not-hosted old version links to Actions, never to a nonexistent local APK.
        self.assertNotIn("./builds/1002/kimipocket.apk", out)
        self.assertIn("./builds/1001/kimipocket.apk", out)
        self.assertNotIn("./builds/1003/kimipocket.apk", out)
        self.assertIn("官网未留存此版本的安装包", out)

    def test_build_html_canonical_url_preserved(self):
        e = make_entry(description="验证中转站")
        out = st.render_build_html([e])
        self.assertIn('href="./kimipocket.apk?v=' + HASH_A[:16] + '"', out)
        self.assertIn('download="kimipocket-0.6.0+ci.3.apk"', out)
        self.assertIn("验证中转站", out)

    def test_zero_commit_range_and_latest_badge(self):
        e = make_entry(total_commits=0, commits=[], prs=[], merge_commits=0, same_as_prev=True)
        out = st.render_update_block(e)
        self.assertIn("没有新的提交差异", out)


class ArtifactMetadataTests(unittest.TestCase):
    def _zip_bytes(self, run, info_obj=None, bad_sum=False):
        apk_name = "kimipocket-0.6.0+ci.5.apk"
        apk_bytes = b"fake-apk-payload"
        sha = hashlib.sha256(apk_bytes).hexdigest()
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w") as z:
            z.writestr(apk_name, apk_bytes)
            z.writestr("SHA256SUMS", f"{'0' * 64 if bad_sum else sha}  {apk_name}\n")
            if info_obj is not None:
                z.writestr("build-info.json", json.dumps(info_obj, ensure_ascii=False).encode("utf-8"))
        return buf.getvalue(), apk_name

    def _run_extract(self, zip_bytes):
        run = {"id": 999, "run_number": 5, "run_attempt": 1, "head_sha": SHA3}

        def fake_run(cmd, **kwargs):
            if cmd[:2] == ["gh", "api"]:
                out = kwargs.get("stdout")
                out.write(zip_bytes)
                return subprocess.CompletedProcess(cmd, 0)
            raise AssertionError(f"unexpected subprocess: {cmd}")

        with tempfile.TemporaryDirectory() as tmp, mock.patch.object(st.subprocess, "run", side_effect=fake_run):
            apk = Path(tmp) / "out.apk"
            return st.extract_artifact(run, {"id": 42}, apk)

    def test_valid_build_info_extracted_and_checksum_checked(self):
        run = {"id": 999, "run_number": 5, "run_attempt": 1, "head_sha": SHA3}
        zip_bytes, _ = self._zip_bytes(run, {"schema": 1, "run_id": 999, "run_number": 5, "sha": SHA3, "description": "测试说明"})
        info = self._run_extract(zip_bytes)
        self.assertEqual(info["description"], "测试说明")

    def test_mismatched_build_info_rejected(self):
        for bad_info in (
            {"run_id": 999, "run_number": 4, "sha": SHA3, "description": "x"},
            {"run_id": 999, "run_number": 5, "sha": SHA1, "description": "x"},
            {"run_id": 888, "run_number": 5, "sha": SHA3, "description": "x"},
        ):
            zip_bytes, _ = self._zip_bytes({}, bad_info)
            with self.assertRaises(ValueError):
                self._run_extract(zip_bytes)

    def test_bad_sha256sum_rejected_and_legacy_zip_without_info_ok(self):
        bad_sum_zip, _ = self._zip_bytes({}, None, bad_sum=True)
        with self.assertRaises(ValueError):
            self._run_extract(bad_sum_zip)
        legacy_zip, _ = self._zip_bytes({}, None)
        self.assertIsNone(self._run_extract(legacy_zip))


class PipelineTests(unittest.TestCase):
    def test_select_runs_filters_and_dedups(self):
        runs = [
            make_run(104, 4, conclusion="failure"),
            make_run(1032, 3, attempt=2, sha=SHA3, conclusion="success"),
            make_run(1031, 3, attempt=1, sha=SHA2, conclusion="success"),
            make_run(102, 2, sha=SHA2, event="push"),
            make_run(101, 1, sha=SHA1, head_branch="master"),
            make_run(99, 0, sha="bad-sha"),
            make_run(105, 5, sha=SHA4, status="in_progress"),
        ]
        with mock.patch.object(st, "actions_api", return_value={"workflow_runs": runs}):
            selected = st.select_runs()
        self.assertEqual([(r["run_number"], r["run_attempt"]) for r in selected], [(3, 2)])

    def test_hosting_budget_and_cache_hit_behavior(self):
        runs = [make_run(100 + n, n, sha=SHA1) for n in (5, 4, 3, 2, 1)]
        # Give distinct valid 40-hex SHAs per build.
        for i, r in enumerate(runs):
            r["head_sha"] = f"{i + 1:040x}"

        with tempfile.TemporaryDirectory() as tmp:
            site = Path(tmp)
            (site / "index.html").write_text("<!-- build -->x<!-- /build --> <!-- history -->y<!-- /history -->", encoding="utf-8")

            def fake_latest(run, dest):
                dest.parent.mkdir(parents=True, exist_ok=True)
                dest.write_bytes(b"0" * 1000)
                return f"0.6.0+ci.{run['run_number']}", HASH_A, 1000, None

            def fake_old(run, dest, expected_sha):
                dest.parent.mkdir(parents=True, exist_ok=True)
                dest.write_bytes(b"0" * 1000)
                return f"0.6.0+ci.{run['run_number']}", HASH_B, 1000, {"description": f"说明 {run['run_number']}"}

            def fake_changes(run, prev_run):
                return {
                    "prev_run_id": prev_run["id"] if prev_run else None,
                    "base_sha": prev_run["head_sha"] if prev_run else SHA4,
                    "base_label": f"CI #{prev_run['run_number']}" if prev_run else "master",
                    "total_commits": 1,
                    "merge_commits": 0,
                    "same_as_prev": False,
                    "compare_error": False,
                    "prs": [],
                    "commits": [{"sha": run["head_sha"], "message": f"commit {run['id']}"}],
                }

            with mock.patch.object(st, "SITE", site), \
                 mock.patch.object(st, "MAX_HOSTED_APKS", 3), \
                 mock.patch.object(st, "MAX_HOSTED_BYTES", 10 * 1024 * 1024), \
                 mock.patch.object(st, "stage_latest", side_effect=fake_latest), \
                 mock.patch.object(st, "stage_hosted_old", side_effect=fake_old), \
                 mock.patch.object(st, "compute_changes", side_effect=fake_changes) as mc:
                entries1 = st.build_entries(runs, {})
                self.assertEqual([e["apk_hosted"] for e in entries1], [True, True, True, False, False])
                self.assertEqual(mc.call_count, 5)  # all 5 ranges computed on cold start

            # Persist JSON cache and re-run after inserting a newer build #6: only #6 computes range.
            cache_payload = json.loads(json.dumps(entries1))
            cache2 = {}
            for item in cache_payload:
                clean = st.sanitize_cached_entry(item)
                cache2[(clean["run_id"], clean["run_attempt"])] = clean

            runs2 = [make_run(106, 6, sha=SHA4)] + runs
            runs2[0]["head_sha"] = "6" * 40
            with mock.patch.object(st, "SITE", site), \
                 mock.patch.object(st, "MAX_HOSTED_APKS", 3), \
                 mock.patch.object(st, "stage_latest", side_effect=fake_latest), \
                 mock.patch.object(st, "stage_hosted_old", side_effect=fake_old), \
                 mock.patch.object(st, "compute_changes", side_effect=fake_changes) as mc2:
                entries2 = st.build_entries(runs2, cache2)
                self.assertEqual(mc2.call_count, 1)  # only new build #6 computed
                # Description for cached non-latest builds kept from cache.
                by_num = {e["run_number"]: e for e in entries2}
                self.assertEqual(by_num[5]["description"], "说明 5")
                self.assertEqual(by_num[5]["apk_hosted"], True)
                self.assertEqual(by_num[1]["apk_hosted"], False)

    def test_byte_budget_unlinks_excess_apk(self):
        runs = [make_run(100 + n, n) for n in (3, 2, 1)]
        for i, r in enumerate(runs):
            r["head_sha"] = f"{i + 1:040x}"
        with tempfile.TemporaryDirectory() as tmp:
            site = Path(tmp)

            def fake_latest(run, dest):
                dest.write_bytes(b"0" * 900)
                return "0.6.0+ci.3", HASH_A, 900, None

            def fake_old(run, dest, expected_sha):
                dest.parent.mkdir(parents=True, exist_ok=True)
                dest.write_bytes(b"0" * 900)
                return f"0.6.0+ci.{run['run_number']}", HASH_B, 900, None

            with mock.patch.object(st, "SITE", site), \
                 mock.patch.object(st, "MAX_HOSTED_APKS", 8), \
                 mock.patch.object(st, "MAX_HOSTED_BYTES", 1000), \
                 mock.patch.object(st, "stage_latest", side_effect=fake_latest), \
                 mock.patch.object(st, "stage_hosted_old", side_effect=fake_old), \
                 mock.patch.object(st, "compute_changes", return_value={
                     "prev_run_id": None, "base_sha": SHA1, "base_label": "master", "total_commits": 0,
                     "merge_commits": 0, "same_as_prev": False, "compare_error": False, "prs": [], "commits": [],
                 }):
                entries = st.build_entries(runs, {})
            self.assertEqual([e["apk_hosted"] for e in entries], [True, False, False])
            self.assertFalse((site / "builds").exists() and list((site / "builds").glob("*/*.apk")))

    def test_all_old_artifacts_expired_unhosted_still_writes_valid_json(self):
        runs = [make_run(100 + n, n) for n in (2, 1)]
        for i, r in enumerate(runs):
            r["head_sha"] = f"{i + 1:040x}"
        with tempfile.TemporaryDirectory() as tmp:
            site = Path(tmp)
            (site / "index.html").write_text("<!-- build -->a<!-- /build --><!-- history -->b<!-- /history -->", encoding="utf-8")

            def fake_latest(run, dest):
                dest.write_bytes(b"0" * 500)
                return "0.6.0+ci.2", HASH_A, 500, None

            cmp_res = {
                "prev_run_id": None, "base_sha": SHA1, "base_label": "master", "total_commits": 1,
                "merge_commits": 0, "same_as_prev": False, "compare_error": False,
                "prs": [{"number": 7, "title": "旧 PR", "body": "原文"}], "commits": [{"sha": SHA1, "message": "旧提交"}],
            }
            import contextlib
            with mock.patch.object(st, "SITE", site), \
                 mock.patch.object(st, "stage_latest", side_effect=fake_latest), \
                 mock.patch.object(st, "stage_hosted_old", side_effect=FileNotFoundError("expired")), \
                 mock.patch.object(st, "compute_changes", return_value=cmp_res), \
                 contextlib.redirect_stdout(io.StringIO()):
                entries = st.build_entries(runs, {})
                st.render(entries)
                st.write_history_json(entries)
            self.assertEqual([e["apk_hosted"] for e in entries], [True, False])
            out = (site / "index.html").read_text(encoding="utf-8")
            self.assertIn("官网未留存此版本的安装包", out)
            self.assertIn("旧 PR", out)
            saved = json.loads((site / "history.json").read_text(encoding="utf-8"))
            self.assertEqual(len(saved["builds"]), 2)


class ComputeChangesTests(unittest.TestCase):
    def test_merge_filter_and_pr_association(self):
        merge_commit = {
            "sha": SHA4,
            "commit": {"message": f"Merge pull request #40 from yang12535/fix/x\n\n修复返回层级"},
        }
        direct = {
            "sha": SHA1,
            "commit": {"message": "直接修复一个细节\n\n补充说明"},
        }
        compare = {
            "total_commits": 2,
            "merge_base_commit": {"sha": SHA2},
            "commits": [direct, merge_commit],
        }

        def fake_repo_api(path):
            if path.startswith("compare/"):
                return compare
            if path == f"commits/{SHA1}/pulls":
                return []
            if path == "pulls/40":
                return {"number": 40, "title": "修复返回层级", "body": "PR 原文正文", "merged_at": "2027-01-01T00:00:00Z"}
            raise AssertionError(path)

        st._pr_cache.clear()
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
        import contextlib
        with mock.patch.object(st, "repo_api", side_effect=subprocess.CalledProcessError(1, "gh")), contextlib.redirect_stdout(io.StringIO()):
            res = st.compute_changes({"head_sha": SHA3}, None)
        self.assertTrue(res["compare_error"])
        out = st.render_update_block(make_entry(compare_error=True, prs=[], commits=[]))
        self.assertIn("自动对比区间提交失败", out)


class AtomicDownloadAndWarmJsonTests(unittest.TestCase):
    def test_partial_download_does_not_clobber_existing_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            dest = Path(tmp) / "kimipocket.apk"
            dest.write_bytes(b"KNOWN-GOOD")

            def failing_curl(cmd, **kw):
                out_idx = cmd.index("-o") + 1
                Path(cmd[out_idx]).write_bytes(b"PARTIAL-BAD")
                raise subprocess.CalledProcessError(18, cmd)

            with mock.patch.object(st.subprocess, "run", side_effect=failing_curl):
                with self.assertRaises(subprocess.CalledProcessError):
                    st.curl_download("https://example.invalid/a.apk", dest)

            self.assertEqual(dest.read_bytes(), b"KNOWN-GOOD")
            leftovers = [x.name for x in Path(tmp).iterdir() if ".part-" in x.name]
            self.assertEqual(leftovers, [])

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

    def test_warm_cache_roundtrip_writes_valid_history_json(self):
        runs = [make_run(100 + n, n) for n in (3, 2, 1)]
        for i, r in enumerate(runs):
            r["head_sha"] = f"{i + 1:040x}"
        with tempfile.TemporaryDirectory() as tmp:
            site = Path(tmp)
            tpl_html = "<!-- build -->a<!-- /build --><!-- history -->b<!-- /history -->"
            (site / "index.html").write_text(tpl_html, encoding="utf-8")

            def fake_latest(run, dest):
                dest.write_bytes(b"0" * 500)
                return f"0.6.0+ci.{run['run_number']}", HASH_A, 500, {"description": ""}

            def fake_old(run, dest, expected_sha):
                dest.parent.mkdir(parents=True, exist_ok=True)
                dest.write_bytes(b"0" * 500)
                return f"0.6.0+ci.{run['run_number']}", HASH_B, 500, None

            fake_cmp = {
                "prev_run_id": None, "base_sha": SHA1, "base_label": "master", "total_commits": 1,
                "merge_commits": 0, "same_as_prev": False, "compare_error": False,
                "prs": [], "commits": [{"sha": SHA1, "message": "m"}],
            }
            with mock.patch.object(st, "SITE", site),                  mock.patch.object(st, "stage_latest", side_effect=fake_latest),                  mock.patch.object(st, "stage_hosted_old", side_effect=fake_old),                  mock.patch.object(st, "compute_changes", return_value=fake_cmp):
                cold = st.build_entries(runs, {})
                st.render(cold)
                st.write_history_json(cold)

            raw_cache = json.loads((site / "history.json").read_text(encoding="utf-8"))
            self.assertTrue(all("prev_run_id" in b for b in raw_cache["builds"]))

            cache = {}
            for b in raw_cache["builds"]:
                clean = st.sanitize_cached_entry(b)
                cache[(clean["run_id"], clean["run_attempt"])] = clean

            # Restore clean template before warm render
            (site / "index.html").write_text(tpl_html, encoding="utf-8")
            with mock.patch.object(st, "SITE", site),                  mock.patch.object(st, "stage_latest", side_effect=fake_latest),                  mock.patch.object(st, "stage_hosted_old", side_effect=fake_old),                  mock.patch.object(st, "compute_changes", side_effect=AssertionError("should be cache hit")):
                warm = st.build_entries(runs, cache)
                st.render(warm)
                st.write_history_json(warm)
            warm_json = json.loads((site / "history.json").read_text(encoding="utf-8"))
            self.assertEqual(len(warm_json["builds"]), 3)
            self.assertTrue(all("prev_run_id" in b for b in warm_json["builds"]))
            self.assertEqual(warm_json["builds"][0]["prev_run_id"], 102)
            self.assertIsNone(warm_json["builds"][2]["prev_run_id"])


if __name__ == "__main__":
    unittest.main()
