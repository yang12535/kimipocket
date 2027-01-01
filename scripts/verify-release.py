#!/usr/bin/env python3
"""发布一致性自检：核对 versionName/versionCode、PR 标题、tag、commit、资产与 Release Notes。

纯 Python 标准库实现；离线检查不访问网络，--online 时通过 gh 核对远端 Release / Latest / tag。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import subprocess
import sys
from pathlib import Path

VERSION_CODE_RE = re.compile(r"^\s*versionCode\s*=\s*(\d+)\s*$", re.MULTILINE)
VERSION_NAME_RE = re.compile(r'^\s*versionName\s*=\s*"([^"]+)"\s*$', re.MULTILINE)
SPDEV_RE = re.compile(r"(?<![0-9.])\d+\.\d+\.\d+-spdev(?:\.\d+)?(?![0-9.])")
LABEL_RE = re.compile(r"^\[[^\]\r\n]+\]")
MISLEADING_MERGE_RE = re.compile(r"已合并\s*PR\s*#?\d*|merged\s+PR\s*#?\d*", re.IGNORECASE)


def default_runner(cmd, cwd=None):
    p = subprocess.run(cmd, cwd=str(cwd) if cwd else None, capture_output=True, text=True)
    return p.returncode, p.stdout, p.stderr


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def parse_gradle_versions(text: str):
    vc = VERSION_CODE_RE.findall(text)
    vn = VERSION_NAME_RE.findall(text)
    # 手动 CI 只给源码版本追加构建号。仅识别这一种后缀，其他重复赋值仍报错。
    if vn[1:] == ['${versionName}+ci.$buildNumber'] and 'providers.gradleProperty("kimipocketCiBuild")' in text:
        vn = vn[:1]
    if len(vc) != 1 or len(vn) != 1 or "$" in vn[0]:
        raise ValueError(f"expected exactly one versionCode/versionName, got {vc} / {vn}")
    return int(vc[0]), vn[0]


def parse_sha256_manifest(text: str) -> dict:
    out = {}
    for line in text.splitlines():
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split()
        if len(parts) >= 2 and re.fullmatch(r"[0-9a-fA-F]{64}", parts[0]):
            name = parts[-1].lstrip("*")
            out[name] = parts[0].lower()
    return out


def fetch_pr(pr_number: int, pr_repo: str, runner) -> dict:
    rc, out, err = runner([
        "gh", "pr", "view", str(pr_number), "-R", pr_repo,
        "--json", "number,title,body,headRefName,headRefOid,baseRefName,state,url",
    ])
    if rc != 0:
        raise RuntimeError(f"gh pr view {pr_number} failed ({rc}): {err.strip() or out.strip()}")
    return json.loads(out)


def check_release(args, runner=default_runner) -> dict:
    root = Path(args.root).resolve()
    checks = []

    def record(name: str, ok: bool, detail: str):
        checks.append({"name": name, "ok": bool(ok), "detail": detail})

    gradle_rel = args.gradle_file
    gradle_path = root / gradle_rel
    try:
        version_code, version_name = parse_gradle_versions(gradle_path.read_text(encoding="utf-8"))
        record("gradle_version_parse", True, f"versionName={version_name}, versionCode={version_code}")
    except Exception as e:
        record("gradle_version_parse", False, str(e))
        version_code, version_name = None, None

    commit = args.commit
    if not commit:
        rc, out, err = runner(["git", "rev-parse", "HEAD"], cwd=root)
        if rc == 0:
            commit = out.strip()
    if commit:
        rc, out, _ = runner(["git", "rev-parse", f"{commit}^{{commit}}"], cwd=root)
        if rc == 0:
            commit = out.strip()
    record("commit_resolved", bool(commit and re.fullmatch(r"[0-9a-f]{40}", commit)), f"commit={commit}")

    if version_name:
        expected_tag = f"v{version_name}"
        record("tag_matches_version_name", args.tag == expected_tag,
               f"tag={args.tag} expected={expected_tag}")

    pr_title = args.pr_title
    pr_data = None
    if args.pr is not None:
        try:
            pr_data = fetch_pr(args.pr, args.pr_repo, runner)
            pr_title = pr_data.get("title", "")
            record("pr_fetched", True, f"PR #{args.pr} state={pr_data.get('state')} url={pr_data.get('url')}")
            if args.expected_pr_base and pr_data.get("baseRefName") != args.expected_pr_base:
                record("pr_base_branch", False,
                       f"base={pr_data.get('baseRefName')} expected={args.expected_pr_base}")
        except Exception as e:
            record("pr_fetched", False, str(e))
    if pr_title is not None and version_name:
        found = set(SPDEV_RE.findall(pr_title))
        ok = version_name in pr_title and found <= {version_name}
        record("pr_title_version_consistent", ok,
               f"title={pr_title!r}, spdev_versions={sorted(found)}")

    if args.base_ref and version_code is not None:
        rc, out, err = runner(["git", "show", f"{args.base_ref}:{gradle_rel}"], cwd=root)
        if rc != 0:
            record("version_code_monotonic", False, f"git show {args.base_ref}:{gradle_rel} failed: {err.strip()}")
        else:
            try:
                base_vc, base_vn = parse_gradle_versions(out)
                record("version_code_monotonic", version_code > base_vc,
                       f"current {version_code} > {args.base_ref}({base_vn}) {base_vc}: {version_code > base_vc}")
            except Exception as e:
                record("version_code_monotonic", False, str(e))

    manifest_repo = root / "runtime/runtime.sha256"
    manifest_assets = root / "android/app/src/main/assets/runtime.sha256"
    assets_dir = root / "android/app/src/main/assets"
    if manifest_repo.is_file() and manifest_assets.is_file():
        same = manifest_repo.read_bytes() == manifest_assets.read_bytes()
        record("runtime_sha256_manifests_identical", same, "runtime/runtime.sha256 vs APK assets/runtime.sha256")
        if args.require_assets or (assets_dir / "runtime.pkg").exists() or (assets_dir / "kimihome.pkg").exists() or (assets_dir / "engine.pkg").exists():
            rc, out, err = runner([
                "bash", str(root / "runtime/verify-assets.sh"),
                str(assets_dir), str(manifest_repo),
            ], cwd=root)
            record("verify_assets_script", rc == 0, (out + err).strip()[-600:])
    else:
        record("runtime_sha256_manifests_identical", False, "missing runtime.sha256 manifest")

    apk_path = Path(args.apk).resolve() if args.apk else None
    apk_sha = args.apk_sha256.lower() if args.apk_sha256 else None
    if apk_path:
        if apk_path.is_file():
            actual = sha256_file(apk_path)
            if apk_sha:
                record("apk_sha256_matches", actual == apk_sha, f"{actual} vs {apk_sha}")
            apk_sha = actual
            record("apk_file_present", True, f"{apk_path.name} bytes={apk_path.stat().st_size} sha256={apk_sha}")
        else:
            record("apk_file_present", False, f"missing {apk_path}")

    if args.notes:
        notes_path = Path(args.notes)
        if not notes_path.is_file():
            record("notes_present", False, f"missing {notes_path}")
        else:
            notes = notes_path.read_text(encoding="utf-8")
            first_line = next((ln.strip() for ln in notes.splitlines() if ln.strip()), "")
            record("notes_leading_label", bool(LABEL_RE.match(first_line)), f"first_line={first_line[:60]!r}")
            if version_name:
                record("notes_contains_version", version_name in notes, f"versionName {version_name} in notes: {version_name in notes}")
            if commit:
                record("notes_contains_commit", commit in notes, f"commit {commit[:12]} in notes: {commit in notes}")
            if apk_sha:
                record("notes_contains_apk_sha256", apk_sha in notes, f"apk sha256 in notes: {apk_sha in notes}")
            mm = MISLEADING_MERGE_RE.search(notes)
            record("notes_no_misleading_merge_claim", mm is None, f"match={mm.group(0) if mm else None}")
            if version_name and "-spdev" in version_name:
                has_prov = "预发布直接构建自分支 commit" in notes and "待合入" in notes
                record("notes_prerelease_provenance", has_prov, "contains '预发布直接构建自分支 commit' and '待合入'")

    if args.online:
        if not args.tag:
            record("online_release_view", False, "--online requires --tag")
        else:
            rc, out, err = runner([
                "gh", "release", "view", args.tag, "-R", args.pr_repo,
                "--json", "tagName,name,isPrerelease,isDraft,targetCommitish,body,url,assets",
            ])
            if rc != 0:
                record("online_release_view", False, err.strip() or out.strip())
            else:
                rel = json.loads(out)
                record("online_prerelease_flags",
                       rel.get("isPrerelease") is True and rel.get("isDraft") is False,
                       f"isPrerelease={rel.get('isPrerelease')} isDraft={rel.get('isDraft')}")
                record("online_tag_name", rel.get("tagName") == args.tag, f"tagName={rel.get('tagName')}")
                if commit:
                    record("online_target_commit", rel.get("targetCommitish") == commit,
                           f"targetCommitish={rel.get('targetCommitish')} commit={commit}")
                body = rel.get("body") or ""
                mm = MISLEADING_MERGE_RE.search(body)
                record("online_body_no_misleading_merge", mm is None, f"match={mm.group(0) if mm else None}")
                if version_name:
                    record("online_body_version", version_name in body, f"{version_name} in remote body")
                if commit:
                    record("online_body_commit", commit in body, f"commit in remote body: {commit in body}")
                if apk_sha:
                    record("online_body_apk_sha256", apk_sha in body, f"apk sha256 in remote body: {apk_sha in body}")
                if args.apk and apk_path and apk_path.is_file():
                    names = {a.get("name"): a for a in rel.get("assets", [])}
                    record("online_has_versioned_and_stable_apk",
                           apk_path.name in names and "kimipocket.apk" in names,
                           f"asset count={len(names)}, has versioned={apk_path.name in names}, stable={'kimipocket.apk' in names}")
                    expected_sizes = {}
                    for a in rel.get("assets", []):
                        expected_sizes[a["name"]] = a.get("size")
                    local_size = apk_path.stat().st_size
                    if apk_path.name in expected_sizes:
                        record("online_apk_size_match", expected_sizes[apk_path.name] == local_size,
                               f"remote={expected_sizes[apk_path.name]} local={local_size}")

            rc, out, err = runner(["gh", "api", f"repos/{args.pr_repo}/releases/latest"])
            if rc != 0:
                record("online_latest_stable_unchanged", False, err.strip() or out.strip())
            else:
                latest = json.loads(out)
                ok = (latest.get("prerelease") is False and latest.get("draft") is False
                      and latest.get("tag_name") != args.tag)
                record("online_latest_stable_unchanged", ok,
                       f"latest tag={latest.get('tag_name')} prerelease={latest.get('prerelease')}")

            if args.tag:
                rc, out, _ = runner(["git", "rev-parse", f"{args.tag}^{{commit}}"], cwd=root)
                if rc == 0 and commit:
                    record("local_tag_points_to_commit", out.strip() == commit,
                           f"local {args.tag}^{{commit}}={out.strip()}")

    ok_all = all(c["ok"] for c in checks)
    return {
        "ok": ok_all,
        "versionName": version_name,
        "versionCode": version_code,
        "commit": commit,
        "tag": args.tag,
        "apkSha256": apk_sha,
        "checks": checks,
    }


def main(argv=None):
    repo_default = Path(__file__).resolve().parents[1]
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--root", default=str(repo_default))
    ap.add_argument("--gradle-file", default="android/app/build.gradle.kts")
    ap.add_argument("--tag", required=True, help="发布 tag，如 v0.5.5-spdev.5")
    ap.add_argument("--base-ref", help="上一版本 tag/ref（核对 versionCode 单调递增），如 v0.5.5-spdev.4")
    g = ap.add_mutually_exclusive_group(required=True)
    g.add_argument("--pr-title", help="直接传入 PR 标题文本")
    g.add_argument("--pr", type=int, help="PR 编号（通过 gh 拉取标题等元数据）")
    ap.add_argument("--pr-repo", default="yang12535/kimipocket")
    ap.add_argument("--expected-pr-base", help="可选：核对 PR base 分支名")
    ap.add_argument("--commit", help="期望的构建 commit SHA（默认 git rev-parse HEAD）")
    ap.add_argument("--notes", help="Release Notes 文件路径")
    ap.add_argument("--apk", help="APK 文件路径（计算 SHA-256 与大小）")
    ap.add_argument("--apk-sha256", help="已知 APK SHA-256（不传 --apk 时用于 notes 核对）")
    ap.add_argument("--require-assets", action="store_true", help="强制要求 runtime.pkg/kimihome.pkg/engine.pkg 存在并通过校验")
    ap.add_argument("--online", action="store_true", help="通过 gh 核对远端 Release prerelease/Latest/正文/target")
    ap.add_argument("--json-out", help="将 JSON 结果写入指定文件")
    args = ap.parse_args(argv)

    result = check_release(args)
    for c in result["checks"]:
        print(f"[{'PASS' if c['ok'] else 'FAIL'}] {c['name']}: {c['detail']}")
    print(f"OVERALL: {'PASS' if result['ok'] else 'FAIL'} ({sum(1 for c in result['checks'] if c['ok'])}/{len(result['checks'])})")
    if args.json_out:
        Path(args.json_out).write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    return 0 if result["ok"] else 1


if __name__ == "__main__":
    sys.exit(main())
