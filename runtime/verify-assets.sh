#!/usr/bin/env bash
# 校验构建所需的 runtime.pkg / kimihome.pkg / engine.pkg 是否存在且 SHA-256 与可信清单一致。
# 用法: runtime/verify-assets.sh [ASSETS_DIR] [MANIFEST_FILE] [--allow-missing-only]
# 默认清单为仓库已跟踪的 runtime/runtime.sha256（标准 sha256sum 格式，按文件名取哈希）。
# --allow-missing-only：仅放行缺失/为空的 .pkg（供明确不需要可运行 APK 的原生回放）；
#                       只要文件存在且非空，SHA-256 不符依然硬拒，绝不放行坏包。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
ALLOW_MISSING_ONLY=0
pos=0
for arg in "$@"; do
    case "$arg" in
        --allow-missing-only) ALLOW_MISSING_ONLY=1 ;;
        *) pos=$((pos + 1)); if [ "$pos" -eq 1 ]; then ASSETS_DIR_ARG="$arg"; elif [ "$pos" -eq 2 ]; then MANIFEST_ARG="$arg"; else echo "未知参数: $arg" >&2; exit 2; fi ;;
    esac
done
ASSETS_DIR="${ASSETS_DIR_ARG:-$REPO_ROOT/android/app/src/main/assets}"
MANIFEST="${MANIFEST_ARG:-$REPO_ROOT/runtime/runtime.sha256}"

sha256_of() {
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$1" | awk '{print tolower($1)}'
    else
        shasum -a 256 "$1" | awk '{print tolower($1)}'
    fi
}

lookup_manifest_hash() {
    python3 - "$1" "$2" <<'PYEOF'
import re, sys
path, want = sys.argv[1], sys.argv[2]
vals = []
bad = False
with open(path, encoding="utf-8", errors="replace") as f:
    for line in f.read().splitlines():
        s = line.strip()
        if not s or s.startswith("#"):
            continue
        parts = s.split()
        if len(parts) < 2:
            continue
        name = parts[1][1:] if parts[1].startswith("*") else parts[1]
        if name != want:
            continue
        h = parts[0].lower()
        if re.fullmatch(r"[0-9a-f]{64}", h):
            vals.append(h)
        else:
            bad = True
u = sorted(set(vals))
if bad or len(u) != 1:
    sys.exit(1)
print(u[0])
PYEOF
}

print_guidance() {
    local version
    version=$(grep -oE 'versionName[[:space:]]*=[[:space:]]*"[^"]+"' "$REPO_ROOT/android/app/build.gradle.kts" 2>/dev/null | head -n 1 | sed -E 's/.*"([^"]+)"/\1/' || true)
    version="${version:-<版本号>}"
    cat >&2 <<GUIDE_EOF

当前开发分支从旧版资产构建三包可执行 bash scripts/stage-ci-assets.sh v0.6.0。
解决方式（任选其一）：
  1) 若包哈希本就在可信清单内（只是本地未下载），执行普通拉取（默认不改清单）：
       export GITHUB_TOKEN=<有 public 读权限的 token>   # 可选；未认证 API 限 60 次/小时
       ./fetch-assets.sh $version
     若提示下载包哈希与可信清单不一致，说明该 Release 包与当前源码清单不配套，不要强改清单。
  2) 手动把匹配清单的 runtime.pkg、kimihome.pkg 与 engine.pkg 放入 $ASSETS_DIR/，并把仓库清单同步到 $ASSETS_DIR/runtime.sha256 后核对：
       cp "$MANIFEST" "$ASSETS_DIR/runtime.sha256" && (cd "$ASSETS_DIR" && sha256sum -c runtime.sha256)
  注意：runtime/runtime.sha256 是可信哈希来源，禁止为绕过校验而盲目改成不配套包的哈希。
  仅修改源码 versionName 且确认 RUNTIME_VERSION 已同步调整的正式发布准备，才可显式用 ./fetch-assets.sh --update-manifest $version。
  （仅验证原生代码且明确不需要可运行 APK 的回放任务，才允许显式加 -PallowMissingRuntimeAssets=true；它只放行缺包，不放行错哈希包。）
GUIDE_EOF
}

if [ ! -f "$MANIFEST" ]; then
    echo "!! 缺少可信哈希清单: $MANIFEST" >&2
    print_guidance
    exit 1
fi
BUNDLED_MANIFEST="$ASSETS_DIR/runtime.sha256"
if [ ! -f "$BUNDLED_MANIFEST" ] || ! cmp -s "$MANIFEST" "$BUNDLED_MANIFEST"; then
    echo "!! APK 内安装校验清单 $BUNDLED_MANIFEST 缺失或与仓库可信清单 $MANIFEST 字节不一致（方向：仓库清单同步到 assets）" >&2
    print_guidance
    exit 1
fi

errors=0
for name in runtime.pkg kimihome.pkg engine.pkg; do
    expected=$(lookup_manifest_hash "$MANIFEST" "$name" || true)
    if [ -z "$expected" ]; then
        echo "!! 清单 $MANIFEST 缺少 $name 的有效 SHA-256 记录（或存在冲突/非法记录）" >&2
        errors=$((errors + 1))
        continue
    fi
    target="$ASSETS_DIR/$name"
    if [ ! -f "$target" ] || [ ! -s "$target" ]; then
        if [ "$ALLOW_MISSING_ONLY" = "1" ]; then
            echo "  ⚠ 警告：--allow-missing-only 放行缺失/空资产 $target（产物不可作为可分发完整包）" >&2
            continue
        fi
        echo "!! 缺少运行时资产文件: $target（或为空文件）—— clean 源码默认不能打出完整 APK，拒绝产出缺运行时壳包" >&2
        errors=$((errors + 1))
        continue
    fi
    actual=$(sha256_of "$target")
    if [ "$actual" != "$expected" ]; then
        echo "!! $name SHA-256 与可信清单不符，拒绝打包（即使 --allow-missing-only 也不放行错哈希包）：" >&2
        echo "   文件: $target" >&2
        echo "   期望: $expected" >&2
        echo "   实际: $actual" >&2
        errors=$((errors + 1))
        continue
    fi
    echo "  ✓ $name SHA-256 校验通过 ($actual)"
done

if [ "$errors" -gt 0 ]; then
    print_guidance
    exit 1
fi
