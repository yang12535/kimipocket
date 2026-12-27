"""Stage only the latest signed dev build in the temporary Pages checkout."""
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import zipfile

REPO = os.environ["GITHUB_REPOSITORY"]
SITE = Path("site/ci")
TOOLS = Path(os.environ["ANDROID_HOME"]) / "build-tools/35.0.0"
CERT = os.getenv("EXPECTED_CERT") or "541e2a1f2bf4ba86a12a2aaa2f0aee3684e79a689378ff8aea35c7469ba10d51"
URL = "https://github.com/" + REPO


def api(path):
    return json.loads(subprocess.check_output(["gh", "api", f"repos/{REPO}/actions/{path}"]))


def fetch(run, apk):
    artifacts = api(f"runs/{run['id']}/artifacts?per_page=100")["artifacts"]
    matches = [a for a in artifacts if a["name"].startswith("signed-")
               and a["name"].endswith(f"-{run['run_attempt']}") and not a["expired"]]
    if not matches:
        # Regular website updates must keep the download after Actions retention expires.
        subprocess.run(["curl", "-fsSL", "--retry", "3", "-o", apk,
                        "https://yang12535.github.io/kimipocket/ci/kimipocket.apk"], check=True)
        return
    artifact, = matches
    with tempfile.TemporaryDirectory() as tmp:
        archive = Path(tmp) / "artifact.zip"
        with archive.open("wb") as out:
            subprocess.run(["gh", "api", f"repos/{REPO}/actions/artifacts/{artifact['id']}/zip"],
                           stdout=out, check=True)
        with zipfile.ZipFile(archive) as z:
            # Never execute artifact content or extract paths supplied by a build.
            entry, = [e for e in z.infolist() if re.fullmatch(r"kimipocket-[\w.+-]+\.apk", e.filename)]
            with z.open(entry) as source, apk.open("wb") as out:
                shutil.copyfileobj(source, out)
            if z.read("SHA256SUMS").decode().strip() != f"{digest(apk)}  {entry.filename}":
                raise ValueError("Invalid APK checksum")


def digest(apk):
    with apk.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def verify(apk, number):
    info = subprocess.check_output([TOOLS / "apksigner", "verify", "--print-certs", apk], text=True)
    if re.findall(r"^Signer #\d+ certificate SHA-256 digest: (\w+)$", info, re.M) != [CERT]:
        raise ValueError("Unexpected APK signer")
    manifest = subprocess.check_output([TOOLS / "aapt", "dump", "badging", apk], text=True)
    package = re.match(r"package: name='com\.kimbox' versionCode='\d+' versionName='([^']+)'", manifest)
    if not package or not re.fullmatch(r"\d+\.\d+\.\d+(?:-[\w.-]+)?\+ci\." + str(number), package[1]):
        raise ValueError("Unexpected package or build number")
    return package[1]


def render(run, version, apk):
    sha = run["head_sha"]
    if not re.fullmatch("[a-f0-9]{40}", sha):
        raise ValueError("Invalid commit")
    checksum = digest(apk)
    page = SITE / "index.html"
    html = page.read_text()
    start = html.index("<!-- build -->")
    end = html.index("<!-- /build -->", start)
    page.write_text(html[:start] + f"""
      <h2>口袋Kimi {version}</h2>
      <p>Android 8.0+ · arm64 · {apk.stat().st_size / 1048576:.1f} MiB</p>
      <a class="btn btn-primary" href="./kimipocket.apk?v={checksum[:16]}" download="kimipocket-{version}.apk">下载签名 APK</a>
      <p><a class="link" href="{URL}/actions/runs/{int(run['id'])}">构建 #{int(run['run_number'])}</a>
      · 提交 <a class="link" href="{URL}/commit/{sha}">{sha[:8]}</a></p>
      <p class="note">SHA-256<br><code>{checksum}</code></p>
    """ + html[end:])


def main():
    runs = api("workflows/manual-apk.yml/runs?branch=dev&event=workflow_dispatch&status=success&per_page=1")["workflow_runs"]
    if not runs:
        if os.environ.get("GITHUB_EVENT_NAME") == "workflow_run":
            raise ValueError("Completed build not yet visible")
        print("No successful manual build yet")
        return
    run = runs[0]
    apk = SITE / "kimipocket.apk"
    fetch(run, apk)
    render(run, verify(apk, int(run["run_number"])), apk)


if __name__ == "__main__":
    main()
