"""Stage signed dev builds and render the CI page (latest + history + raw PR/commit records).

Runs in the Pages workflow on GitHub-hosted runners with GH_TOKEN set. Only reads public
build metadata and signed artifacts; never executes anything from an artifact or PR body.
"""
import hashlib
import html
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import time
from datetime import datetime, timedelta, timezone
import zipfile

REPO = os.environ.get("GITHUB_REPOSITORY", "yang12535/kimipocket")
if not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", REPO):
    raise ValueError("Invalid GITHUB_REPOSITORY")

SITE = Path("site/ci")
URL = "https://github.com/" + REPO
CERT = os.getenv("EXPECTED_CERT") or "541e2a1f2bf4ba86a12a2aaa2f0aee3684e79a689378ff8aea35c7469ba10d51"
PAGES_BASE_URL = os.getenv("PAGES_CI_BASE_URL", "https://yang12535.github.io/kimipocket/ci").rstrip("/")

# GitHub Pages recommends keeping the published site under 1 GB; an APK here is ~90 MiB.
MAX_HISTORY = min(50, max(1, int(os.getenv("CI_HISTORY_LIMIT", "20"))))
MAX_HOSTED_APKS = min(10, max(1, int(os.getenv("CI_HOSTED_APK_LIMIT", "8"))))
MAX_HOSTED_BYTES = int(os.getenv("CI_HOSTED_BYTES_BUDGET", str(780 * 1024 * 1024)))
MAX_ARTIFACT_APK_BYTES = 600 * 1024 * 1024

DESCRIPTION_MAX_CHARS = 2000
PR_TITLE_MAX_CHARS = 500
PR_BODY_MAX_CHARS = 20000
COMMIT_MSG_MAX_CHARS = 8000
MAX_COMPARE_COMMITS = 250
MAX_PR_LOOKUP_COMMITS = 15

CST8 = timezone(timedelta(hours=8), "UTC+8")
MERGE_PR_RE = re.compile(r"^Merge pull request #(\d+)\b")
class HistoryPreservationError(RuntimeError):
    """Raised when publishing would drop a previously hosted APK we failed to recover."""


MERGE_ANY_RE = re.compile(r"^Merge (?:pull request|branch)\b")
VERSION_CI_RE = re.compile(r"\d+\.\d+\.\d+(?:-[\w.-]+)?\+ci\.\d+")


def find_tool(name):
    home = Path(os.environ.get("ANDROID_HOME", "/usr/local/lib/android/sdk"))
    preferred = home / "build-tools" / "35.0.0" / name
    if preferred.is_file():
        return str(preferred)
    candidates = sorted((home / "build-tools").glob(f"*/{name}"), reverse=True)
    if candidates:
        return str(candidates[0])
    return str(preferred)


def clean_text(value, limit):
    if not isinstance(value, str):
        return ""
    text = value.replace("\r\n", "\n").replace("\r", "\n")
    # Keep normal Unicode text and line/tab whitespace; drop C0/C1/DEL control characters.
    text = "".join(ch for ch in text if ch in ("\n", "\t") or (ord(ch) >= 32 and not (0x7F <= ord(ch) <= 0x9F)))
    return text.strip()[:limit]


def esc(value):
    return html.escape(value if isinstance(value, str) else str(value), quote=True)


def is_sha(value):
    return isinstance(value, str) and re.fullmatch(r"[0-9a-f]{40}", value) is not None


def is_sha256(value):
    return isinstance(value, str) and re.fullmatch(r"[0-9a-f]{64}", value) is not None


def as_int(value, default=0):
    try:
        if isinstance(value, bool):
            return default
        return int(value)
    except (TypeError, ValueError):
        return default


def digest(apk):
    with open(apk, "rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def gh_json(args, timeout=60):
    out = subprocess.run(["gh", "api", *args], check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=timeout)
    return json.loads(out.stdout.decode("utf-8"))


def actions_api(path):
    return gh_json([f"repos/{REPO}/actions/{path}"])


def repo_api(path):
    return gh_json([f"repos/{REPO}/{path}"])


def curl_download(url, dest, timeout=240):
    """Download to a sibling temp file first and atomically replace dest on success.

    Keeps any existing APK intact on partial transfer failure and prevents clobbering a
    local HTTP server's source file mid-read.
    """
    dest = Path(dest)
    dest.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp_name = tempfile.mkstemp(prefix=dest.name + ".part-", dir=str(dest.parent))
    os.close(fd)
    tmp = Path(tmp_name)
    try:
        subprocess.run(
            ["curl", "-q", "-fsSL", "--retry", "3", "--retry-delay", "2", "--connect-timeout", "15", "--max-time", str(timeout), "-o", str(tmp), url],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.PIPE,
        )
        os.replace(tmp, dest)
    finally:
        if tmp.exists():
            tmp.unlink()



def curl_text(url, max_bytes=12 * 1024 * 1024):
    proc = subprocess.run(
        ["curl", "-q", "-fsSL", "--connect-timeout", "10", "--max-time", "20", url],
        check=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )
    data = proc.stdout
    if len(data) > max_bytes:
        raise ValueError("Remote JSON too large")
    return data.decode("utf-8")


def fetch_http_status(url, timeout=25):
    """Fetch URL to a temp file; return (http_status_int, body_text_or_None). Never raises for HTTP errors."""
    with tempfile.TemporaryDirectory() as tmp:
        out_file = Path(tmp) / "body"
        proc = subprocess.run(
            ["curl", "-q", "-sSL", "--connect-timeout", "10", "--max-time", str(timeout), "-o", str(out_file), "-w", "%{http_code}", url],
            check=False,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )
        code_str = proc.stdout.decode("ascii", errors="replace").strip()
        code = int(code_str) if code_str.isdigit() else 0
        if proc.returncode != 0:
            return (code or 0, None)
        if code == 200:
            data = out_file.read_bytes() if out_file.exists() else b""
            if len(data) > 12 * 1024 * 1024:
                return (200, None)
            return (200, data.decode("utf-8", errors="strict"))
        return (code, None)


def load_previous_cache(retries=3):
    """Read our own previously deployed history.json; validate every field defensively.

    Returns (cache, trusted). HTTP 404 means a genuine first deploy (trusted empty cache).
    Network errors / 5xx / malformed JSON return trusted=False so main() refuses to
    overwrite the live Pages site with a potentially incomplete history.
    """
    url = f"{PAGES_BASE_URL}/history.json"
    last_reason = "unknown"
    for attempt in range(max(1, retries)):
        try:
            code, text = fetch_http_status(url)
        except Exception as exc:
            code, text, last_reason = 0, None, str(exc)
        if code == 404:
            print("No previous history.json on Pages (HTTP 404); starting fresh history cache")
            return {}, True
        if code == 200 and text is not None:
            try:
                raw = json.loads(text)
                if not isinstance(raw, dict) or raw.get("schema") != 1 or not isinstance(raw.get("builds"), list):
                    raise ValueError("unexpected history.json schema")
                cache = {}
                for item in raw["builds"][:MAX_HISTORY * 2]:
                    clean = sanitize_cached_entry(item)
                    if clean is not None:
                        cache[(clean["run_id"], clean["run_attempt"])] = clean
                return cache, True
            except Exception as exc:
                last_reason = f"invalid JSON: {exc}"
        else:
            last_reason = f"HTTP {code}"
        if attempt + 1 < max(1, retries):
            time.sleep(3)
    print(f"Previous history.json unavailable ({last_reason}) after {max(1, retries)} attempts")
    return {}, False


def sanitize_cached_entry(item):
    if not isinstance(item, dict):
        return None
    run_id, run_number, run_attempt = as_int(item.get("run_id")), as_int(item.get("run_number")), as_int(item.get("run_attempt"))
    sha = item.get("sha")
    if run_id <= 0 or run_number <= 0 or run_attempt <= 0 or not is_sha(sha):
        return None
    sha256 = item.get("sha256") if is_sha256(item.get("sha256")) else ""
    prs = []
    for pr in item.get("prs") if isinstance(item.get("prs"), list) else []:
        if not isinstance(pr, dict):
            continue
        num = as_int(pr.get("number"))
        if num <= 0:
            continue
        prs.append({"number": num, "title": clean_text(pr.get("title"), PR_TITLE_MAX_CHARS), "body": clean_text(pr.get("body"), PR_BODY_MAX_CHARS)})
    commits = []
    for c in item.get("commits") if isinstance(item.get("commits"), list) else []:
        if not isinstance(c, dict) or not is_sha(c.get("sha")):
            continue
        msg = clean_text(c.get("message"), COMMIT_MSG_MAX_CHARS)
        if msg:
            commits.append({"sha": c["sha"], "message": msg})
    version = clean_text(item.get("version"), 80)
    if not VERSION_CI_RE.fullmatch(version):
        version = ""
    prev_run_id = item.get("prev_run_id")
    prev_run_id = as_int(prev_run_id) if prev_run_id is not None else None
    if prev_run_id is not None and prev_run_id <= 0:
        prev_run_id = None
    return {
        "run_id": run_id,
        "run_number": run_number,
        "run_attempt": run_attempt,
        "sha": sha,
        "version": version,
        "created_at": clean_text(item.get("created_at"), 40),
        "description": clean_text(item.get("description"), DESCRIPTION_MAX_CHARS),
        "size_bytes": max(0, as_int(item.get("size_bytes"))),
        "sha256": sha256,
        "apk_hosted": bool(item.get("apk_hosted")) and bool(sha256),
        "prev_run_id": prev_run_id,
        "base_sha": item.get("base_sha") if is_sha(item.get("base_sha")) else "",
        "base_label": clean_text(item.get("base_label"), 40),
        "total_commits": max(0, as_int(item.get("total_commits"))),
        "merge_commits": max(0, as_int(item.get("merge_commits"))),
        "same_as_prev": bool(item.get("same_as_prev")),
        "compare_error": bool(item.get("compare_error")),
        "prs": prs,
        "commits": commits,
    }


_merged_pr_index = None


def load_merged_pr_index():
    """Map merge/squash commit SHA -> PR info via one GraphQL request (best effort)."""
    global _merged_pr_index
    if _merged_pr_index is not None:
        return _merged_pr_index
    _merged_pr_index = {}
    query = """
query($owner: String!, $name: String!) {
  repository(owner: $owner, name: $name) {
    pullRequests(last: 100, states: MERGED, baseRefName: "dev") {
      nodes { number title body mergeCommit { oid } }
    }
  }
}
"""
    owner, name = REPO.split("/", 1)
    try:
        out = subprocess.run(
            ["gh", "api", "graphql", "-f", f"query={query}", "-f", f"owner={owner}", "-f", f"name={name}"],
            check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=60,
        )
        nodes = json.loads(out.stdout.decode("utf-8"))["data"]["repository"]["pullRequests"]["nodes"]
        for node in nodes or []:
            if not isinstance(node, dict) or not isinstance(node.get("mergeCommit"), dict):
                continue
            oid = (node["mergeCommit"].get("oid") or "").lower()
            num = as_int(node.get("number"))
            if is_sha(oid) and num > 0:
                _merged_pr_index[oid] = {
                    "number": num,
                    "title": clean_text(node.get("title"), PR_TITLE_MAX_CHARS),
                    "body": clean_text(node.get("body"), PR_BODY_MAX_CHARS),
                }
    except Exception as exc:
        print(f"GraphQL merged PR lookup skipped: {exc}")
    return _merged_pr_index


_pr_cache = {}


def fetch_pr(number):
    if number in _pr_cache:
        return _pr_cache[number]
    try:
        pr = repo_api(f"pulls/{int(number)}")
        info = {
            "number": int(pr["number"]),
            "title": clean_text(pr.get("title"), PR_TITLE_MAX_CHARS),
            "body": clean_text(pr.get("body"), PR_BODY_MAX_CHARS),
        }
        if info["number"] > 0:
            _pr_cache[number] = info
            return info
    except Exception as exc:
        print(f"PR #{number} fetch failed: {exc}")
    return None


def compute_changes(run, prev_run):
    head_sha = run["head_sha"]
    prev_id = int(prev_run["id"]) if prev_run else None
    base_ref = prev_run["head_sha"] if prev_run else "master"
    base_label = f"CI #{as_int(prev_run['run_number'])}" if prev_run else "master"
    result = {
        "prev_run_id": prev_id,
        "base_sha": base_ref if is_sha(base_ref) else "",
        "base_label": base_label,
        "total_commits": 0,
        "merge_commits": 0,
        "same_as_prev": False,
        "compare_error": False,
        "prs": [],
        "commits": [],
    }
    try:
        compare = repo_api(f"compare/{base_ref}...{head_sha}")
    except Exception as exc:
        print(f"Compare {base_ref}...{head_sha[:8]} failed: {exc}")
        result["compare_error"] = True
        return result

    merge_base = (compare.get("merge_base_commit") or {}).get("sha")
    if is_sha(merge_base):
        result["base_sha"] = merge_base
    raw_commits = compare.get("commits") or []
    total = as_int(compare.get("total_commits"), len(raw_commits))
    result["total_commits"] = max(0, total)
    result["same_as_prev"] = prev_id is not None and total == 0

    seen_pr = set()
    pr_order = []
    merge_titles = {}
    commits_all = []
    non_merge_lookup = {}

    def add_pr(num):
        num = as_int(num)
        if num > 0 and num not in seen_pr:
            seen_pr.add(num)
            pr_order.append(num)

    for c in raw_commits[:MAX_COMPARE_COMMITS]:
        if not isinstance(c, dict) or not is_sha(c.get("sha")):
            continue
        sha = c["sha"]
        msg = clean_text((c.get("commit") or {}).get("message"), COMMIT_MSG_MAX_CHARS)
        if not msg:
            continue
        commits_all.append({"sha": sha, "message": msg})
        m = MERGE_PR_RE.match(msg)
        if m:
            num = int(m.group(1))
            add_pr(num)
            body_line = first_subject_after_merge_header(msg)
            if body_line:
                merge_titles[num] = body_line
        elif not MERGE_ANY_RE.match(msg):
            matched = load_merged_pr_index().get(sha)
            if matched:
                add_pr(matched["number"])
            else:
                non_merge_lookup[sha] = msg

    # Commits pushed directly or squash-merged outside the recent-100 window.
    lookup_left = MAX_PR_LOOKUP_COMMITS
    for sha in list(non_merge_lookup):
        if lookup_left <= 0:
            break
        lookup_left -= 1
        try:
            prs = repo_api(f"commits/{sha}/pulls")
        except Exception as exc:
            print(f"Associated PR lookup failed for {sha[:8]}: {exc}")
            continue
        if isinstance(prs, list):
            for pr in prs:
                if isinstance(pr, dict) and pr.get("merged_at"):
                    add_pr(pr.get("number"))

    for num in pr_order:
        info = fetch_pr(num)
        if info is None:
            info = {"number": num, "title": merge_titles.get(num, ""), "body": ""}
        if info["title"] or info["body"]:
            result["prs"].append(info)

    non_merge = [c for c in commits_all if not MERGE_ANY_RE.match(c["message"])]
    # If filtering merge commits leaves nothing, keep them so nothing is silently hidden.
    result["commits"] = non_merge if non_merge else commits_all
    result["merge_commits"] = max(0, len(commits_all) - len(result["commits"]))
    return result


def first_subject_after_merge_header(msg):
    lines = [ln.strip() for ln in msg.split("\n") if ln.strip()]
    return clean_text(lines[1], PR_TITLE_MAX_CHARS) if len(lines) > 1 else ""


def find_live_artifact(run):
    artifacts = actions_api(f"runs/{int(run['id'])}/artifacts?per_page=100")["artifacts"]
    matches = [a for a in artifacts if a["name"].startswith("signed-")
               and a["name"].endswith(f"-{int(run['run_attempt'])}") and not a["expired"]]
    if matches:
        return matches[0]
    return None


def extract_artifact(run, artifact, apk):
    with tempfile.TemporaryDirectory() as tmp:
        archive = Path(tmp) / "artifact.zip"
        with archive.open("wb") as out:
            subprocess.run(["gh", "api", f"repos/{REPO}/actions/artifacts/{int(artifact['id'])}/zip"],
                           stdout=out, check=True, timeout=600)
        with zipfile.ZipFile(archive) as z:
            # Never execute artifact content or extract paths supplied by a build.
            entries = [e for e in z.infolist() if re.fullmatch(r"kimipocket-[\w.+-]+\.apk", e.filename)]
            entry, = entries
            if entry.file_size > MAX_ARTIFACT_APK_BYTES:
                raise ValueError("APK artifact too large")
            with z.open(entry) as source, apk.open("wb") as out:
                shutil.copyfileobj(source, out)
            if z.read("SHA256SUMS").decode().strip() != f"{digest(apk)}  {entry.filename}":
                raise ValueError("Invalid APK checksum")
            info = None
            names = z.namelist()
            if "build-info.json" in names and z.getinfo("build-info.json").file_size <= 65536:
                parsed = json.loads(z.read("build-info.json").decode("utf-8"))
                if isinstance(parsed, dict):
                    info = parsed
    if info is not None:
        if as_int(info.get("run_number")) != int(run["run_number"]) or info.get("sha") != run["head_sha"]:
            raise ValueError("build-info.json does not match workflow run")
        if info.get("run_id") is not None and as_int(info.get("run_id")) != int(run["id"]):
            raise ValueError("build-info.json run_id mismatch")
    return info


def verify(apk, number):
    info = subprocess.check_output([find_tool("apksigner"), "verify", "--print-certs", str(apk)], text=True, timeout=60)
    if re.findall(r"^Signer #\d+ certificate SHA-256 digest: (\w+)$", info, re.M) != [CERT]:
        raise ValueError("Unexpected APK signer")
    manifest = subprocess.check_output([find_tool("aapt"), "dump", "badging", str(apk)], text=True, timeout=60)
    package = re.match(r"package: name='com\.kimbox' versionCode='\d+' versionName='([^']+)'", manifest)
    if not package or not re.fullmatch(r"\d+\.\d+\.\d+(?:-[\w.-]+)?\+ci\." + str(number), package[1]):
        raise ValueError("Unexpected package or build number")
    return package[1]


def verify_and_hash(apk, number, expected_sha256=""):
    version = verify(apk, number)
    sha256 = digest(apk)
    if expected_sha256 and sha256 != expected_sha256:
        raise ValueError("APK sha256 does not match recorded history")
    return {
        "version": version,
        "sha256": sha256,
        "size_bytes": Path(apk).stat().st_size,
        "description": "",
    }


def copy_into_site(src, dest):
    """Move an already-verified APK from temp space into site/ atomically."""
    dest = Path(dest)
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp_dest = dest.with_name(dest.name + ".copying")
    try:
        shutil.copyfile(src, tmp_dest)
        os.replace(tmp_dest, dest)
    finally:
        if tmp_dest.exists():
            tmp_dest.unlink()


def stage_latest(run, tmp_root, cached):
    """Fetch & verify the latest APK into tmp_root (outside site/). Never touches site/ here."""
    number = int(run["run_number"])
    tmp_apk = Path(tmp_root) / "latest-kimipocket.apk"
    artifact = find_live_artifact(run)
    if artifact is not None:
        info = extract_artifact(run, artifact, tmp_apk)
        meta = verify_and_hash(tmp_apk, number)
        if info is not None and "description" in info:
            meta["description"] = clean_text(info.get("description"), DESCRIPTION_MAX_CHARS)
        elif cached is not None and cached.get("sha256") == meta["sha256"]:
            meta["description"] = cached["description"]
        return meta, tmp_apk
    # Actions artifact retention expired: fall back to the APK currently hosted on Pages.
    # verify() checks signer cert and exact +ci.<run_number> version so only this build matches.
    curl_download(f"{PAGES_BASE_URL}/kimipocket.apk", tmp_apk)
    meta = verify_and_hash(tmp_apk, number)
    if cached is not None and cached.get("sha256") == meta["sha256"]:
        meta["description"] = cached["description"]
    return meta, tmp_apk


def cached_only_meta(cached, fallback_desc=""):
    cached = cached or {}
    v = cached.get("version") or ""
    return {
        "version": v if VERSION_CI_RE.fullmatch(v) else "",
        "sha256": cached.get("sha256") if is_sha256(cached.get("sha256")) else "",
        "size_bytes": max(0, as_int(cached.get("size_bytes"))),
        "description": clean_text(cached.get("description") or fallback_desc, DESCRIPTION_MAX_CHARS),
    }


def stage_hosted_old(run, tmp_root, cached, allow_host=True, fallback_desc=""):
    """Return (meta, verified_tmp_apk_or_None) for an older build without touching site/.

    Provenance rules:
    - Only trust a Pages CDN copy when this exact (run_id, run_attempt) has a cached sha256
      that the downloaded bytes must match (so a re-run's attempt-1 file on CDN can never
      masquerade as attempt-2).
    - Without a matching cached sha256, prefer this run_attempt's live Actions artifact
      (artifact name is matched by run_attempt) to read real version & build-info.json.
    - If cached['apk_hosted'] was True, allow_host is True and neither source yields the
      verified APK, raise HistoryPreservationError so main() aborts instead of deploying
      a Pages snapshot that would permanently delete the last hosted copy.
    """
    number = int(run["run_number"])
    run_id = int(run["id"])
    cached_sha = (cached or {}).get("sha256") or ""
    cached_sha = cached_sha if is_sha256(cached_sha) else ""
    cached_desc = clean_text(((cached or {}).get("description")) or fallback_desc, DESCRIPTION_MAX_CHARS)

    if not cached_sha:
        # Unverified provenance: read live artifact for THIS run_attempt first.
        # Never guess a Pages CDN file without an exact-attempt sha256 to match.
        try:
            artifact = find_live_artifact(run)
            if artifact is not None:
                tmp_apk = Path(tmp_root) / f"build-{run_id}" / "kimipocket.apk"
                tmp_apk.parent.mkdir(parents=True, exist_ok=True)
                info = extract_artifact(run, artifact, tmp_apk)
                meta = verify_and_hash(tmp_apk, number)
                if info is not None and "description" in info:
                    meta["description"] = clean_text(info.get("description"), DESCRIPTION_MAX_CHARS)
                else:
                    meta["description"] = cached_desc
                return meta, tmp_apk
        except Exception as exc:
            print(f"CI #{number} artifact staging failed ({exc}); keeping metadata only")
        # Artifact expired/unavailable and no exact-attempt sha256: metadata only.
        return cached_only_meta(cached, fallback_desc), None

    # We have a trusted sha256 for this exact (run_id, run_attempt).
    if allow_host:
        tmp_apk = Path(tmp_root) / f"build-{run_id}" / "kimipocket.apk"
        tmp_apk.parent.mkdir(parents=True, exist_ok=True)
        cdn_errors = []
        for url in (
            f"{PAGES_BASE_URL}/builds/{run_id}/kimipocket.apk",
            f"{PAGES_BASE_URL}/kimipocket.apk",
        ):
            try:
                curl_download(url, tmp_apk)
                meta = verify_and_hash(tmp_apk, number, cached_sha)
                meta["description"] = cached_desc
                return meta, tmp_apk
            except Exception as exc:
                cdn_errors.append(str(exc))
        # Fall back to live artifact for this exact run_attempt if still available.
        try:
            artifact = find_live_artifact(run)
            if artifact is not None:
                info = extract_artifact(run, artifact, tmp_apk)
                meta = verify_and_hash(tmp_apk, number, cached_sha)
                if info is not None and "description" in info:
                    meta["description"] = clean_text(info.get("description"), DESCRIPTION_MAX_CHARS)
                else:
                    meta["description"] = cached_desc
                return meta, tmp_apk
        except Exception as exc:
            cdn_errors.append(f"artifact fallback failed: {exc}")

        if (cached or {}).get("apk_hosted"):
            raise HistoryPreservationError(
                f"CI #{number} (run {run_id}) was hosted on Pages but could not be recovered now; "
                "aborting deploy to avoid permanently deleting its last copy"
            )
        print(f"CI #{number} optional APK not recovered ({'; '.join(cdn_errors)[:200]}); keeping metadata only")

    return cached_only_meta({**(cached or {}), "description": cached_desc}), None


def select_runs():
    """Latest successful manual build per run_number on dev, newest first."""
    runs = actions_api("workflows/manual-apk.yml/runs?branch=dev&event=workflow_dispatch&status=success&per_page=50")["workflow_runs"]
    by_number = {}
    for r in runs:
        if r.get("head_branch") != "dev" or r.get("event") != "workflow_dispatch" or r.get("status") != "completed" or r.get("conclusion") != "success":
            continue
        if not is_sha(r.get("head_sha")):
            continue
        num = int(r["run_number"])
        prev = by_number.get(num)
        if prev is None or int(r["run_attempt"]) > int(prev["run_attempt"]):
            by_number[num] = r
    ordered = sorted(by_number.values(), key=lambda r: (int(r["run_number"]), int(r["id"])), reverse=True)
    return ordered[:MAX_HISTORY]


def entry_from_meta(run, meta, apk_hosted):
    return {
        "run_id": int(run["id"]),
        "run_number": int(run["run_number"]),
        "run_attempt": int(run["run_attempt"]),
        "sha": run["head_sha"],
        "version": meta.get("version") or "",
        "created_at": clean_text(run.get("created_at"), 40),
        "description": clean_text(meta.get("description"), DESCRIPTION_MAX_CHARS),
        "size_bytes": max(0, as_int(meta.get("size_bytes"))),
        "sha256": meta.get("sha256") if is_sha256(meta.get("sha256")) else "",
        "apk_hosted": bool(apk_hosted),
        "_changes": None,
        "_prev_run": None,
    }


def build_entries(selected, cache):
    """Assemble per-build metadata and stage verified APKs into SITE."""
    triples = []
    for idx, run in enumerate(selected):
        prev_run = selected[idx + 1] if idx + 1 < len(selected) else None
        cached = cache.get((int(run["id"]), int(run["run_attempt"])))
        triples.append((run, prev_run, cached))

    # For re-run attempts whose artifact already expired, previous attempt's description
    # (same workflow_dispatch inputs) is a safe fallback label.
    run_desc_by_id = {}
    for entry in sorted(cache.values(), key=lambda c: c["run_attempt"]):
        if entry["description"]:
            run_desc_by_id[entry["run_id"]] = entry["description"]

    entries = []
    hosted_count = 0
    hosted_bytes = 0

    # Stage all APK bytes in a temp directory outside site/ and only copy verified files
    # into site/ when they pass verification and fit the hosting budget.
    with tempfile.TemporaryDirectory(prefix="kimipocket-ci-stage-") as tmp_root:
        run0, _, cached0 = triples[0]
        meta0, tmp0 = stage_latest(run0, tmp_root, cached0)
        copy_into_site(tmp0, SITE / "kimipocket.apk")
        entries.append(entry_from_meta(run0, meta0, True))
        hosted_count = 1
        hosted_bytes = meta0["size_bytes"]

        for run, prev_run, cached in triples[1:]:
            run_id = int(run["id"])
            allow_host = hosted_count < MAX_HOSTED_APKS
            meta, tmp_apk = stage_hosted_old(run, tmp_root, cached, allow_host, run_desc_by_id.get(run_id, ""))
            apk_hosted = False
            apk_dest = SITE / "builds" / str(run_id) / "kimipocket.apk"
            if (tmp_apk is not None
                    and allow_host
                    and hosted_bytes + meta["size_bytes"] <= MAX_HOSTED_BYTES):
                try:
                    copy_into_site(tmp_apk, apk_dest)
                    apk_hosted = True
                    hosted_count += 1
                    hosted_bytes += meta["size_bytes"]
                except Exception as exc:
                    print(f"Copying CI #{run['run_number']} APK into site failed: {exc}")
                    apk_dest.unlink(missing_ok=True)
                    apk_hosted = False
            else:
                apk_dest.unlink(missing_ok=True)
                if apk_dest.parent != SITE:
                    try:
                        apk_dest.parent.rmdir()
                    except OSError:
                        pass
            entries.append(entry_from_meta(run, meta, apk_hosted))

        for e, (_, prev_run, _) in zip(entries, triples):
            e["_prev_run"] = prev_run

    # Compute commit/PR ranges after temp APK files are released.
    for e, (_, _, cached) in zip(entries, triples):
        expected_prev_id = int(e["_prev_run"]["id"]) if e["_prev_run"] else None
        if (cached is not None
                and not cached["compare_error"]
                and cached["prev_run_id"] == expected_prev_id):
            changes = {k: cached[k] for k in (
                "base_sha", "base_label", "total_commits", "merge_commits",
                "same_as_prev", "compare_error", "prs", "commits",
            )}
        else:
            changes = compute_changes({"id": e["run_id"], "run_number": e["run_number"], "head_sha": e["sha"]}, e["_prev_run"])
        e.update(changes)
        e["prev_run_id"] = expected_prev_id
        for k in ("_changes", "_prev_run"):
            e.pop(k, None)
    return entries


# ---------------------------------------------------------------------------
# Rendering (pure functions: entries -> HTML strings)
# ---------------------------------------------------------------------------

def chevron_svg(cls="release-chevron"):
    return (f'<svg class="{cls}" viewBox="0 0 24 24" width="18" height="18" fill="none" '
            'stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" '
            'aria-hidden="true" focusable="false"><path d="M6 9l6 6 6-6"/></svg>')


CHEVRON_SVG = chevron_svg("release-chevron")
RAW_CHEVRON_SVG = chevron_svg("ci-raw-chevron")


def format_date(iso_str):
    if not iso_str:
        return "", ""
    try:
        dt = datetime.fromisoformat(iso_str.replace("Z", "+00:00"))
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=timezone.utc)
        local = dt.astimezone(CST8)
        return iso_str, local.strftime("%Y-%m-%d %H:%M")
    except ValueError:
        return "", clean_text(iso_str, 32)


def format_size(size_bytes):
    if not size_bytes or size_bytes <= 0:
        return ""
    return f"{size_bytes / 1048576:.1f} MiB"


def display_version(entry):
    v = entry.get("version") or ""
    if VERSION_CI_RE.fullmatch(v):
        return v
    return f"CI #{int(entry['run_number'])}"


def summary_topic(entry):
    desc = entry["description"]
    if desc:
        return f'<span class="ci-topic-desc">{esc(desc)}</span>'
    prs = entry["prs"]
    if prs:
        parts = [f"PR #{p['number']}" + (f" {p['title']}" if p["title"] else "") for p in prs[:2]]
        extra = f" 等 {len(prs)} 个 PR" if len(prs) > 2 else ""
        return f'<span class="ci-topic-raw">{esc("；".join(parts) + extra)}</span>'
    commits = entry["commits"]
    if commits:
        subject = commits[0]["message"].split("\n", 1)[0]
        extra = f" 等 {len(commits)} 条提交" if len(commits) > 1 else ""
        return f'<span class="ci-topic-raw">{esc(subject + extra)}</span>'
    if entry["same_as_prev"]:
        return '<span class="ci-topic-raw">与上一个可用构建相同提交</span>'
    return '<span class="ci-topic-raw">未附构建说明</span>'


def render_raw_records(entry):
    parts = []
    prs = entry["prs"]
    commits = entry["commits"]
    total_commits = entry["total_commits"]

    if not entry["compare_error"] and total_commits == 0:
        note = "与上一个可用构建基于同一提交，没有新的提交差异（可能是重新运行构建）。"
        if entry["base_sha"] and entry["sha"]:
            parts.append(
                f'<p class="ci-empty-range">{esc(note)} '
                f'<a class="link" href="{URL}/commit/{entry["sha"]}">查看当前提交</a></p>'
            )
        else:
            parts.append(f'<p class="ci-empty-range">{esc(note)}</p>')

    if prs:
        parts.append(f'<p class="ci-raw-heading">PR 说明引用（{len(prs)}）</p>')
        parts.append('<div class="ci-quote-list">')
        for p in prs:
            url = f"{URL}/pull/{p['number']}"
            body_html = f'<div class="ci-quote-body">{esc(p["body"])}</div>' if p["body"] else ""
            parts.append(
                '<blockquote class="ci-quote">'
                f'<p class="ci-quote-head"><a class="link ci-quote-ref" href="{url}">PR #{p["number"]}</a>'
                f'<span class="ci-quote-title">{esc(p["title"])}</span></p>'
                f'{body_html}'
                '</blockquote>'
            )
        parts.append('</div>')

    if commits:
        parts.append(f'<p class="ci-raw-heading">Commit 说明引用（{len(commits)}）</p>')
        notes = []
        if entry.get("merge_commits"):
            notes.append(f"{entry['merge_commits']} 条合并提交的标题与上方 PR 重复，未重复引用")
        if not entry["compare_error"] and total_commits > len(commits) + entry.get("merge_commits", 0):
            notes.append(f"区间共 {total_commits} 条提交，完整列表见下方代码差异对比")
        if notes:
            parts.append(f'<p class="ci-raw-hint">{"；".join(notes)}。</p>')
        parts.append('<div class="ci-quote-list">')
        for c in commits:
            url = f"{URL}/commit/{c['sha']}"
            parts.append(
                '<blockquote class="ci-quote ci-quote-commit">'
                f'<p class="ci-quote-head"><a class="link ci-quote-sha" href="{url}"><code>{c["sha"][:8]}</code></a></p>'
                f'<div class="ci-quote-body">{esc(c["message"])}</div>'
                '</blockquote>'
            )
        parts.append('</div>')

    if entry["compare_error"]:
        parts.append(
            f'<p class="ci-empty-range">自动对比区间提交失败，请直接在 GitHub 查看提交记录：'
            f'<a class="link" href="{URL}/commits/dev">dev 提交历史</a>。已收录的引用如上。</p>'
        )
    return "\n".join(parts)


def render_update_block(entry):
    desc = entry["description"]
    if desc:
        pr_count, c_count = len(entry["prs"]), len(entry["commits"])
        if entry["compare_error"]:
            fold_label = "PR / commit 原文（自动对比暂缺）"
        elif entry["total_commits"] == 0:
            fold_label = "PR / commit 原文（与上一构建相同提交）"
        else:
            fold_label = f"PR / commit 原文（{pr_count} 个 PR，{c_count} 条提交说明）"
        raw_inner = render_raw_records(entry)
        fold_html = ""
        if raw_inner:
            fold_html = (
                '<details class="ci-raw">'
                f'<summary class="ci-raw-summary">{RAW_CHEVRON_SVG}<span>{esc(fold_label)}</span></summary>'
                f'<div class="ci-raw-inner">{raw_inner}</div>'
                '</details>'
            )
        return (
            '<div class="ci-update">'
            '<div class="ci-desc-box">'
            '<p class="ci-block-label">构建说明</p>'
            f'<div class="ci-desc-text">{esc(desc)}</div>'
            '</div>'
            f'{fold_html}'
            '</div>'
        )
    raw_inner = render_raw_records(entry)
    body = raw_inner or '<p class="ci-empty-range">暂无可引用的 PR / commit 说明。</p>'
    return (
        '<div class="ci-update">'
        '<p class="ci-no-desc-note">未填写构建说明，以下为该版本区间的 PR 与 commit 说明原文引用。</p>'
        f'{body}'
        '</div>'
    )


def render_meta_links(entry, compare_label=None):
    run_id = int(entry["run_id"])
    run_url = f"{URL}/actions/runs/{run_id}"
    sha = entry["sha"]
    items = [
        f'<a class="link" href="{run_url}">Actions 构建 #{int(entry["run_number"])}</a>',
        f'<a class="link" href="{URL}/commit/{sha}">提交 <code>{sha[:8]}</code></a>',
    ]
    if entry.get("base_sha") and is_sha(entry["base_sha"]) and not entry["compare_error"]:
        label = compare_label or f"对比 {entry['base_label']} 以来的代码差异"
        items.append(f'<a class="link" href="{URL}/compare/{entry["base_sha"]}...{sha}">{esc(label)}</a>')
    attempt = int(entry.get("run_attempt", 1))
    if attempt > 1:
        items.append(f'<span class="ci-attempt">第 {attempt} 次运行</span>')
    return '<div class="ci-meta-links">' + "".join(f"<span>{item}</span>" for item in items) + "</div>"


def render_build_html(entries):
    if not entries:
        return f"""
      <h2>等待首次手动构建</h2>
      <p>签名和校验通过后，这里会提供最新 APK 的直接下载。</p>
      <p><a class="btn btn-primary" href="{URL}/actions/workflows/manual-apk.yml">前往手动触发构建</a></p>
      <p class="note">分支请选择 <code>dev</code>，也可以在「本次构建说明」中填写这版想验证的内容。</p>
    """
    latest = entries[0]
    sha256 = latest["sha256"]
    size_text = format_size(latest["size_bytes"])
    meta_text = f"Android 8.0+，arm64 架构" + (f"，{size_text}" if size_text else "")
    _, date_text = format_date(latest["created_at"])
    iso_attr = f' datetime="{esc(latest["created_at"])}"' if latest["created_at"] else ""
    ver = esc(display_version(latest))

    if latest["description"]:
        intro = (
            '<div class="ci-desc-box ci-latest-desc">'
            '<p class="ci-block-label">构建说明</p>'
            f'<div class="ci-desc-text">{esc(latest["description"])}</div>'
            '</div>'
        )
    else:
        intro = (
            '<div class="ci-latest-fallback">'
            f'<p class="ci-latest-topic">本版内容：{summary_topic(latest)}</p>'
            f'<p class="ci-latest-jump"><a class="link" href="#run-{int(latest["run_id"])}">查看下方已展开的本版 PR / commit 原文引用</a></p>'
            '</div>'
        )

    sha_block = ""
    if sha256:
        sha_block = (
            '<div class="ci-sha">'
            '<span class="ci-sha-label">SHA-256</span>'
            f'<code class="ci-sha-code">{sha256}</code>'
            f'<button type="button" class="ci-btn-ghost" data-copy="{sha256}" hidden>复制</button>'
            '</div>'
        )

    return f"""
      <div class="ci-latest-top">
        <h2 class="ci-latest-ver">口袋Kimi {ver}</h2>
        <span class="release-badge">最新签名版</span>
      </div>
      <p class="ci-latest-meta">{esc(meta_text)}{f'，<time{iso_attr}>{esc(date_text)}</time> 触发' if date_text else ''}</p>
      {intro}
      <div class="ci-download-row">
        <a class="btn btn-primary" href="./kimipocket.apk?v={sha256[:16]}" download="kimipocket-{ver}.apk">下载签名 APK</a>
      </div>
      {render_meta_links(latest, "对比上一版代码差异" if latest["base_label"] != "master" else "对比 master 代码差异")}
      {sha_block}
    """


def render_history_item(entry, is_first):
    ver = esc(display_version(entry))
    open_attr = " open" if is_first else ""
    badge = '<span class="release-badge">最新</span>' if is_first else ""
    _, date_text = format_date(entry["created_at"])
    iso_attr = f' datetime="{esc(entry["created_at"])}"' if entry["created_at"] else ""
    date_html = f'<time class="release-date"{iso_attr}>{esc(date_text)}</time>' if date_text else ""

    if entry["apk_hosted"]:
        sha256 = entry["sha256"]
        href = f"./kimipocket.apk?v={sha256[:16]}" if is_first else f"./builds/{int(entry['run_id'])}/kimipocket.apk?v={sha256[:16]}"
        size_text = format_size(entry["size_bytes"])
        btn_class = "btn btn-secondary"
        dl_inner = (
            f'<a class="{btn_class}" href="{href}" download="kimipocket-{ver}.apk">下载 {ver}</a>'
            + (f'<span class="ci-dl-size">签名 APK，{esc(size_text)}</span>' if size_text else '<span class="ci-dl-size">签名 APK</span>')
        )
        sha_html = (
            '<div class="ci-sha ci-sha-history">'
            '<span class="ci-sha-label">SHA-256</span>'
            f'<code class="ci-sha-code">{sha256}</code>'
            f'<button type="button" class="ci-btn-ghost" data-copy="{sha256}" hidden>复制</button>'
            '</div>'
        ) if sha256 else ""
        dl_block = f'<div class="ci-dl-box"><div class="ci-dl-row">{dl_inner}</div>{sha_html}</div>'
    else:
        run_url = f"{URL}/actions/runs/{int(entry['run_id'])}"
        dl_block = (
            '<div class="ci-dl-box">'
            '<p class="ci-unavailable">官网未留存此版本的安装包，更新记录仍可正常查阅。</p>'
            f'<p class="ci-unavailable-link"><a class="link" href="{run_url}">前往 Actions 查看构建产物（需登录 GitHub）</a></p>'
            + (
                '<div class="ci-sha ci-sha-history">'
                '<span class="ci-sha-label">SHA-256</span>'
                f'<code class="ci-sha-code">{entry["sha256"]}</code>'
                f'<button type="button" class="ci-btn-ghost" data-copy="{entry["sha256"]}" hidden>复制</button>'
                '</div>' if entry["sha256"] else ""
            )
            + '</div>'
        )

    return f"""
          <details class="release-item ci-item" id="run-{int(entry['run_id'])}"{open_attr}>
            <summary class="release-summary ci-summary">
              <span class="release-headline">
                <strong class="release-ver">{ver}</strong>
                {badge}
              </span>
              <span class="release-topic ci-summary-topic{" ci-summary-has-desc" if entry["description"] else ""}">{summary_topic(entry)}</span>
              <span class="release-side">
                {date_html}
                {CHEVRON_SVG}
              </span>
            </summary>
            <div class="release-body ci-body">
              {render_update_block(entry)}
              <div class="ci-item-foot">
                {dl_block}
                {render_meta_links(entry)}
              </div>
            </div>
          </details>"""


def render_history_html(entries):
    if not entries:
        return (
            '<p class="ci-empty-history">还没有已完成的 CI 签名构建。到上方「触发新构建」手动运行一次，'
            '测试与签名通过后这里会自动记录版本与更新详情。</p>'
        )
    hosted = sum(1 for e in entries if e["apk_hosted"])
    desc_count = sum(1 for e in entries if e["description"])
    items = "\n".join(render_history_item(e, i == 0) for i, e in enumerate(entries))
    sub_html = (
        f'<p class="changelog-sub">共 {len(entries)} 个已签名构建（时间均为北京时间），其中 {hosted} 个可直接在本页下载 APK。'
        + (f"{desc_count} 个附有触发时填写的构建说明，其余为原文引用。" if desc_count
           else "早期构建未填写构建说明，更新详情直接引用 PR 与 commit 原文。")
        + '</p>'
    )
    toolbar = (
        '<div class="ci-history-toolbar">'
        '<span class="ci-history-hint">点任意版本展开更新详情</span>'
        '<span class="ci-history-controls">'
        '<button type="button" class="ci-btn-ghost" data-expand-all hidden>展开全部版本</button>'
        '<button type="button" class="ci-btn-ghost" data-collapse-all hidden>收起全部版本</button>'
        '</span>'
        '</div>'
    )
    return f'{sub_html}\n        {toolbar}\n        <div class="changelog-list ci-history-list" id="ci-history-list">\n{items}\n        </div>'


def replace_between(page_html, start_marker, end_marker, content):
    start = page_html.index(start_marker) + len(start_marker)
    end = page_html.index(end_marker, start)
    return page_html[:start] + "\n" + content + "\n    " + page_html[end:]


def render(entries):
    page = SITE / "index.html"
    html_text = page.read_text(encoding="utf-8")
    html_text = replace_between(html_text, "<!-- build -->", "<!-- /build -->", render_build_html(entries))
    html_text = replace_between(html_text, "<!-- history -->", "<!-- /history -->", render_history_html(entries))
    page.write_text(html_text, encoding="utf-8")


def write_history_json(entries):
    clean_fields = (
        "run_id", "run_number", "run_attempt", "sha", "version", "created_at", "description",
        "size_bytes", "sha256", "apk_hosted", "prev_run_id", "base_sha", "base_label",
        "total_commits", "merge_commits", "same_as_prev", "compare_error", "prs", "commits",
    )
    payload = {
        "schema": 1,
        "generated_at": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "builds": [{k: e[k] for k in clean_fields} for e in entries],
    }
    (SITE / "history.json").write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def main():
    SITE.mkdir(parents=True, exist_ok=True)
    selected = select_runs()
    if not selected:
        if os.environ.get("GITHUB_EVENT_NAME") == "workflow_run":
            raise ValueError("Completed build not yet visible")
        print("No successful manual build yet")
        render([])
        write_history_json([])
        return
    cache, cache_trusted = load_previous_cache()
    if not cache_trusted:
        # Refuse to publish a replacement site without knowing prior history: overwriting Pages
        # could permanently delete historical APKs whose Actions artifacts have expired.
        raise RuntimeError("Previous Pages history.json could not be verified; aborting deploy to protect hosted history")
    entries = build_entries(selected, cache)
    render(entries)
    write_history_json(entries)
    print(f"Staged {len(entries)} CI versions ({sum(1 for e in entries if e['apk_hosted'])} downloadable on Pages)")


if __name__ == "__main__":
    main()
