#!/usr/bin/env python3
"""Validate upstream-compat/manifest.json and apply removal profiles with atomic in-memory preflight.

Usage:
  python3 -B upstream-compat/tests/verify_manifest.py --root . --check
  python3 -B upstream-compat/tests/verify_manifest.py --root /tmp/copy --apply remove_problem_5_only
  python3 -B upstream-compat/tests/verify_manifest.py --root /tmp/copy --check-removed remove_problem_5_only
  # remove_all_5_steps deletes this script and manifest.json; run from outside with --manifest:
  python3 -B upstream-compat/tests/verify_manifest.py --root /tmp/copy --manifest /tmp/manifest.json --check-removed remove_all_5_steps
"""
import argparse
import json
import shutil
import sys
from pathlib import Path

sys.dont_write_bytecode = True

COMMON_NATIVE_TOKENS = ['UpstreamCompat', 'upstreamcompat', 'WorkspaceTrustCompat', 'WorkspaceTrustCore']

EXPECTED_REMOVED_TESTS = {
    'remove_problem_1_only': 5,
    'remove_problem_3_only': 5,
    'remove_problem_1_then_3': 5,
    'remove_problem_3_then_1': 5,
    'remove_problem_2_local_fake_only': 10,
    'remove_problem_2_entirely': 17,
    'remove_problem_5_only': 89,
    'remove_draft_slash_menu': 1,
    'remove_all_5_steps': 112,
}


def forbidden_tokens_for(profile):
    common = []
    p1 = ['KeyboardSwipeCompat', 'composer-arrow-guard.js']
    p3 = ['DesktopSettingsCompat', 'UpstreamCompat.settingsMenuRow', 'UpstreamCompat.openOfficialSettings',
          'UpstreamCompat.handleBackPressed']
    p5 = ['WorkspaceTrustCompat', 'WorkspaceTrustCore', 'ensureDefaultWorkspaceTrusted',
          'ACTION_TRUST_WORKSPACE', 'ACTION_UNTRUST_WORKSPACE', 'isAutoTrustEnabled', 'isUserOptOut',
          'consumeFirstTrustNotice', 'untrustDefaultWorkspace', 'showWorkspaceTrustDialog',
          'revokeDefaultWorkspace', 'revokePendingWorkspace', 'getTrustUiState',
          'EXTRA_PENDING_ONLY_REVOKE', '自动信任默认工作区', '默认工作区自动信任']
    if profile in ('remove_problem_1_only',):
        common = p1
    elif profile == 'remove_problem_3_only':
        common = p3
    elif profile in ('remove_problem_1_then_3', 'remove_problem_3_then_1'):
        common = p1 + p3  # The draft slash menu still uses the shared onPageFinished hooks.
    elif profile == 'remove_draft_slash_menu':
        common = ['DraftSlashCompat', 'draft-slash-menu-guard.js']
    elif profile == 'remove_problem_2_local_fake_only':
        common = ['onVisitedHistoryChanged', 'doUpdateVisitedHistory']
    elif profile == 'remove_problem_2_entirely':
        common = ['DeviceRoute', 'DeviceSwitchCompat', 'LocalFakeDevice', 'OfficialRcDevice',
                  'UpstreamCompat.shouldOverrideUrlLoading', 'doUpdateVisitedHistory']
    elif profile == 'remove_problem_5_only':
        common = p5
    elif profile == 'remove_all_5_steps':
        common = COMMON_NATIVE_TOKENS + p1 + p3 + p5 + ['LocalFakeDevice', 'OfficialRcDevice',
                                                        'UpstreamCompat.onPageFinished', 'UpstreamCompat.settingsMenuRow']
    return common


def safe_rel(rel):
    p = Path(rel)
    if p.is_absolute() or '..' in p.parts or not p.parts:
        raise ValueError(f'unsafe path in manifest: {rel!r}')
    return rel


def load_manifest(root, explicit):
    path = Path(explicit) if explicit else Path(root) / 'upstream-compat' / 'manifest.json'
    return json.loads(path.read_text(encoding='utf-8'))


def check_present(m, root):
    errors = []
    if m.get('schemaVersion') != 1:
        errors.append(f"unsupported schemaVersion: {m.get('schemaVersion')}")

    allowed_uc_rel = set()
    for comp in m['components']:
        for rel in comp.get('files', []) + comp.get('sharedFileList', []):
            try:
                safe_rel(rel)
            except ValueError as e:
                errors.append(str(e))
                continue
            allowed_uc_rel.add(rel)
            if not (root / 'upstream-compat' / rel).is_file():
                errors.append(f'missing component file: upstream-compat/{rel}')
    for rel in m.get('selfManagedFiles', []):
        allowed_uc_rel.add(rel)
        if not (root / 'upstream-compat' / rel).is_file():
            errors.append(f'missing selfManaged file: upstream-compat/{rel}')

    fac_rel = m['sourceSets']['facadeFile']
    if fac_rel.startswith('upstream-compat/'):
        allowed_uc_rel.add(fac_rel.removeprefix('upstream-compat/'))
        if not (root / fac_rel).is_file():
            errors.append(f'missing facade file: {fac_rel}')

    for ext in m.get('externalUpstreamWorkarounds', []):
        for rel in ext.get('files', []):
            if not (root / rel).is_file():
                errors.append(f'missing external workaround file (tracked only, expected present): {rel}')

    for h in m['nativeHooks']:
        text = (root / h['file']).read_text(encoding='utf-8')
        n = text.count(h['anchor'])
        if n != 1:
            errors.append(f"nativeHook {h['file']}#{h['id']} expected count==1, got {n}")
    for dh in m.get('rootDocsHooks', []):
        text = (root / dh['file']).read_text(encoding='utf-8')
        n = text.count(dh['exactBlock'])
        if n != 1:
            errors.append(f"rootDocsHook {dh['file']}#{dh['id']} expected count==1, got {n}")

    # P2-4 lockfile / runner / in-repo Robolectric test placement guards
    uc_dir = root / 'upstream-compat'
    pkg_p = uc_dir / 'tests' / 'package.json'
    lock_p = uc_dir / 'tests' / 'package-lock.json'
    run_p = uc_dir / 'tests' / 'run-verify.cjs'
    if pkg_p.is_file():
        pkg = json.loads(pkg_p.read_text(encoding='utf-8'))
        if pkg.get('private') is not True or pkg.get('dependencies', {}).get('playwright-core') != '1.66.1':
            errors.append('package.json must be private:true with exact playwright-core 1.66.1')
    if lock_p.is_file():
        lock = json.loads(lock_p.read_text(encoding='utf-8'))
        if lock.get('lockfileVersion') != 3 or 'integrity' not in json.dumps(lock):
            errors.append('package-lock.json must be lockfileVersion 3 with integrity hashes')
    if not run_p.is_file():
        errors.append('missing tests/run-verify.cjs')

    uc_tests = uc_dir / 'tests' / 'com' / 'kimbox'
    robocov = {
        'DraftSlashCompatTest.kt': 'remove_draft_slash_menu',
        'WorkspaceTrustIssue36Test.kt': 'remove_problem_5_only',
        'WorkspaceTrustSettingsIssue36Test.kt': 'remove_problem_5_only',
        'OfflineRevocationNativeIssue36Test.kt': 'remove_problem_5_only',
        'DeviceSwitchIssue36Test.kt': 'remove_problem_2_entirely',
        'SettingsBridgeIssue36Test.kt': 'remove_problem_3_only',
    }
    for fn, prof in robocov.items():
        rel_test = f'tests/com/kimbox/{fn}'
        if not (uc_tests / fn).is_file():
            errors.append(f'missing Robolectric test in upstream-compat/tests: {rel_test}')
        prof_ops = m['removalProfiles'].get(prof, [])
        deleted = {op['path'] for op in prof_ops if op['op'] == 'deleteFile'}
        if f'upstream-compat/{rel_test}' not in deleted:
            errors.append(f'{rel_test} not in deleteFile of profile {prof}')

    uc_readme = (uc_dir / 'README.md').read_text(encoding='utf-8') if (uc_dir / 'README.md').is_file() else ''
    for needle in ('#### `.cjs` 一键运行与依赖锁定', 'npm run verify:desktop-settings', 'npm run verify:keyboard'):
        if needle not in uc_readme:
            errors.append(f'upstream-compat/README.md missing expected section/command: {needle}')

    gs = m['sourceSets']
    gr = (root / gs['gradleFile']).read_text(encoding='utf-8')
    if gr.count(gs['exactBlock']) != 1:
        errors.append('sourceSets exactBlock not found exactly once in ' + gs['gradleFile'])

    uc_dir = root / 'upstream-compat'
    if uc_dir.is_dir():
        actual = set()
        for p in uc_dir.rglob('*'):
            if not p.is_file():
                continue
            rel_p = p.relative_to(uc_dir)
            if 'node_modules' in rel_p.parts or '__pycache__' in rel_p.parts or p.suffix == '.pyc':
                continue
            actual.add(str(rel_p))
        orphans = sorted(actual - allowed_uc_rel)
        if orphans:
            errors.append(f'unlisted files in upstream-compat (add to manifest components/selfManagedFiles): {orphans}')

    # Completeness guard: removing all nativeHook anchor strings must leave zero upstream-compat symbol references.
    native_paths = sorted({h['file'] for h in m['nativeHooks'] if h['file'].endswith('.kt')})
    for rel in native_paths:
        txt = (root / rel).read_text(encoding='utf-8')
        for h in m['nativeHooks']:
            if h['file'] == rel:
                txt = txt.replace(h['anchor'], '')
        if rel.endswith('build.gradle.kts'):
            continue
        for tok in COMMON_NATIVE_TOKENS + ['ACTION_TRUST_WORKSPACE', 'ACTION_UNTRUST_WORKSPACE', 'EXTRA_PENDING_ONLY_REVOKE']:
            if tok in txt:
                errors.append(f'unmanifested native residue {tok!r} in {rel} after stripping known nativeHooks anchors')
    return errors


def simulate_profile(m, root, name):
    if name not in m['removalProfiles']:
        raise AssertionError(f'unknown profile {name!r}; available: {sorted(m["removalProfiles"])}')
    ops = m['removalProfiles'][name]
    changed_text = {}
    deleted_files = set()
    deleted_dirs = set()

    def read_virtual(rel):
        if rel in deleted_files:
            raise AssertionError(f'reading already deleted file: {rel}')
        for d in deleted_dirs:
            if rel.startswith(d.rstrip('/') + '/'):
                raise AssertionError(f'reading file inside deleted dir: {rel}')
        if rel in changed_text:
            return changed_text[rel]
        p = root / rel
        if not p.is_file():
            raise AssertionError(f'missing target file: {rel}')
        return p.read_text(encoding='utf-8')

    for i, op in enumerate(ops):
        kind = op['op']
        rel = safe_rel(op['path'])
        if kind == 'replaceOnce':
            cur = read_virtual(rel)
            count = cur.count(op['old'])
            if count != 1:
                raise AssertionError(f'op#{i} {op.get("label")}: expected old count==1, got {count} in {rel}')
            changed_text[rel] = cur.replace(op['old'], op['new'], 1)
        elif kind == 'deleteFile':
            read_virtual(rel)
            deleted_files.add(rel)
            changed_text.pop(rel, None)
        elif kind == 'deleteDirectory':
            if not (root / rel).is_dir() and rel not in deleted_dirs:
                raise AssertionError(f'missing target directory: {rel}')
            deleted_dirs.add(rel)
            for k in list(changed_text):
                if k.startswith(rel.rstrip('/') + '/'):
                    del changed_text[k]
        else:
            raise AssertionError(f'unsupported op: {kind}')
    return changed_text, deleted_files, deleted_dirs


def apply_profile(m, root, name):
    changed_text, deleted_files, deleted_dirs = simulate_profile(m, root, name)
    # Only touch disk after every op has succeeded in-memory.
    for d in sorted(deleted_dirs, key=len, reverse=True):
        target = root / d
        if target.exists():
            shutil.rmtree(target)
    for rel in sorted(deleted_files):
        p = root / rel
        if p.exists():
            p.unlink()
    for rel, text in changed_text.items():
        (root / rel).write_text(text, encoding='utf-8')


def check_removed(m, root, name):
    if name not in m['removalProfiles']:
        return [f'unknown profile {name!r}']
    errors = []
    tokens = forbidden_tokens_for(name)
    scan_rel = [h['file'] for h in m['nativeHooks']]
    docs = {'README.md', *(h['file'] for h in m.get('rootDocsHooks', []))}
    scan_rel.extend(docs)
    if name == 'remove_all_5_steps':
        scan_rel.append(m['sourceSets']['gradleFile'])
    fac_rel = m['sourceSets']['facadeFile']
    for rel in sorted(set(scan_rel)):
        p = root / rel
        if not p.is_file():
            continue
        txt = p.read_text(encoding='utf-8')
        for tok in tokens:
            if tok in txt:
                errors.append(f'forbidden token {tok!r} still in {rel}')

    if name in ('remove_problem_2_local_fake_only', 'remove_problem_2_entirely', 'remove_problem_5_only'):
        for rel in sorted(set(scan_rel)):
            p = root / rel
            if not p.is_file() or rel in docs:
                continue
            txt = p.read_text(encoding='utf-8')
            for tok in COMMON_NATIVE_TOKENS if name == 'remove_all_5_steps' else []:
                if tok in txt:
                    errors.append(f'unexpected {tok!r} in {rel}')
    if name in ('remove_problem_1_then_3', 'remove_problem_3_then_1'):
        for hook in m['nativeHooks']:
            if 'UpstreamCompat.onPageFinished' in hook['anchor']:
                text = (root / hook['file']).read_text(encoding='utf-8')
                if 'UpstreamCompat.onPageFinished' not in text:
                    errors.append(f"missing shared page hook in {hook['file']}")
        if 'DraftSlashCompat.onPageFinished' not in (root / fac_rel).read_text(encoding='utf-8'):
            errors.append('missing draft slash menu hook in UpstreamCompat.kt')
    if name in ('remove_problem_5_only', 'remove_draft_slash_menu', 'remove_problem_1_then_3',
                'remove_problem_3_then_1') and (root / fac_rel).is_file():
        ftxt = (root / fac_rel).read_text(encoding='utf-8')
        for tok in tokens:
            if tok in ftxt:
                errors.append(f'forbidden token {tok!r} still in UpstreamCompat.kt')

    # Verify exact post-state of every manifest operation on disk.
    for i, op in enumerate(m['removalProfiles'][name]):
        rel = op['path']
        p = root / rel
        if op['op'] == 'deleteFile':
            if p.exists():
                errors.append(f'deleteFile target still exists (op#{i}): {rel}')
        elif op['op'] == 'deleteDirectory':
            if p.exists():
                errors.append(f'deleteDirectory target still exists (op#{i}): {rel}')
        elif op['op'] == 'replaceOnce':
            if not p.is_file():
                errors.append(f'replaceOnce target file missing (op#{i}): {rel}')
                continue
            txt = p.read_text(encoding='utf-8')
            if op['old'] not in op['new'] and op['old'] in txt:
                errors.append(f'replaceOnce old anchor still present (op#{i} {op.get("label")}): {rel}')
            if op['new'] and op['new'] not in txt:
                errors.append(f'replaceOnce new text missing (op#{i} {op.get("label")}): {rel}')

    # Verify manifest expectedRemovedTests matches the checker-owned expected delta for this profile.
    expected_removed = EXPECTED_REMOVED_TESTS[name]
    meta = m.get('profileMeta', {}).get(name, {})
    val = meta.get('expectedRemovedTests') if isinstance(meta, dict) else None
    if type(val) is not int or val != expected_removed:
        errors.append(f'profileMeta.expectedRemovedTests expected {expected_removed}, got {val!r}')
    return errors


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--root', default='.', help='repo root')
    ap.add_argument('--manifest', help='explicit manifest.json path')
    ap.add_argument('--check', action='store_true', help='check unmodified tree against manifest anchors and files')
    ap.add_argument('--apply', metavar='PROFILE', help='apply profile after full in-memory preflight')
    ap.add_argument('--check-removed', metavar='PROFILE', help='verify a profile has been applied cleanly with zero residue')
    args = ap.parse_args()
    root = Path(args.root).resolve()
    try:
        m = load_manifest(root, args.manifest)
    except Exception as e:
        print(f'FAILED to load manifest: {e}')
        return 2
    rc = 0
    if args.check:
        errors = check_present(m, root)
        print('CHECK_PRESENT:', 'PASS' if not errors else 'FAIL')
        for e in errors:
            print(' -', e)
        rc |= 1 if errors else 0
    if args.apply:
        try:
            apply_profile(m, root, args.apply)
            print('APPLY:', args.apply, 'OK (in-memory preflight passed before any write)')
        except Exception as e:
            print('APPLY FAILED (no files modified):', e)
            return 2
    if args.check_removed:
        errors = check_removed(m, root, args.check_removed)
        print('CHECK_REMOVED:', args.check_removed, 'PASS' if not errors else 'FAIL')
        for e in errors:
            print(' -', e)
        rc |= 1 if errors else 0
    if not (args.check or args.apply or args.check_removed):
        ap.print_help()
        return 2
    return rc


if __name__ == '__main__':
    sys.exit(main())
