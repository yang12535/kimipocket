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

# A PR can change the home seed before that seed has a matching Release asset.
home_hash="$(awk '$2 == "kimihome.pkg" { print $1 }' "$manifest")"
if [[ "$(sha256sum "$staged/kimihome.pkg" | cut -d ' ' -f 1)" != "$home_hash" ]]; then
  # Preserve the seed archive's file modes across checkout umasks.
  tar --sort=name --mtime=@0 --numeric-owner --owner=0 --group=0 --mode='ug=rwX,o=rX' \
    -czf "$staged/kimihome.pkg" \
    -C "$root/runtime/staging-home" .kimi-code
fi

bash "$root/runtime/verify-assets.sh" "$staged" "$manifest"
install -m 644 "$staged/runtime.pkg" "$staged/kimihome.pkg" "$assets/"
