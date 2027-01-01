#!/usr/bin/env python3
import importlib.util
import json
import tempfile
import unittest
from pathlib import Path

SPEC = importlib.util.spec_from_file_location("verify_release", Path(__file__).with_name("verify-release.py"))
vr = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(vr)

SHA_A = "a" * 40
APK_SHA = "b" * 64


class FakeRunner:
    def __init__(self, git_files=None, pr=None, release=None, latest=None, verify_rc=0):
        self.git_files = git_files or {}
        self.pr = pr or {
            "number": 35, "title": "v0.5.5-spdev.5：issue #36 修复", "state": "OPEN",
            "baseRefName": "fix/wechat-attachment-index", "url": "https://example/pr/35",
        }
        self.release = release or {
            "tagName": "v0.5.5-spdev.5", "name": "v0.5.5-spdev.5", "isPrerelease": True,
            "isDraft": False, "targetCommitish": SHA_A, "body": "", "url": "https://example/rel",
            "assets": [{"name": "kimipocket-0.5.5-spdev.5.apk", "size": 4}, {"name": "kimipocket.apk", "size": 4}],
        }
        self.latest = latest or {"tag_name": "v0.5.1", "prerelease": False, "draft": False}
        self.verify_rc = verify_rc
        self.calls = []

    def __call__(self, cmd, cwd=None):
        self.calls.append(cmd)
        if cmd[:2] == ["git", "rev-parse"]:
            return 0, SHA_A + "\n", ""
        if cmd[:2] == ["git", "show"]:
            spec = cmd[2]
            if spec in self.git_files:
                return 0, self.git_files[spec], ""
            return 1, "", "not found"
        if cmd[:3] == ["gh", "pr", "view"]:
            return 0, json.dumps(self.pr), ""
        if cmd[:3] == ["gh", "release", "view"]:
            return 0, json.dumps(self.release), ""
        if cmd[:2] == ["gh", "api"]:
            return 0, json.dumps(self.latest), ""
        if cmd and cmd[0] == "bash":
            return self.verify_rc, "verify-assets ok", ""
        return 1, "", f"unexpected command {cmd}"


class VerifyReleaseTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        (self.root / "android/app/src/main/assets").mkdir(parents=True)
        (self.root / "runtime").mkdir(parents=True)
        (self.root / "android/app/build.gradle.kts").write_text(
            'android {\n  defaultConfig {\n    versionCode = 16\n    versionName = "0.5.5-spdev.5"\n  }\n}\n',
            encoding="utf-8",
        )
        manifest = b"<hash>  runtime.pkg\n<hash2>  kimihome.pkg\n"
        (self.root / "runtime/runtime.sha256").write_bytes(manifest)
        (self.root / "android/app/src/main/assets/runtime.sha256").write_bytes(manifest)
        (self.root / "android/app/src/main/assets/runtime.pkg").write_bytes(b"pkg")
        (self.root / "android/app/src/main/assets/kimihome.pkg").write_bytes(b"seed")
        self.apk = self.root / "kimipocket-0.5.5-spdev.5.apk"
        self.apk.write_bytes(b"apk!")
        import hashlib
        self.apk_sha = hashlib.sha256(b"apk!").hexdigest()
        self.notes = self.root / "notes.md"
        self.good_notes = (
            "[apk底层更新-只能从更新升级]\n"
            "v0.5.5-spdev.5 预发布\n"
            f"预发布直接构建自分支 commit {SHA_A}，对应 PR #35 待合入\n"
            f"APK SHA-256: {self.apk_sha}\n"
        )
        self.notes.write_text(self.good_notes, encoding="utf-8")

    def tearDown(self):
        self.tmp.cleanup()

    def args(self, **kw):
        ns = vr.argparse.Namespace(
            root=str(self.root), gradle_file="android/app/build.gradle.kts",
            tag="v0.5.5-spdev.5", base_ref="v0.5.5-spdev.4",
            pr_title=None, pr=35, pr_repo="yang12535/kimipocket",
            expected_pr_base="fix/wechat-attachment-index",
            commit=SHA_A, notes=str(self.notes), apk=str(self.apk),
            apk_sha256=None, require_assets=True, online=True, json_out=None,
        )
        for k, v in kw.items():
            setattr(ns, k, v)
        return ns

    def runner(self, **kw):
        git_files = {"v0.5.5-spdev.4:android/app/build.gradle.kts":
                     'versionCode = 15\nversionName = "0.5.5-spdev.4"\n'}
        git_files.update(kw.pop("git_files", {}))
        return FakeRunner(git_files=git_files, **kw)

    def check_names(self, res):
        return {c["name"]: c["ok"] for c in res["checks"]}

    def test_manual_ci_suffix_preserves_source_version(self):
        gradle = """
            versionCode = 18
            versionName = "0.6.0"
            providers.gradleProperty("kimipocketCiBuild").orNull?.let { buildNumber ->
                versionName = "${versionName}+ci.$buildNumber"
            }
        """
        self.assertEqual(vr.parse_gradle_versions(gradle), (18, "0.6.0"))

    def test_rejects_missing_or_ambiguous_source_version(self):
        for names in [
            ['${versionName}+ci.$buildNumber'],
            ['0.6.0', '0.6.1'],
            ['0.6.0', '${versionName}+ci.$buildNumber'],
            ['0.6.0', '${versionName}+unexpected.$buildNumber'],
            ['0.6.0', '${versionName}+ci.$buildNumber', '0.6.1'],
        ]:
            with self.subTest(names=names), self.assertRaises(ValueError):
                vr.parse_gradle_versions("versionCode = 18\n" + "".join(
                    f'versionName = "{name}"\n' for name in names))

    def test_all_green_offline_and_online(self):
        r = self.runner()
        r.release["body"] = self.good_notes
        res = vr.check_release(self.args(), runner=r)
        self.assertTrue(res["ok"], [c for c in res["checks"] if not c["ok"]])
        self.assertEqual(res["versionName"], "0.5.5-spdev.5")
        self.assertEqual(res["versionCode"], 16)

    def test_rejects_wrong_tag(self):
        res = vr.check_release(self.args(tag="v0.5.5-spdev.4"), runner=self.runner())
        self.assertFalse(res["ok"])
        self.assertFalse(self.check_names(res)["tag_matches_version_name"])

    def test_rejects_pr_title_with_other_spdev_or_missing_current(self):
        for title in ("v0.5.5-spdev.4：旧标题", "v0.5.5-spdev.5 与 v0.5.5-spdev.4",
                      "普通标题", "v0.5.5-spdev.50"):
            r = self.runner(pr={"number": 35, "title": title, "state": "OPEN",
                               "baseRefName": "fix/wechat-attachment-index"})
            res = vr.check_release(self.args(), runner=r)
            self.assertFalse(self.check_names(res)["pr_title_version_consistent"], title)

    def test_pr_title_flag_direct(self):
        r = self.runner()
        r.release["body"] = self.good_notes
        res = vr.check_release(self.args(pr=None, pr_title="v0.5.5-spdev.5：标题"), runner=r)
        self.assertTrue(res["ok"], [c for c in res["checks"] if not c["ok"]])

    def test_rejects_non_monotonic_version_code(self):
        r = self.runner(git_files={"v0.5.5-spdev.4:android/app/build.gradle.kts":
                                  'versionCode = 16\nversionName = "0.5.5-spdev.4"\n'})
        res = vr.check_release(self.args(), runner=r)
        self.assertFalse(self.check_names(res)["version_code_monotonic"])

    def test_rejects_manifest_mismatch_and_bad_assets(self):
        (self.root / "android/app/src/main/assets/runtime.sha256").write_bytes(b"different")
        res = vr.check_release(self.args(), runner=self.runner(verify_rc=1))
        names = self.check_names(res)
        self.assertFalse(names["runtime_sha256_manifests_identical"])
        self.assertFalse(names["verify_assets_script"])

    def test_rejects_misleading_merge_and_missing_provenance(self):
        bad = self.good_notes.replace("对应 PR #35 待合入", "已合并 PR #35").replace("预发布直接构建自分支 commit", "构建自")
        self.notes.write_text(bad, encoding="utf-8")
        res = vr.check_release(self.args(online=False), runner=self.runner())
        names = self.check_names(res)
        self.assertFalse(names["notes_no_misleading_merge_claim"])
        self.assertFalse(names["notes_prerelease_provenance"])

    def test_rejects_notes_missing_label_or_hash(self):
        self.notes.write_text(f"{SHA_A} {self.apk_sha}\n", encoding="utf-8")
        res = vr.check_release(self.args(online=False), runner=self.runner())
        names = self.check_names(res)
        self.assertFalse(names["notes_leading_label"])
        self.assertFalse(names["notes_contains_version"])

    def test_online_detects_stable_latest_moved_to_prerelease(self):
        r = self.runner(latest={"tag_name": "v0.5.5-spdev.5", "prerelease": True, "draft": False})
        r.release["body"] = self.good_notes
        res = vr.check_release(self.args(), runner=r)
        self.assertFalse(self.check_names(res)["online_latest_stable_unchanged"])

    def test_online_detects_draft_or_stable_flag_error(self):
        r = self.runner()
        r.release["isPrerelease"] = False
        r.release["body"] = self.good_notes
        res = vr.check_release(self.args(), runner=r)
        self.assertFalse(self.check_names(res)["online_prerelease_flags"])

    def test_verify_assets_not_required_when_missing(self):
        (self.root / "android/app/src/main/assets/runtime.pkg").unlink()
        (self.root / "android/app/src/main/assets/kimihome.pkg").unlink()
        r = self.runner()
        r.release["body"] = self.good_notes
        res = vr.check_release(self.args(require_assets=False), runner=r)
        self.assertNotIn("verify_assets_script", self.check_names(res))
        self.assertTrue(res["ok"], [c for c in res["checks"] if not c["ok"]])


if __name__ == "__main__":
    unittest.main(verbosity=2)
