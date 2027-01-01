#!/usr/bin/env bash
# 从 GitHub Releases 下载运行时包到 android/app/src/main/assets/
#
# 用法:
#   ./fetch-assets.sh [版本号]                     # 默认：只拉取并校验，绝不改已跟踪清单
#   ./fetch-assets.sh --update-manifest [版本号]  # 显式选择更新清单（要求版本与源码 versionName 一致）
#
# 默认模式把已跟踪的 runtime/runtime.sha256 当作不可由下载对象自证的可信锚点：
# 下载包除了匹配 Release 自带的 .pkg.sha256 / SHA256SUMS（且 sidecar 与 SHA256SUMS 不冲突），
# 其 SHA-256 还必须等于可信清单中对应文件的哈希，否则拒绝发布、保留旧文件与旧清单。
# 只有显式 --update-manifest 且下载 tag 版本等于 build.gradle 的 versionName 时才允许更新
# runtime/runtime.sha256 与 assets/runtime.sha256，并打印 git diff 与 RUNTIME_VERSION 提醒。
#
# 三包（以及需要更新的清单）先写入 .part.$$ 暂存并全部校验通过，再一并替换；任一替换
# 阶段失败或被信号打断都会按 had_* 状态回滚（无旧文件则撤回新文件，有旧文件则从 .bak 恢复；
# 若恢复失败则保留 .bak 并打印路径供人工恢复）。设置 GITHUB_TOKEN 可缓解 API 限额。
# 测试可用 GITHUB_API_BASE_URL 覆盖 API 根地址（默认 https://api.github.com）。
set -euo pipefail

REPO="yang12535/kimipocket"
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
DEST="$SCRIPT_DIR/android/app/src/main/assets"
MANIFEST="$SCRIPT_DIR/runtime/runtime.sha256"
ASSET_MANIFEST="$DEST/runtime.sha256"
API_BASE="${GITHUB_API_BASE_URL:-https://api.github.com}"

UPDATE_MANIFEST=0
VER_ARG=""
for arg in "$@"; do
    case "$arg" in
        --update-manifest) UPDATE_MANIFEST=1 ;;
        -h|--help)
            sed -n '1,22p' "$0"
            exit 0
            ;;
        --*) echo "!! 未知参数: $arg（可用 --update-manifest）" >&2; exit 2 ;;
        *)
            if [ -n "$VER_ARG" ]; then echo "!! 只能指定一个版本号" >&2; exit 2; fi
            VER_ARG="$arg"
            ;;
    esac
done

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

# 从 SHA256SUMS 解析指定文件名：无记录输出空（exit 0）；多条不同哈希或非法哈希 exit 2 拒绝
parse_sums_hash() {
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
if bad or len(u) > 1:
    sys.exit(2)
if len(u) == 1:
    print(u[0])
PYEOF
}

normalize_version() {
    local ver="$1"
    if [[ "$ver" =~ ^v ]]; then echo "$ver"; else echo "v$ver"; fi
}

GRADLE="$SCRIPT_DIR/android/app/build.gradle"
if [ ! -f "$GRADLE" ]; then GRADLE="$SCRIPT_DIR/android/app/build.gradle.kts"; fi
SOURCE_VERSION=""
if [ -f "$GRADLE" ]; then
    SOURCE_VERSION=$(grep -oP 'versionName\s*=\s*"\K[^"]+' "$GRADLE" 2>/dev/null || true)
fi

if [ -n "$VER_ARG" ]; then
    VERSION=$(normalize_version "$VER_ARG")
else
    if [ -z "$SOURCE_VERSION" ]; then
        echo "!! build.gradle 中找不到 versionName，请手动指定版本号" >&2
        exit 1
    fi
    VERSION=$(normalize_version "$SOURCE_VERSION")
fi
echo "目标版本: $VERSION（模式: $([ "$UPDATE_MANIFEST" = "1" ] && echo '--update-manifest' || echo '默认仅校验/不改清单')）"

if [ "$UPDATE_MANIFEST" = "1" ]; then
    if [ -z "$SOURCE_VERSION" ] || [ "$VERSION" != "$(normalize_version "$SOURCE_VERSION")" ]; then
        echo "!! 拒绝 --update-manifest：下载 tag 版本 $VERSION 与源码 versionName (${SOURCE_VERSION:-未知}) 不一致" >&2
        echo "   可信清单必须与当前源码配套；如为正式发布准备新版本运行时，请先同步源码 versionName 并审查 RUNTIME_VERSION/SEED_VERSION。" >&2
        exit 1
    fi
fi

RUNTIME_PART="$DEST/runtime.pkg.part.$$"
KIMIHOME_PART="$DEST/kimihome.pkg.part.$$"
ENGINE_PART="$DEST/engine.pkg.part.$$"
MANIFEST_TMP="$(dirname "$MANIFEST")/.runtime.sha256.part.$$"
ASSET_MANIFEST_TMP="$DEST/runtime.sha256.part.$$"
TMP_DIR=""

P_PARTS=()
P_TARGETS=()
P_BAKS=()
P_HAD=()
publish_started=0
publish_done=0

rollback_publish() {
    local failed=0 i target bak had
    for (( i=${#P_TARGETS[@]}-1; i>=0; i-- )); do
        target="${P_TARGETS[$i]}"
        bak="${P_BAKS[$i]}"
        had="${P_HAD[$i]}"
        if [ "$had" = "-1" ]; then
            continue
        elif [ "$had" = "1" ]; then
            if [ -f "$bak" ]; then
                if ! mv -f "$bak" "$target"; then
                    echo "!! 回滚恢复失败：$target；旧文件备份已保留在: $bak" >&2
                    failed=1
                fi
            fi
        else
            if [ -e "$target" ]; then
                if ! rm -f "$target"; then
                    echo "!! 回滚撤回新文件失败: $target" >&2
                    failed=1
                fi
            fi
        fi
    done
    return "$failed"
}

cleanup() {
    local rc=$?
    if [ "$publish_started" = "1" ] && [ "$publish_done" != "1" ]; then
        if ! rollback_publish; then
            echo "!! 发布回滚未完全完成，请检查上方列出的失败路径与保留的 .bak 备份文件" >&2
            if [ "$rc" -eq 0 ]; then rc=1; fi
        fi
    fi
    rm -f "$RUNTIME_PART" "$KIMIHOME_PART" "$ENGINE_PART" "$MANIFEST_TMP" "$ASSET_MANIFEST_TMP" 2>/dev/null || true
    if [ -n "$TMP_DIR" ] && [ -d "$TMP_DIR" ]; then
        rm -rf "$TMP_DIR" 2>/dev/null || true
    fi
    # 成功发布后才清理遗留 .bak；失败回滚仍存在的 .bak 绝不在此处盲删
    if [ "$publish_done" = "1" ]; then
        for b in ${P_BAKS[@]+"${P_BAKS[@]}"}; do
            if [ -n "$b" ]; then rm -f "$b" 2>/dev/null || true; fi
        done
    fi
    return "$rc"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

TRUSTED_RT_HASH=""
TRUSTED_KH_HASH=""
if [ "$UPDATE_MANIFEST" = "0" ]; then
    if [ ! -f "$MANIFEST" ]; then
        echo "!! 默认模式需要已跟踪的可信清单 $MANIFEST，但该文件不存在（未获授权不会自动创建清单）" >&2
        exit 1
    fi
    TRUSTED_RT_HASH=$(lookup_manifest_hash "$MANIFEST" "runtime.pkg" || true)
    TRUSTED_ENGINE_HASH=$(lookup_manifest_hash "$MANIFEST" "engine.pkg" || true)
    TRUSTED_KH_HASH=$(lookup_manifest_hash "$MANIFEST" "kimihome.pkg" || true)
    if [ -z "$TRUSTED_ENGINE_HASH" ] || [ -z "$TRUSTED_RT_HASH" ] || [ -z "$TRUSTED_KH_HASH" ]; then
        echo "!! 可信清单 $MANIFEST 缺少 engine.pkg、runtime.pkg 或 kimihome.pkg 的有效 SHA-256（或存在冲突）" >&2
        exit 1
    fi
    if [ ! -f "$ASSET_MANIFEST" ] || ! cmp -s "$MANIFEST" "$ASSET_MANIFEST"; then
        echo "!! APK 内清单 $ASSET_MANIFEST 缺失或与 $MANIFEST 不一致；默认模式不改清单，请先同步两者" >&2
        exit 1
    fi
fi

API_URL="$API_BASE/repos/$REPO/releases/tags/$VERSION"
echo "查询 Release 元数据: $API_URL"
AUTH_ARGS=()
if [ -n "${GITHUB_TOKEN:-}" ]; then
    AUTH_ARGS=(-H "Authorization: Bearer ${GITHUB_TOKEN}" -H "Accept: application/vnd.github+json")
fi

TMP_DIR=$(mktemp -d)
SHA256SUMS_TMP="$TMP_DIR/SHA256SUMS"
API_HEADERS_TMP="$TMP_DIR/api-headers.txt"
CURL_RETRY=(--retry 3 --retry-delay 2)

if ! RELEASE_JSON=$(curl -fsSL -D "$API_HEADERS_TMP" "${CURL_RETRY[@]}" "${AUTH_ARGS[@]}" "$API_URL"); then
    ratelimit_remaining=$(grep -i '^x-ratelimit-remaining:' "$API_HEADERS_TMP" 2>/dev/null | tail -n 1 | tr -d '\r' | awk '{print $2}' || true)
    retry_after=$(grep -i '^retry-after:' "$API_HEADERS_TMP" 2>/dev/null | tail -n 1 | tr -d '\r' | awk '{print $2}' || true)
    echo "!! 无法获取 Release 信息（网络失败、版本不存在: $VERSION，或 GitHub API 限额/拒绝）" >&2
    if [ "$ratelimit_remaining" = "0" ] || [ -n "$retry_after" ]; then
        echo "   命中 GitHub API 限额/限流：X-RateLimit-Remaining=${ratelimit_remaining:-未知} Retry-After=${retry_after:-未提供}" >&2
        echo "   请 export GITHUB_TOKEN=<有 public 读权限的 token> 提高限额后重试（429/5xx/网络瞬断已由 curl 按 Retry-After/退避重试）。" >&2
    else
        echo "   未认证 GitHub API 限额为 60 次/小时；如为限额问题请 export GITHUB_TOKEN=<有 public_repo 读权限的 token> 后重试。" >&2
    fi
    exit 1
fi

SHA256SUMS_URL=$(echo "$RELEASE_JSON" | python3 -c "
import sys, json
for a in json.load(sys.stdin).get('assets', []):
    if a['name'] == 'SHA256SUMS':
        print(a['browser_download_url'])
        break
" 2>/dev/null || true)
if [ -n "$SHA256SUMS_URL" ]; then
    if ! curl -fsSL "${CURL_RETRY[@]}" -o "$SHA256SUMS_TMP" "$SHA256SUMS_URL"; then
        echo "!! 警告: Release 声明了 SHA256SUMS 但下载失败，将仅依赖可用的 .pkg.sha256 sidecar（无 sidecar 仍会拒绝）" >&2
        : > "$SHA256SUMS_TMP"
    fi
fi

find_asset_url() {
    local prefix="$1"
    echo "$RELEASE_JSON" | python3 -c "
import sys, json
data = json.load(sys.stdin)
prefix = sys.argv[1]
versioned = None
plain = None
for a in data.get('assets', []):
    name = a['name']
    if name.startswith(prefix) and name.endswith('.pkg'):
        if '-' in name[len(prefix):]:
            versioned = a['browser_download_url']
        else:
            plain = a['browser_download_url']
print(versioned or plain or '')
" "$prefix" 2>/dev/null
}

find_asset_name() {
    local prefix="$1"
    echo "$RELEASE_JSON" | python3 -c "
import sys, json
data = json.load(sys.stdin)
prefix = sys.argv[1]
versioned = None
plain = None
for a in data.get('assets', []):
    name = a['name']
    if name.startswith(prefix) and name.endswith('.pkg'):
        if '-' in name[len(prefix):]:
            versioned = name
        else:
            plain = name
print(versioned or plain or '')
" "$prefix" 2>/dev/null
}

RUNTIME_URL=$(find_asset_url "runtime")
KIMIHOME_URL=$(find_asset_url "kimihome")
RUNTIME_NAME=$(find_asset_name "runtime")
KIMIHOME_NAME=$(find_asset_name "kimihome")

if [ -z "$RUNTIME_URL" ]; then
    echo "!! Release 中找不到 runtime-*.pkg 资产" >&2
    echo "   可用资产:" >&2
    echo "$RELEASE_JSON" | python3 -c "
import sys, json
for a in json.load(sys.stdin).get('assets', []):
    print(f'   {a[\"name\"]}  ({a[\"size\"]} bytes)')
" >&2
    exit 1
fi
if [ -z "$KIMIHOME_URL" ]; then
    echo "!! Release 中找不到 kimihome-*.pkg 资产" >&2
    exit 1
fi

echo "  runtime: $RUNTIME_URL"
echo "  kimihome: $KIMIHOME_URL"
mkdir -p "$DEST"
mkdir -p "$(dirname "$MANIFEST")"

download_and_verify() {
    local url="$1" part="$2" label="$3" asset_name="$4"

    rm -f "$part"
    echo "下载 $label ..."
    if ! curl -fL --retry 3 --retry-delay 2 --connect-timeout 20 -o "$part" "$url"; then
        echo "!! $label 下载失败" >&2
        return 1
    fi

    local size
    size=$(stat -c%s "$part" 2>/dev/null || stat -f%z "$part" 2>/dev/null)
    if [ "$size" -eq 0 ]; then
        echo "!! $label: 下载文件为空" >&2
        return 1
    fi
    echo "  大小: $(numfmt --to=iec "$size" 2>/dev/null || echo "${size} bytes")"

    local magic
    magic=$(od -A n -t x1 -N 2 "$part" 2>/dev/null | tr -d ' \n')
    if [ "${magic:0:4}" != "1f8b" ]; then
        echo "!! $label: 非 gzip 格式（魔数: $magic）" >&2
        return 1
    fi

    local sha_url="${url}.sha256"
    local expected_sidecar=""
    local expected_sums=""
    local sidecar_downloaded=0
    local tmp_sha="$TMP_DIR/${label}.sha256"
    if curl -fsSL --retry 2 --retry-delay 1 -o "$tmp_sha" "$sha_url" 2>/dev/null; then
        sidecar_downloaded=1
        expected_sidecar=$(awk 'NF {print tolower($1); exit}' "$tmp_sha")
    fi

    if [ -s "$SHA256SUMS_TMP" ]; then
        if ! expected_sums=$(parse_sums_hash "$SHA256SUMS_TMP" "$asset_name"); then
            echo "!! $label: SHA256SUMS 内同名条目存在冲突哈希或非法哈希（含 CRLF 解析），拒绝使用" >&2
            return 1
        fi
    fi

    if [ "$sidecar_downloaded" = "1" ] && ! [[ "$expected_sidecar" =~ ^[0-9a-f]{64}$ ]]; then
        echo "!! $label: .pkg.sha256 sidecar 内容不是合法的 64 位十六进制 SHA-256，拒绝回退绕过" >&2
        return 1
    fi
    if [ -n "$expected_sums" ] && ! [[ "$expected_sums" =~ ^[0-9a-f]{64}$ ]]; then
        echo "!! $label: SHA256SUMS 记录不是合法的 64 位十六进制 SHA-256，拒绝使用" >&2
        return 1
    fi

    local actual_sha
    actual_sha=$(sha256_of "$part")
    local expected="$expected_sidecar"
    if [ -z "$expected" ]; then expected="$expected_sums"; fi
    if ! [[ "$expected" =~ ^[0-9a-f]{64}$ ]]; then
        echo "!! $label: Release 既没有可获取的 .pkg.sha256 也没有 SHA256SUMS 记录，拒绝使用无哈希包" >&2
        return 1
    fi
    if [ -n "$expected_sidecar" ] && [ -n "$expected_sums" ] && [ "$expected_sidecar" != "$expected_sums" ]; then
        echo "!! $label: .sha256 与 SHA256SUMS 自身不一致，拒绝使用" >&2
        return 1
    fi
    if [ "$expected" != "$actual_sha" ]; then
        echo "!! $label: SHA256 不匹配" >&2
        echo "   期望: $expected" >&2
        echo "   实际: $actual_sha" >&2
        return 1
    fi
    VERIFIED_SHA="$actual_sha"
    echo "  Release 哈希校验通过 ✓ ($actual_sha)"
}

VERIFIED_SHA=""
download_and_verify "$RUNTIME_URL" "$RUNTIME_PART" "runtime.pkg" "$RUNTIME_NAME"
RUNTIME_VERIFIED_SHA="$VERIFIED_SHA"
download_and_verify "$KIMIHOME_URL" "$KIMIHOME_PART" "kimihome.pkg" "$KIMIHOME_NAME"
KIMIHOME_VERIFIED_SHA="$VERIFIED_SHA"

if [ "$UPDATE_MANIFEST" = "0" ]; then
    # 关键信任边界：默认模式必须匹配已存在的可信清单，绝不拿下载包自报哈希改写信任根
    if [ "$RUNTIME_VERIFIED_SHA" != "$TRUSTED_RT_HASH" ] || [ "$KIMIHOME_VERIFIED_SHA" != "$TRUSTED_KH_HASH" ]; then
        echo "!! 拒绝发布：下载包 SHA-256 与已跟踪可信清单 $MANIFEST 不一致（不可由被下载对象自证改写信任根）" >&2
        echo "   runtime.pkg 清单期望: $TRUSTED_RT_HASH  实测下载: $RUNTIME_VERIFIED_SHA" >&2
        echo "   kimihome.pkg 清单期望: $TRUSTED_KH_HASH  实测下载: $KIMIHOME_VERIFIED_SHA" >&2
        echo "   你可能拉取了与当前源码（versionName=${SOURCE_VERSION:-未知}）不配套的 Release。" >&2
        echo "   若确为发布新版本运行时，请先改源码 versionName、核对/调整 RUNTIME_VERSION 与 SEED_VERSION，再显式执行：" >&2
        echo "       ./fetch-assets.sh --update-manifest $VERSION" >&2
        exit 1
    fi
    echo "已核对下载包与可信清单 $MANIFEST 中基础与种子包一致（默认模式不修改任何清单文件）"
fi

ENGINE_URL=$(find_asset_url "engine")
ENGINE_NAME=$(find_asset_name "engine")
if [ -z "$ENGINE_URL" ]; then
    echo "!! Release 缺少 engine-*.pkg，旧版 v0.6.0 请用 bash scripts/stage-ci-assets.sh v0.6.0" >&2
    exit 1
fi
download_and_verify "$ENGINE_URL" "$ENGINE_PART" "engine.pkg" "$ENGINE_NAME"
if [ "$UPDATE_MANIFEST" = "0" ]; then
    if [ "$VERIFIED_SHA" != "$TRUSTED_ENGINE_HASH" ]; then
        echo "!! engine.pkg 与已跟踪可信清单不符" >&2
        exit 1
    fi
else
    {
        printf '%s  runtime.pkg\n' "$RUNTIME_VERIFIED_SHA"
        printf '%s  kimihome.pkg\n' "$KIMIHOME_VERIFIED_SHA"
        printf '%s  engine.pkg\n' "$VERIFIED_SHA"
    } > "$MANIFEST_TMP"
    chmod 0644 "$MANIFEST_TMP"
    cp "$MANIFEST_TMP" "$ASSET_MANIFEST_TMP"
fi

# 组织发布清单：默认模式只替换三个 .pkg；--update-manifest 额外原子替换两份清单
P_PARTS=("$RUNTIME_PART" "$KIMIHOME_PART" "$ENGINE_PART")
P_TARGETS=("$DEST/runtime.pkg" "$DEST/kimihome.pkg" "$DEST/engine.pkg")
P_BAKS=("$DEST/.runtime.pkg.bak.$$" "$DEST/.kimihome.pkg.bak.$$" "$DEST/.engine.pkg.bak.$$")
P_HAD=(-1 -1 -1)
if [ "$UPDATE_MANIFEST" = "1" ]; then
    P_PARTS+=("$MANIFEST_TMP" "$ASSET_MANIFEST_TMP")
    P_TARGETS+=("$MANIFEST" "$ASSET_MANIFEST")
    P_BAKS+=("$(dirname "$MANIFEST")/.runtime.sha256.bak.$$" "$DEST/.runtime.sha256.bak.$$")
    P_HAD+=(-1 -1)
fi

publish_started=1
for (( i=0; i<${#P_TARGETS[@]}; i++ )); do
    target="${P_TARGETS[$i]}"
    P_HAD[$i]=0
    if [ -f "$target" ]; then
        P_HAD[$i]=1
        mv -f "$target" "${P_BAKS[$i]}"
    fi
    mv -f "${P_PARTS[$i]}" "$target"
done
publish_done=1
publish_started=0

if [ "$UPDATE_MANIFEST" = "1" ]; then
    echo ""
    echo "已更新可信清单（git diff）："
    if command -v git >/dev/null 2>&1; then
        git -C "$SCRIPT_DIR" diff -- runtime/runtime.sha256 android/app/src/main/assets/runtime.sha256 2>/dev/null || true
    fi
    RT_INST="$SCRIPT_DIR/android/app/src/main/java/com/kimbox/RuntimeInstaller.kt"
    if [ -f "$RT_INST" ]; then
        rt_ver=$(grep -E 'const val RUNTIME_VERSION' "$RT_INST" | head -n 1 || true)
        seed_ver=$(grep -E 'const val SEED_VERSION' "$RT_INST" | head -n 1 || true)
        echo "当前源码常量（若包内容变了请人工核对是否需要 +1，本次脚本不代改 Kotlin）: $rt_ver ; $seed_ver"
    fi
fi

echo ""
echo "下载完成 ($VERSION)，资产位于: $DEST/"
echo "可以执行: cd android && ./gradlew assembleRelease"
