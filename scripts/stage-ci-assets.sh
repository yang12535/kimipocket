#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
tag="${1:?Usage: bash scripts/stage-ci-assets.sh vX.Y.Z}"
[[ "$tag" =~ ^v[0-9]+\.[0-9]+\.[0-9]+([.-][0-9A-Za-z.-]+)?$ ]]
version="${tag#v}"
assets="$root/android/app/src/main/assets"
manifest="$root/runtime/runtime.sha256"
staged="$(mktemp -d)"
trap 'rm -rf -- "$staged"' EXIT

gh release download "$tag" --repo yang12535/kimipocket --dir "$staged" \
  --pattern "runtime-$version.pkg" --pattern "kimihome-$version.pkg"
mv "$staged/runtime-$version.pkg" "$staged/runtime.pkg"
mv "$staged/kimihome-$version.pkg" "$staged/kimihome.pkg"
cp "$assets/runtime.sha256" "$staged/runtime.sha256"

# CI3 的 v10 旧包只移除 KCC 子树，其他条目（含 bin/kimi 链接）原样保留。
# 匹配精确旧摘要后才转换，新旧来源最终均须通过仓库的三包哈希校验。
if [[ "$(sha256sum "$staged/runtime.pkg" | cut -d ' ' -f 1)" == "bdae6570a80db1a14d0e4aaa79db161092c820b9d16be36c15bf3bc8ac6b78b9" ]]; then
  gzip -dc "$staged/runtime.pkg" | tar --delete -f - usr/lib/node_modules/@moonshot-ai/kimi-code | gzip -n > "$staged/base.pkg"
  mv "$staged/base.pkg" "$staged/runtime.pkg"
fi
url=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["npm"]["kimi_code_tarball"]["tarball_url"])' "$root/runtime/build-input-snapshot.json")
curl --proto '=https' --proto-redir '=https' -fsSL --retry 3 "$url" -o "$staged/engine.pkg"

# A PR can change the home seed before that seed has a matching Release asset.
home_hash="$(awk '$2 == "kimihome.pkg" { print $1 }' "$manifest")"
if [[ "$(sha256sum "$staged/kimihome.pkg" | cut -d ' ' -f 1)" != "$home_hash" ]]; then
  # Preserve the seed archive's file modes across checkout umasks.
  tar --sort=name --mtime=@0 --numeric-owner --owner=0 --group=0 --mode='ug=rwX,o=rX' \
    -czf "$staged/kimihome.pkg" \
    -C "$root/runtime/staging-home" .kimi-code
fi

bash "$root/runtime/verify-assets.sh" "$staged" "$manifest"
python3 -B "$root/runtime/generate-build-input-snapshot.py" --runtime-pkg "$staged/runtime.pkg" --output "$root/runtime/build-input-snapshot.json" --check
tar xzf "$staged/engine.pkg" -C "$staged" package/dist/app.mjs
KIMBOX_TEST_BUNDLES="$staged/package/dist/app.mjs" node --test "$root"/runtime/tests/{marketplace,oauth-guard}.test.mjs
install -m 644 "$staged/engine.pkg" "$staged/runtime.pkg" "$staged/kimihome.pkg" "$assets/"
