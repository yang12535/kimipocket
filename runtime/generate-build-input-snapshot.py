#!/usr/bin/env python3
"""生成/核对运行时构建输入快照（issue #36 P2-6）。

数据源全部来自真实本地产物，不臆造哈希：
- runtime.pkg 内 dpkg status 的已安装包 name/version/architecture 与 sources.list；
- runtime.pkg 与同目录 engine.pkg 内 npm package.json 的 name/version/license；
- 分包时直接核对 engine.pkg 的 SHA-256 与 SHA-512 SRI。整包模式可另传 --kimi-npm-tarball。

注意：本快照锁定的是「当时实际装进了运行时的版本」，不会把滚动 apt 镜像
（如清华 termux-main）变成快照源；未来重跑手机端 extract/add-pkg-manager 脚本
若镜像源未冻结到快照，包版本仍可能漂移。
"""
import argparse
import base64
import hashlib
import json
import pathlib
import re
import sys
import tarfile

PREFIX = "data/data/com.termux/files/usr/"


def sha256_file(path: pathlib.Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def is_pkg_root_package_json(path: str) -> bool:
    if not path.startswith("usr/lib/node_modules/") or not path.endswith("/package.json"):
        return False
    rel = path[len("usr/lib/node_modules/"):]
    tail = rel.split("/node_modules/")[-1].split("/")
    return (len(tail) == 3 and tail[0].startswith("@")) or len(tail) == 2


def collect_from_runtime(pkg_path: pathlib.Path) -> tuple[list[dict], list[str], list[dict], dict]:
    status_text = ""
    sources_list = []
    npm_pkgs = []
    special_hashes = {}
    with tarfile.open(pkg_path, "r:gz") as tf:
        for member in tf:
            if not member.isfile():
                continue
            name = member.name.removeprefix("./")
            if name == "usr/var/lib/dpkg/status":
                status_text = tf.extractfile(member).read().decode("utf-8", "replace")
            elif name == "usr/etc/apt/sources.list":
                sources_list = [
                    line.strip() for line in tf.extractfile(member).read().decode("utf-8", "replace").splitlines()
                    if line.strip() and not line.strip().startswith("#")
                ]
            elif is_pkg_root_package_json(name):
                try:
                    meta = json.loads(tf.extractfile(member).read().decode("utf-8"))
                except Exception:
                    continue
                if meta.get("name") and meta.get("version"):
                    npm_pkgs.append({
                        "path": name,
                        "name": meta["name"],
                        "version": meta["version"],
                        "license": meta.get("license") if isinstance(meta.get("license"), str) else None,
                    })
            elif name in (
                "usr/lib/node_modules/@moonshot-ai/kimi-code/dist/main.mjs",
                "usr/lib/node_modules/@moonshot-ai/kimi-code/package.json",
            ):
                data = tf.extractfile(member).read()
                special_hashes[name] = hashlib.sha256(data).hexdigest()

    apt_packages = []
    for block in status_text.split("\n\n"):
        fields = dict(re.findall(r"^([A-Za-z0-9-]+): (.*)$", block, re.M))
        if fields.get("Status") == "install ok installed" and fields.get("Package"):
            apt_packages.append({
                "name": fields["Package"],
                "version": fields.get("Version", ""),
                "architecture": fields.get("Architecture", ""),
            })
    apt_packages.sort(key=lambda x: x["name"])
    npm_pkgs.sort(key=lambda x: x["path"])
    return apt_packages, sources_list, npm_pkgs, special_hashes


def is_valid_tarball_info(info, expected_version: str | None) -> bool:
    if not isinstance(info, dict) or not expected_version:
        return False
    if info.get("package") != "@moonshot-ai/kimi-code" or info.get("version") != expected_version:
        return False
    sha256 = info.get("sha256")
    integrity = info.get("integrity_sha512")
    nbytes = info.get("bytes")
    return (
        isinstance(sha256, str)
        and bool(re.fullmatch(r"[0-9a-f]{64}", sha256))
        and isinstance(integrity, str)
        and integrity.startswith("sha512-")
        and len(integrity) > 50
        and isinstance(nbytes, int)
        and nbytes > 0
    )


def build_snapshot(
    runtime_pkg: pathlib.Path,
    kimi_tarball: pathlib.Path | None,
    reusable_tarball_info: dict | None = None,
) -> dict:
    apt_packages, sources_list, npm_pkgs, special_hashes = collect_from_runtime(runtime_pkg)
    kimi_version = next((p["version"] for p in npm_pkgs if p["name"] == "@moonshot-ai/kimi-code"), None)

    # 分包后 engine.pkg 即官方 npm tgz，逻辑安装路径与旧快照一致。
    if not kimi_version:
        engine = runtime_pkg.with_name("engine.pkg")
        if kimi_tarball and sha256_file(kimi_tarball) != sha256_file(engine):
            raise ValueError("engine.pkg 与指定 npm tgz 不一致")
        kimi_tarball = engine
        prefix = "usr/lib/node_modules/@moonshot-ai/kimi-code/"
        with tarfile.open(engine, "r:gz") as archive:
            meta = json.load(archive.extractfile("package/package.json"))
            if meta["name"] != "@moonshot-ai/kimi-code":
                raise ValueError("engine.pkg 包名不符")
            kimi_version = meta["version"]
            npm_pkgs.append({"path": prefix + "package.json", "name": meta["name"],
                             "version": kimi_version, "license": meta.get("license")})
            npm_pkgs.sort(key=lambda item: item["path"])
            for name in ("dist/main.mjs", "dist/app.mjs"):
                special_hashes[prefix + name] = hashlib.sha256(archive.extractfile("package/" + name).read()).hexdigest()
    tarball_info = None
    if kimi_tarball is not None:
        if not kimi_tarball.is_file():
            raise FileNotFoundError(f"指定的 kimi npm tarball 不存在: {kimi_tarball}")
        data = kimi_tarball.read_bytes()
        with tarfile.open(kimi_tarball, "r:gz") as ttf:
            pj_member = ttf.extractfile("package/package.json")
            tar_meta = json.loads(pj_member.read().decode("utf-8")) if pj_member else {}
        tar_version = tar_meta.get("version")
        if not tar_version or tar_version != kimi_version:
            raise ValueError(f"kimi tarball 版本 {tar_version} 与运行时内安装版本 {kimi_version} 不一致")
        tarball_info = {
            "package": "@moonshot-ai/kimi-code",
            "version": tar_version,
            "tarball_url": f"https://registry.npmjs.org/@moonshot-ai/kimi-code/-/kimi-code-{tar_version}.tgz",
            "bytes": len(data),
            "sha256": hashlib.sha256(data).hexdigest(),
            "integrity_sha512": "sha512-" + base64.b64encode(hashlib.sha512(data).digest()).decode("ascii"),
        }
    elif is_valid_tarball_info(reusable_tarball_info, kimi_version):
        # 未传 tarball 时仅当已有快照含同版本且格式合法的已核实哈希才沿用，绝不写 null
        tarball_info = reusable_tarball_info

    if not is_valid_tarball_info(tarball_info, kimi_version):
        raise ValueError(
            f"缺少 @moonshot-ai/kimi-code ({kimi_version}) 的有效 tarball 哈希："
            "请传 --kimi-npm-tarball <官方 tgz> 实测计算，或保留已有的已核实 kimi_code_tarball 字段"
        )

    return {
        "schema": "kimipocket-runtime-build-input-snapshot/v1",
        "provenance": {
            "runtime_pkg_sha256": sha256_file(runtime_pkg),
            "runtime_pkg_bytes": runtime_pkg.stat().st_size,
            "description": "从当前运行时资产实测提取的已安装包与 npm 包版本清单（非虚构快照）",
        },
        "apt": {
            "sources_list": sources_list,
            "mirror_snapshot_locked": False,
            "installed_package_count": len(apt_packages),
            "installed_packages": apt_packages,
        },
        "npm": {
            "installed_package_roots": npm_pkgs,
            "installed_package_root_count": len(npm_pkgs),
            "bundled_entry_file_sha256": special_hashes,
            "kimi_code_tarball": tarball_info,
        },
        "reproducibility_limitations_zh": [
            "Termux apt 源为滚动镜像（sources.list 指向清华 termux-main 等实时仓库），未按日期/快照 ID 冻结；未来重跑 extract-phone-runtime.sh / add-pkg-manager.sh 时镜像上的同名包可能已升级，只有镜像仍保留对应版本时才能按本快照 version 精确安装。",
            f"add-pkg-manager.sh 每次从实时镜像下载 Packages.gz 解析依赖并拉取 deb；本快照记录了最终装入的 {len(apt_packages)} 个包的确切版本，但已安装根文件系统无法反推 deb 下载包原始 SHA-256，故未填写未经逐包 deb 实测的 deb 哈希。",
            "npm 全局安装未使用 package-lock.json；@moonshot-ai/kimi-code 以官方 npm 归档分发，其官方 tarball 的 sha256/sha512 已通过实测计算记录，可用于校验重装 tarball 是否一致，但重装过程不承诺生成逐字节相同的 runtime.pkg（tar 时间戳/文件顺序/钩子生成物会影响字节哈希）。",
        ],
    }


def validate_committed_snapshot_internal(snapshot: dict) -> list[str]:
    errors = []
    if not isinstance(snapshot, dict) or snapshot.get("schema") != "kimipocket-runtime-build-input-snapshot/v1":
        return ["schema 不匹配"]
    apt = snapshot.get("apt") or {}
    npm = snapshot.get("npm") or {}
    apt_list = apt.get("installed_packages") or []
    npm_list = npm.get("installed_package_roots") or []
    if not apt_list or apt.get("installed_package_count") != len(apt_list):
        errors.append("apt 包计数与列表不一致或为空")
    if not npm_list or npm.get("installed_package_root_count") != len(npm_list):
        errors.append("npm 包计数与列表不一致或为空")
    prov = snapshot.get("provenance") or {}
    if not re.fullmatch(r"[0-9a-f]{64}", str(prov.get("runtime_pkg_sha256", ""))) or not isinstance(prov.get("runtime_pkg_bytes"), int):
        errors.append("provenance.runtime_pkg_sha256/bytes 非法")
    kimi_version = next((p.get("version") for p in npm_list if p.get("name") == "@moonshot-ai/kimi-code"), None)
    if not is_valid_tarball_info(npm.get("kimi_code_tarball"), kimi_version):
        errors.append("npm.kimi_code_tarball 缺失、为 null 或与运行时内 kimi-code 版本不一致")
    return errors


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runtime-pkg", type=pathlib.Path, default=pathlib.Path("android/app/src/main/assets/runtime.pkg"))
    parser.add_argument("--kimi-npm-tarball", type=pathlib.Path, default=None,
                        help="可选：官方 kimi-code tarball 本地路径（用于从零实测 sha256/sha512；不传则安全沿用已有有效字段）")
    parser.add_argument("--output", type=pathlib.Path, default=pathlib.Path("runtime/build-input-snapshot.json"))
    parser.add_argument("--check", action="store_true", help="只核对不写盘；有 runtime.pkg 时逐项核对，无 runtime.pkg 时核对入库快照内部一致性")
    args = parser.parse_args()

    try:
        if args.check:
            if not args.output.is_file():
                print(f"!! 入库快照不存在: {args.output}", file=sys.stderr)
                return 1
            committed_text = args.output.read_text(encoding="utf-8")
            committed = json.loads(committed_text)
            if not args.runtime_pkg.is_file():
                errs = validate_committed_snapshot_internal(committed)
                if errs:
                    for e in errs:
                        print(f"!! 快照内部校验失败: {e}", file=sys.stderr)
                    return 1
                print(f"快照内部一致性核对通过 ✓（本地无 runtime.pkg，未做重新生成）: {args.output}")
                return 0
            snapshot = build_snapshot(args.runtime_pkg, args.kimi_npm_tarball, committed.get("npm", {}).get("kimi_code_tarball"))
            rendered = json.dumps(snapshot, ensure_ascii=False, indent=2) + "\n"
            if committed_text != rendered:
                print(f"!! 快照与实测输入不一致: {args.output}", file=sys.stderr)
                return 1
            print(f"快照与实测 runtime.pkg 核对一致 ✓ {args.output}")
            return 0

        if not args.runtime_pkg.is_file():
            print(f"!! runtime.pkg 不存在，拒绝覆盖快照: {args.runtime_pkg}", file=sys.stderr)
            return 1
        reusable = None
        if args.output.is_file():
            try:
                reusable = json.loads(args.output.read_text(encoding="utf-8")).get("npm", {}).get("kimi_code_tarball")
            except Exception:
                reusable = None
        snapshot = build_snapshot(args.runtime_pkg, args.kimi_npm_tarball, reusable)
        rendered = json.dumps(snapshot, ensure_ascii=False, indent=2) + "\n"
        args.output.write_text(rendered, encoding="utf-8")
        print(f"已写入 {args.output}（apt 包 {snapshot['apt']['installed_package_count']} 个，npm 包根 {snapshot['npm']['installed_package_root_count']} 个；tarball sha256={snapshot['npm']['kimi_code_tarball']['sha256']}）")
        return 0
    except Exception as e:
        print(f"!! 快照生成/校验失败（未写出任何文件）: {e}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
