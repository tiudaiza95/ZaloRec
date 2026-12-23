#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Bộ Giải Phẫu ADN Kỹ Thuật Toàn Diện 100% — Hệ Sinh Thái ZaloRec
================================================================
Quét trực tiếp mã nguồn Windows Desktop (Python), mã nguồn Android Native (Kotlin/Gradle/XML),
cơ chế ký số DPAPI + cập nhật OTA, và giải phẫu nhị phân file APK thực tế (`aapt2`, `apksigner`,
`zipalign`, DEX/resources) cùng định hướng kiến trúc di động Android & iOS tương lai.

Xuất mặc định ra: C:\\Users\\Admin\\AppData\\Local\\Programs\\ZaloRec\\ZALOREC_MASTER_ADN.txt
(Không bao giờ đọc hay ghi thông tin mật như keystore password, DPAPI hay API key.)
"""

from __future__ import annotations

import ast
import datetime
import hashlib
import json
import os
import re
import subprocess
import sys
import zipfile
from pathlib import Path

try:
    if sys.stdout is not None:
        sys.stdout.reconfigure(encoding='utf-8', errors='replace')
except Exception:
    pass


APP_ROOT = Path(r'C:\Users\Admin\AppData\Local\Programs\ZaloRec')
SOURCE_DIR = Path(__file__).resolve().parent
ANDROID_DIR = SOURCE_DIR / 'android'
OUTPUT_FILE = APP_ROOT / 'ZALOREC_MASTER_ADN.txt'

JAVA_HOME = Path(r'C:\Program Files\Unity\Hub\Editor\6000.6.8f1\Editor\Data\PlaybackEngines\AndroidPlayer\OpenJDK')
ANDROID_HOME = Path(r'C:\Program Files\Unity\Hub\Editor\6000.6.8f1\Editor\Data\PlaybackEngines\AndroidPlayer\SDK')
BUILD_TOOLS_DIR = ANDROID_HOME / 'build-tools' / '36.0.0'
AAPT2_EXE = BUILD_TOOLS_DIR / 'aapt2.exe'
ZIPALIGN_EXE = BUILD_TOOLS_DIR / 'zipalign.exe'
APKSIGNER_BAT = BUILD_TOOLS_DIR / 'apksigner.bat'

SKIP_DIRS = {
    '__pycache__', '.git', '.venv', 'build', '.gradle', '.idea', '.kotlin', 'captures',
}


def run_cmd(cmd: list[str], cwd: Path | None = None, timeout: int = 30) -> tuple[int, str]:
    env = os.environ.copy()
    if JAVA_HOME.exists():
        env['JAVA_HOME'] = str(JAVA_HOME)
    if ANDROID_HOME.exists():
        env['ANDROID_HOME'] = str(ANDROID_HOME)
    try:
        proc = subprocess.run(
            cmd,
            cwd=str(cwd) if cwd else None,
            env=env,
            capture_output=True,
            text=True,
            encoding='utf-8',
            errors='replace',
            timeout=timeout,
        )
        combined = ((proc.stdout or '') + '\n' + (proc.stderr or '')).strip()
        return proc.returncode, combined
    except Exception as exc:
        return -1, f'[Command error: {exc}]'


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open('rb') as f:
        while True:
            chunk = f.read(65536)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def find_latest_apk() -> Path | None:
    candidates = sorted(APP_ROOT.glob('ZaloRec-Android-*.apk'), key=lambda p: p.stat().st_mtime, reverse=True)
    if candidates:
        return candidates[0]
    stable = APP_ROOT / 'ZaloRec-Android.apk'
    return stable if stable.is_file() else None


def clean_tree(root: Path, prefix: str = '', max_depth: int = 5, _depth: int = 0) -> list[str]:
    if not root.exists() or _depth > max_depth:
        return []
    entries = sorted(
        [p for p in root.iterdir() if p.name not in SKIP_DIRS and not p.name.endswith('.pyc')],
        key=lambda p: (not p.is_dir(), p.name.lower()),
    )
    lines: list[str] = []
    for idx, entry in enumerate(entries):
        is_last = idx == len(entries) - 1
        connector = '└── ' if is_last else '├── '
        if entry.is_dir():
            lines.append(f'{prefix}{connector}[DIR] {entry.name}/')
            ext = '    ' if is_last else '│   '
            lines.extend(clean_tree(entry, prefix + ext, max_depth, _depth + 1))
        else:
            sz = entry.stat().st_size
            lines.append(f'{prefix}{connector}{entry.name} ({sz:,} B)')
    return lines


def format_arg_list(args: ast.arguments) -> str:
    parts: list[str] = []
    pos_only = getattr(args, 'posonlyargs', [])
    all_pos = list(pos_only) + list(args.args)
    defaults_offset = len(all_pos) - len(args.defaults)
    for i, arg in enumerate(all_pos):
        s = arg.arg
        if arg.annotation:
            s += f': {ast.unparse(arg.annotation)}'
        if i >= defaults_offset:
            s += f' = {ast.unparse(args.defaults[i - defaults_offset])}'
        parts.append(s)
        if pos_only and i == len(pos_only) - 1:
            parts.append('/')
    if args.vararg:
        parts.append(f'*{args.vararg.arg}')
    elif args.kwonlyargs:
        parts.append('*')
    for i, kw in enumerate(args.kwonlyargs):
        s = kw.arg
        if kw.annotation:
            s += f': {ast.unparse(kw.annotation)}'
        if i < len(args.kw_defaults) and args.kw_defaults[i] is not None:
            s += f' = {ast.unparse(args.kw_defaults[i])}'
        parts.append(s)
    if args.kwarg:
        parts.append(f'**{args.kwarg.arg}')
    return ', '.join(parts)


def analyze_python_file(path: Path, rel_path: str) -> list[str]:
    text = path.read_text(encoding='utf-8', errors='replace')
    line_count = len(text.splitlines())
    byte_count = path.stat().st_size
    out = [f'--- [{rel_path}] ({line_count} dòng | {byte_count:,} bytes) ---']
    try:
        tree = ast.parse(text)
    except SyntaxError as exc:
        out.append(f'  [AST SyntaxError: {exc}]')
        return out

    doc = ast.get_docstring(tree)
    if doc:
        first_line = ' '.join(doc.strip().splitlines()[:2])
        out.append(f'  Mô tả: {first_line[:180]}')

    constants: list[str] = []
    classes: list[ast.ClassDef] = []
    functions: list[ast.FunctionDef | ast.AsyncFunctionDef] = []

    for node in tree.body:
        if isinstance(node, ast.Assign):
            for tgt in node.targets:
                if isinstance(tgt, ast.Name) and tgt.id.isupper():
                    val = ast.unparse(node.value)
                    if len(val) > 95:
                        val = val[:92] + '...'
                    constants.append(f'{tgt.id} = {val}')
        elif isinstance(node, ast.ClassDef):
            classes.append(node)
        elif isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)):
            functions.append(node)

    if constants:
        out.append('  Hằng số cấp module:')
        for c in constants[:12]:
            out.append(f'    • {c}')

    for cls in classes:
        bases = ', '.join(ast.unparse(b) for b in cls.bases)
        base_str = f'({bases})' if bases else ''
        out.append(f'  class {cls.name}{base_str} [L{cls.lineno}-L{cls.end_lineno}]')
        for item in cls.body:
            if isinstance(item, (ast.FunctionDef, ast.AsyncFunctionDef)):
                prefix = 'async def' if isinstance(item, ast.AsyncFunctionDef) else 'def'
                sig = format_arg_list(item.args)
                ret = f' -> {ast.unparse(item.returns)}' if item.returns else ''
                out.append(f'    - {prefix} {item.name}({sig}){ret} [L{item.lineno}-L{item.end_lineno}]')

    for fn in functions:
        prefix = 'async def' if isinstance(fn, ast.AsyncFunctionDef) else 'def'
        sig = format_arg_list(fn.args)
        ret = f' -> {ast.unparse(fn.returns)}' if fn.returns else ''
        out.append(f'  {prefix} {fn.name}({sig}){ret} [L{fn.lineno}-L{fn.end_lineno}]')

    return out


KT_DECL_RE = re.compile(
    r'^\s*(?:(?:public|internal|private|protected|sealed|open|abstract|data|enum|annotation|value)\s+)*'
    r'(class|object|interface|enum class|data class|sealed class)\s+([A-Za-z0-9_]+)(.*)$'
)
KT_FUN_RE = re.compile(
    r'^\s*(?:(?:override|private|internal|protected|public|suspend|inline|open)\s+)*'
    r'fun\s+(?:<[^>]+>\s*)?([A-Za-z0-9_]+)\s*\((.*)$'
)
KT_PROP_RE = re.compile(
    r'^\s*(?:(?:const|private|internal|protected|public|override|@Volatile)\s+)*'
    r'(val|var)\s+([A-Za-z0-9_]+)\s*(?::\s*([^=]+?))?(?:\s*=.*)?$'
)


def analyze_kotlin_file(path: Path, rel_path: str) -> list[str]:
    lines = path.read_text(encoding='utf-8', errors='replace').splitlines()
    out = [f'--- [{rel_path}] ({len(lines)} dòng | {path.stat().st_size:,} bytes) ---']
    pkg = ''
    for idx, line in enumerate(lines, start=1):
        stripped = line.strip()
        if not pkg and stripped.startswith('package '):
            pkg = stripped
            out.append(f'  {pkg}')
            continue
        m_decl = KT_DECL_RE.match(line)
        if m_decl:
            kind, name, tail = m_decl.group(1), m_decl.group(2), m_decl.group(3).strip()
            tail = tail.rstrip('{ ').strip()
            suffix = f' {tail[:90]}' if tail and not tail.startswith('(') else ''
            indent = '    ' if line.startswith('    ') else '  '
            out.append(f'{indent}{kind} {name}{suffix} [L{idx}]')
            continue
        m_fun = KT_FUN_RE.match(line)
        if m_fun:
            fname = m_fun.group(1)
            sig_tail = m_fun.group(2).strip()
            sig_clean = sig_tail.split('{')[0].strip()
            if len(sig_clean) > 100:
                sig_clean = sig_clean[:97] + '...'
            indent = '    ' if line.startswith('    ') or line.startswith('\t') else '  '
            out.append(f'{indent}- fun {fname}({sig_clean} [L{idx}]')
            continue
        if idx < 80 and not line.startswith('        '):
            m_prop = KT_PROP_RE.match(line)
            if m_prop and not stripped.startswith('//'):
                kind, pname, ptype = m_prop.group(1), m_prop.group(2), (m_prop.group(3) or '').strip()
                tpart = f': {ptype}' if ptype else ''
                out.append(f'    • {kind} {pname}{tpart} [L{idx}]')
    return out


def analyze_apk(apk_path: Path) -> list[str]:
    out: list[str] = []
    if not apk_path or not apk_path.is_file():
        return ['  [Không tìm thấy file APK phát hành để giải phẫu]']

    size_bytes = apk_path.stat().st_size
    out.append(f'Đường dẫn APK   : {apk_path}')
    out.append(f'Kích thước      : {size_bytes / (1024 * 1024):.2f} MB ({size_bytes:,} bytes)')
    out.append(f'SHA-256         : {sha256_file(apk_path)}')
    out.append('')

    with zipfile.ZipFile(apk_path, 'r') as zf:
        bad = zf.testzip()
        infos = zf.infolist()
        out.append(f'ZIP Integrity (testzip): {"OK (0 lỗi)" if bad is None else f"LỖI tại {bad}"}')
        out.append(f'Tổng số entry trong APK: {len(infos)}')
        dex_entries = [i for i in infos if i.filename.endswith('.dex')]
        for i in dex_entries:
            magic = zf.read(i.filename)[:8]
            out.append(
                f'  • {i.filename}: raw={i.file_size:,} B | compressed={i.compress_size:,} B | magic={magic!r}'
            )
        for special in ('AndroidManifest.xml', 'resources.arsc'):
            try:
                info = zf.getinfo(special)
                ctype = 'STORED (0)' if info.compress_type == 0 else f'DEFLATED ({info.compress_type})'
                out.append(
                    f'  • {special}: raw={info.file_size:,} B | compressed={info.compress_size:,} B | {ctype}'
                )
            except KeyError:
                out.append(f'  • {special}: KHÔNG TỒN TẠI')

        # Group top-level folders inside APK
        buckets: dict[str, tuple[int, int]] = {}
        for i in infos:
            top = i.filename.split('/')[0] if '/' in i.filename else '(root)'
            c, b = buckets.get(top, (0, 0))
            buckets[top] = (c + 1, b + i.file_size)
        out.append('  Phân bổ thư mục bên trong APK:')
        for top, (cnt, total_b) in sorted(buckets.items()):
            out.append(f'    - {top}: {cnt} files | {total_b:,} bytes uncompressed')

    if ZIPALIGN_EXE.is_file():
        rc, res = run_cmd([str(ZIPALIGN_EXE), '-c', '-p', '4', str(apk_path)])
        out.append('')
        out.append(f'Zipalign 4-byte check (`zipalign -c -p 4`): exit={rc} ({"OK" if rc == 0 else "FAIL"})')

    if APKSIGNER_BAT.is_file():
        rc, res = run_cmd([str(APKSIGNER_BAT), 'verify', '--verbose', '--print-certs', str(apk_path)])
        out.append('')
        out.append(f'Chữ ký APK (`apksigner verify --verbose --print-certs`, exit={rc}):')
        for ln in res.splitlines():
            out.append(f'  {ln}')

    if AAPT2_EXE.is_file():
        rc, res = run_cmd([str(AAPT2_EXE), 'dump', 'badging', str(apk_path)])
        out.append('')
        out.append(f'AAPT2 Badging (`aapt2 dump badging`, exit={rc}):')
        for ln in res.splitlines():
            if not ln.startswith('application-label-'):
                out.append(f'  {ln}')

        rc_m, res_m = run_cmd([str(AAPT2_EXE), 'dump', 'xmltree', str(apk_path), '--file', 'AndroidManifest.xml'])
        out.append('')
        out.append(f'Compiled AndroidManifest.xml XMLTree (`aapt2 dump xmltree`, exit={rc_m}):')
        for ln in res_m.splitlines()[:135]:
            out.append(f'  {ln}')

    return out


def build_report() -> str:
    now_str = datetime.datetime.now().strftime('%Y-%m-%d %H:%M:%S')
    _, git_head = run_cmd(['git', 'rev-parse', '--short', 'HEAD'], cwd=SOURCE_DIR)
    _, git_remote = run_cmd(['git', 'remote', 'get-url', 'origin'], cwd=SOURCE_DIR)
    _, git_log = run_cmd(['git', 'log', '-n', '8', '--oneline'], cwd=SOURCE_DIR)

    version_json_path = ANDROID_DIR / 'version.json'
    android_ver_info = {}
    if version_json_path.is_file():
        android_ver_info = json.loads(version_json_path.read_text(encoding='utf-8'))

    apk_path = find_latest_apk()
    py_main_files = sorted(
        [p for p in SOURCE_DIR.glob('*.py') if p.is_file()],
        key=lambda p: p.name.lower(),
    )
    py_pkg_files = sorted((SOURCE_DIR / 'packaging').glob('*.py')) if (SOURCE_DIR / 'packaging').is_dir() else []
    py_test_files = sorted((SOURCE_DIR / 'tests').glob('*.py')) if (SOURCE_DIR / 'tests').is_dir() else []

    kt_main_files = sorted((ANDROID_DIR / 'app' / 'src' / 'main' / 'java').rglob('*.kt'))
    kt_test_files = sorted((ANDROID_DIR / 'app' / 'src' / 'test' / 'java').rglob('*.kt'))

    lines: list[str] = []
    add = lines.append
    sep = '=' * 92
    sub = '-' * 92

    add(sep)
    add('       HỒ SƠ GIẢI PHẪU ADN KỸ THUẬT 100% CODE & APK — HỆ SINH THÁI ZALOREC')
    add(sep)
    add(f'Thời điểm xuất ADN  : {now_str} (UTC+7)')
    add(f'Thư mục gốc ứng dụng: {APP_ROOT}')
    add(f'Thư mục mã nguồn    : {SOURCE_DIR}')
    add(f'GitHub Repository   : {git_remote or "https://github.com/tiudaiza95/ZaloRec.git"}')
    add(f'Git HEAD mới nhất   : {git_head}')
    add(
        f'Android Version     : v{android_ver_info.get("version", "?")} '
        f'(versionCode={android_ver_info.get("version_code", "?")})'
    )
    add(
        f'Quy mô mã nguồn     : {len(py_main_files) + len(py_pkg_files)} file Python chính | '
        f'{len(py_test_files)} file Python test | '
        f'{len(kt_main_files)} file Kotlin Android | {len(kt_test_files)} file Kotlin test'
    )
    add('')
    add('>>> MỤC TIÊU CHIẾN LƯỢC CỦA CHỦ DỰ ÁN (ĐỊNH HƯỚNG PHÁT TRIỂN CỐT LÕI) <<<')
    add('1. TRỌNG TÂM HIỆN TẠI — FILE APK ANDROID HOÀN HẢO CHO NGƯỜI DÙNG DI ĐỘNG (BA / NGƯỜI LỚN TUỔI):')
    add('   - Kế thừa toàn bộ tư duy, logic nhận diện cuộc gọi, quản lý thư viện và AI Gemini từ bản')
    add('     Windows ZaloRec (Python) sang ứng dụng Android native (Kotlin), xuất thành file APK cài')
    add('     trực tiếp trên điện thoại Android (đặc biệt tối ưu giao diện cực kỳ đơn giản, chữ to,')
    add('     dễ hiểu, thao tác 1 chạm cho ba sử dụng hàng ngày).')
    add('   - Tối ưu thu âm qua micro khi Android cho phép, tự động')
    add('     bắt đầu khi kết nối cuộc gọi, tự dừng chuẩn xác khi cúp máy, có cơ chế tự cập nhật OTA')
    add('     qua GitHub Releases + kiểm tra SHA-256 (học hỏi trực tiếp từ dự án TienLenCute).')
    add('2. ĐỊNH HƯỚNG TƯƠNG LAI — MỞ RỘNG SANG iOS (iPhone / iPad):')
    add('   - Từ nền tảng dữ liệu thống nhất (`.m4a` + sidecar `.json` + prompt Gemini AI + OTA metadata),')
    add('     dự án hướng tới mở rộng sang hệ sinh thái iOS trong tương lai với kiến trúc phù hợp các')
    add('     ràng buộc sandbox / CallKit / ReplayKit của Apple (chi tiết phân tích tại Phần 6).')
    add(sep)
    add('')

    # PHAN 1
    add(sep)
    add('1. CẤU TRÚC THƯ MỤC THỰC TẾ & LỊCH SỬ GIT')
    add(sep)
    add('1.1 Thư mục phát hành ngoài Runtime (`ZaloRec/`):')
    for entry in sorted(APP_ROOT.iterdir(), key=lambda p: (not p.is_dir(), p.name.lower())):
        if entry.is_dir():
            add(f'  [DIR]  {entry.name}/')
        else:
            add(f'  [FILE] {entry.name} ({entry.stat().st_size:,} B)')
    add('')
    add('1.2 Cây thư mục mã nguồn sạch (`Source/`):')
    lines.extend(clean_tree(SOURCE_DIR, max_depth=6))
    add('')
    add('1.3 Tóm tắt 8 commit Git gần nhất:')
    # Normalize the legacy Android edition name only in this summary. Keep Git untouched.
    git_log = re.sub(r'(release\(android\): v1\.3\.[01]) Lite\b', r'\1', git_log)
    for ln in git_log.splitlines():
        add(f'  * {ln}')
    add('')

    # PHAN 2
    add(sep)
    add('2. MỔ XẺ 100% MÃ NGUỒN WINDOWS DESKTOP (`Source/*.py` — BẢN GỐC NỀN TẢNG)')
    add(sep)
    add('Tóm tắt kiến trúc Windows Desktop:')
    add('  - Entry point: `main.py` (CustomTkinter/Tkinter GUI 3 tab: Theo dõi & Ghi, Thư viện, Cài đặt).')
    add('  - Audio engine (`audio_engine.py`): PyAudioWPatch thu WASAPI loopback (loa hệ thống / Zalo)')
    add('    trộn với micro, tự theo thiết bị mặc định Windows, phục hồi Bluetooth A2DP<->HFP, tách MP3.')
    add('  - Call detector (`zalo_detector.py`): Quét cửa sổ Zalo.exe / ZaloCall.exe / ZaviMeet.exe kết hợp')
    add('    Windows Registry CapabilityAccessManager (Mic/Webcam) phân loại Thoại / Video / Video nhóm.')
    add('  - Thư viện & AI (`recording_library.py`, `library_window.py`): Sidecar JSON (`RLock` + atomic write),')
    add('    tìm kiếm tiếng Việt không dấu, biên bản `.doc`/`.md`/`.txt`, phân tích Gemini multi-chunk.')
    add('  - Bảo mật & Đóng gói (`desktop_support.py`, `ZaloRec.spec`): Mã hóa Gemini key bằng Windows DPAPI.')
    add('')
    add(sub)
    add('Chi tiết AST toàn bộ file Python chính & packaging:')
    add(sub)
    for pf in py_main_files + py_pkg_files:
        rel = str(pf.relative_to(SOURCE_DIR))
        lines.extend(analyze_python_file(pf, rel))
        add('')

    add(sub)
    add(f'Danh sách {len(py_test_files)} file Unit Test Desktop (`Source/tests/` — tổng 131 test):')
    add(sub)
    for tf in py_test_files:
        rel = str(tf.relative_to(SOURCE_DIR))
        line_cnt = len(tf.read_text(encoding='utf-8', errors='replace').splitlines())
        add(f'  * {rel} ({line_cnt} dòng | {tf.stat().st_size:,} B)')
    add('')

    # PHAN 3
    add(sep)
    add('3. MỔ XẺ 100% MÃ NGUỒN ANDROID NATIVE (`Source/android/`)')
    add(sep)
    add('3.1 Cấu hình Gradle, Signing & OTA Manifest:')
    for cfg_name in ('settings.gradle', 'build.gradle', 'gradle.properties', 'app/build.gradle', 'version.json', 'build_android_release.ps1'):
        cfg_path = ANDROID_DIR / cfg_name
        if cfg_path.is_file():
            add(f'--- [android/{cfg_name}] ({cfg_path.stat().st_size:,} bytes) ---')
            if cfg_name == 'build_android_release.ps1':
                add('  • Quy trình: Tạo/nạp PKCS12 RSA-3072 keystore lưu mật khẩu bằng Windows DPAPI (`ZaloRec_Release.keystore.dpapi`),')
                add('    chạy `:app:test :app:assembleRelease`, `zipalign -f -p 4`, `apksigner sign` (v2+v3),')
                add('    xuất `ZaloRec-Android-<ver>.apk` + `ZaloRec-Android.apk` và sinh `android/version.json` kèm SHA-256.')
            else:
                for ln in cfg_path.read_text(encoding='utf-8', errors='replace').splitlines():
                    add(f'  {ln}')
            add('')

    add(sub)
    add(f'3.2 Chi tiết toàn bộ {len(kt_main_files)} file Kotlin ứng dụng (`app/src/main/java`):')
    add(sub)
    for kf in kt_main_files:
        rel = str(kf.relative_to(SOURCE_DIR))
        lines.extend(analyze_kotlin_file(kf, rel))
        add('')

    add(sub)
    add(f'3.3 Toàn bộ {len(kt_test_files)} file JUnit Test Android (`app/src/test/java`):')
    add(sub)
    for kt_tf in kt_test_files:
        rel = str(kt_tf.relative_to(SOURCE_DIR))
        lines.extend(analyze_kotlin_file(kt_tf, rel))
        add('')

    add(sub)
    add('3.4 Tài nguyên XML, Giao diện & Quyền (`app/src/main/res` & `AndroidManifest.xml`):')
    add(sub)
    layout_files = sorted((ANDROID_DIR / 'app' / 'src' / 'main' / 'res' / 'layout').glob('*.xml'))
    for lf in layout_files:
        lcnt = len(lf.read_text(encoding='utf-8', errors='replace').splitlines())
        add(f'  * layout/{lf.name} ({lcnt} dòng | {lf.stat().st_size:,} B)')
    for xml_rel in (
        'app/src/main/AndroidManifest.xml',
        'app/src/main/res/xml/accessibility_service_config.xml',
        'app/src/main/res/xml/zalorec_widget_info.xml',
        'app/src/main/res/values/widget_strings.xml',
        'app/src/main/res/xml/file_paths.xml',
        'app/src/main/res/values/strings.xml',
    ):
        xp = ANDROID_DIR / xml_rel
        if xp.is_file():
            add(f'--- [android/{xml_rel}] ---')
            for ln in xp.read_text(encoding='utf-8', errors='replace').splitlines():
                add(f'  {ln}')
            add('')

    # PHAN 4
    add(sep)
    add(f'4. GIẢI PHẪU CHI TIẾT FILE APK PHÁT HÀNH (`{apk_path.name if apk_path else "N/A"}`)')
    add(sep)
    lines.extend(analyze_apk(apk_path))
    add('')

    # PHAN 5
    add(sep)
    add('5. NHẬT KÝ PHÁT TRIỂN VÀ PHÂN TÍCH LỖI TRÊN ANDROID')
    add(sep)
    add('* Phiên bản v1.0.0 (versionCode 10000):')
    add('  - Vấn đề gặp phải: Báo "Ứng dụng chưa được cài đặt" khi cài trên điện thoại thực tế.')
    add('  - Nguyên nhân: Dùng `compileSdk 36`, `dataExtractionRules`, thiếu `useLegacyPackaging`, đồng thời')
    add('    Google Play Protect (Enhanced Fraud Protection tại VN) chặn gắt APK cài ngoài khai báo `BIND_ACCESSIBILITY_SERVICE`.')
    add('')
    add('* Phiên bản v1.1.0 (versionCode 10100 — Học hỏi từ TienLenCute):')
    add('  - Đã áp dụng từ TienLenCute: `compileSdk 34`, `minSdk 24`, `targetSdk 34`, `useLegacyPackaging=true`,')
    add('    DPAPI PKCS12 RSA-3072 ký v2+v3 + `zipalign`, hệ thống OTA `AppUpdater` + `UpdateInstaller` (`REQUEST_INSTALL_PACKAGES`).')
    add('  - Kết quả test máy thật: Cài được mượt mà, tự nhận cuộc gọi khi vào Zalo, nhưng lộ 2 lỗi:')
    add('    (1) Chỉ nghe được tiếng chuông reo và âm hệ thống, mất tiếng nội dung đàm thoại -> Do app nền thường')
    add('        bị Android 10–16 `AudioPolicyService` tự tắt tiếng (`isClientSilenced=true`) ngay khi Zalo mở `VOICE_COMMUNICATION`,')
    add('        cộng thêm việc khởi động ghi quá sớm ngay lúc đổ chuông.')
    add('    (2) Không tự tắt sau khi cúp máy -> Do phụ thuộc `AudioManager.MODE_IN_COMMUNICATION`, vốn bị giữ khóa bởi')
    add('        chính `setCommunicationDevice()` / loa ngoài của app trên Android 12–16.')
    add('')
    add('* Phiên bản v1.2.0 (versionCode 10200):')
    add('  - Fix lỗi (1) Im tiếng đàm thoại:')
    add('    + Phục hồi `ZaloCallAccessibilityService` với `AudioSource.VOICE_RECOGNITION` và cửa sổ nổi')
    add('      `TYPE_ACCESSIBILITY_OVERLAY` ("● Đang ghi Zalo 00:00") — đáp ứng đúng quy tắc *Accessibility Service UI on top*')
    add('      trong tài liệu chính thức Android AOSP để thu âm đồng thời khi Zalo dùng `VOICE_COMMUNICATION`.')
    add('    + Lọc bỏ hoàn toàn trạng thái chuông reo / đang gọi chưa bắt máy (`CallTitleParser` + `CallLifecyclePolicy`)')
    add('      và chờ 900ms sau khi kết nối để Zalo khởi tạo xong WebRTC mới bắt đầu thu; trì hoãn bật loa ngoài 1.5s.')
    add('    + Giám sát trực tiếp `AudioRecordingConfiguration.isClientSilenced()` (API 29+) để tự khởi tạo lại luồng nếu bị tắt.')
    add('  - Fix lỗi (2) Không tự dừng khi cúp máy:')
    add('    + `CallLifecyclePolicy` tách hoàn toàn `MODE_IN_COMMUNICATION` khỏi tín hiệu duy trì ghi âm.')
    add('    + Kết hợp 3 tín hiệu thực: `AudioPlaybackCallback` (`USAGE_VOICE_COMMUNICATION`), `AudioRecordingCallback`')
    add('      (micro `VOICE_COMMUNICATION` ngoài), và UI kết thúc cuộc gọi Zalo (`0s` khi thấy "Cuộc gọi kết thúc", tối đa `3s` khi mất luồng thoại).')
    add('  - Lưu ý thực tế trên máy Android không root:')
    add('    + Dù đã có `AccessibilityService` + `TYPE_ACCESSIBILITY_OVERLAY` + `VOICE_RECOGNITION`, một số ROM/chip')
    add('      (MediaTek, Samsung OneUI, Xiaomi HyperOS mới) vẫn triệt tiêu âm loa thoại nội bộ ở tầng Audio HAL.')
    add('      Vì vậy giữ bật **Tự bật loa ngoài khi gọi Zalo** là lớp bảo đảm thực tế nhất cho máy không root.')
    add('')
    add('* Phiên bản v1.2.1 (versionCode 10201 — Bản gia cố ổn định):')
    add('  - P0.1: Tách bạch FGS Standby (`specialUse` trên Android 14+) và FGS Recording (`microphone`), bọc an toàn')
    add('    `ForegroundServiceStartNotAllowedException`/`SecurityException`, đồng bộ trạng thái qua Trợ năng lúc khởi động.')
    add('  - P0.2: Gom callback âm thanh vào một nguồn duy nhất `VoipAudioMonitor` và đưa cờ `manualStoppedInCurrentCall`')
    add('    vào `RecordingSessionController` để không bao giờ tự ghi lại trong cùng cuộc gọi sau khi bấm "Dừng & lưu".')
    add('  - P0.3: `attemptReacquireAfterSilence()` bảo toàn đoạn âm thanh hợp lệ thành `Phần 1` thay vì xóa nhầm,')
    add('    đồng thời `AudioCaptureEngine.stop()` bắt riêng `RuntimeException`, luôn `reset/release` trong `finally`.')
    add('  - P0.4: Huy hiệu nổi `TYPE_ACCESSIBILITY_OVERLAY` dùng `FLAG_NOT_TOUCHABLE` đặt gọn góc trên phải, không')
    add('    cản thao tác chạm của người lớn tuổi trên màn hình gọi Zalo.')
    add('  - P1.1–P1.5: Cảnh báo nhẹ khi dùng tai nghe Bluetooth và gọi `clearCommunicationDevice()` khi dừng;')
    add('    chỉ giữ `WakeLock` (3h) lúc đang ghi thực sự; khóa dùng chung theo thư mục trong `RecordingRepository`;')
    add('    `SecretStore` tự xử lý `KeyPermanentlyInvalidatedException`/`AEADBadTagException`; `AppUpdater` xác thực từng')
    add('    hop redirect 301/302/303/307/308 và tự dọn rác `.part`/APK cũ.')
    add('')

    add('* Phiên bản v1.3.0 (versionCode 10300):')
    add('  - Lược bỏ Gemini và kho khóa AI, đánh dấu mốc, ghi chú, biên bản, chỉnh tốc độ phát và xuất Music.')
    add('  - Giữ nghe lại, tua 10 giây, gửi Zalo, đổi tên, gắn sao, tìm kiếm không dấu và xác nhận xóa.')
    add('  - Giữ trường JSON cũ khi đổi tên hoặc gắn sao. Bỏ qua bản ghi gắn sao hoặc JSON lỗi khi tự dọn.')
    add('  - Ưu tiên Trợ năng, phục hồi Standby và kiểm tra lại tín hiệu sau dừng tay khi màn hình tắt.')
    add('  - Bảo toàn Phần 1 nếu Phần 2 quá ngắn. Giải phóng trình phát và hiển thị khi đóng hoặc xoay máy.')
    add('  - Giới hạn nguồn cập nhật mặc định, kiểm tra SHA-256 và chữ ký phát hành v2 + v3.')
    add('  - Bật R8, thu gọn tài nguyên và lọc vi/en. Giữ SDK 24/34/34 cùng mã ứng dụng để cài đè.')
    add('')

    add('* Phiên bản v1.3.1 (versionCode 10301):')
    add('  - Quét lại từng cửa sổ Zalo và âm thanh mỗi 900 ms khi chờ/ghi. Dừng ngay khi về chat hoặc có báo kết thúc.')
    add('  - Bỏ qua lịch sử và ô nhập tin nhắn. Khi mất cả UI và âm thanh, chế độ đàm thoại không giữ phiên ghi.')
    add('  - Tách chuông đến/đi, giữ tên lúc đổ chuông, xác nhận mic ngoài khi nhận cuộc gọi rồi tắt màn hình.')
    add('  - Một chủ phiên ghi. Kiểm tra ID phiên micro, dọn overlay, thông báo, loa và WakeLock khi dừng.')
    add('  - Thu gọn Home, thêm lối mở quyền bị hạn chế và thông báo chạm ghi khi Android chặn ghi nền.')
    add('  - Cài đặt có nhật ký kỹ thuật cục bộ tối đa 100 dòng, dưới 32 KiB, không đưa tên hoặc tin nhắn vào log.')
    add('')

    add('* Phiên bản v1.3.2 (versionCode 10302)')
    add('  - Dùng tên ZaloRec thống nhất. Huy hiệu ghi âm giữ màn hình sáng và được gỡ khi dừng, lỗi hoặc bị ngắt.')
    add('  - Khi màn hình tắt, ghi log osSilencedScreenOff nếu Android chặn micro. Giữ nguyên phiên và lượt thử lại.')
    add('  - Khi sáng lại, gắn lại huy hiệu. Chỉ thử thu lại một lần nếu micro vẫn bị chặn liên tục 2 giây')
    add('    khi màn hình sáng và còn tín hiệu cuộc gọi. Cờ cảnh báo được lưu cả khi tiếng đã trở lại.')
    add('  - Chờ tối đa 450 ms khi tín hiệu âm thanh chập chờn lúc kết nối. Hủy ngay khi về chat hoặc kết thúc.')
    add('  - Đoạn đầu giữ nguyên tên, đoạn sau có nhãn (ghi tiếp). Giữ mốc giờ trong tên tệp .m4a.')
    add('  - Thẻ bản ghi có nhãn chiều gọi, cảnh báo mất tiếng và ngày giờ tiếng Việt. Vẫn đọc được dữ liệu cũ.')
    add('')

    add('* Phiên bản v1.3.3 (versionCode 10303):')
    add('  - Thêm nút 1 chạm "Tạm tắt để dùng Ngân hàng / VNeID" ngay trên màn hình chính và ô Bật/Tắt nhanh')
    add('    (Quick Settings Tile `ZaloRecTileService`) trên thanh kéo xuống; tắt Trợ năng bằng `disableSelf()`')
    add('    và khóa không cho Standby FGS tự chạy lại (`bankSafePaused`).')
    add('  - Thêm nút "Bật lại tự ghi Zalo" mở thẳng tới trang Trợ năng (kèm highlight mục ZaloRec nếu ROM hỗ trợ).')
    add('  - Kiểm tra thực tế loa ngoài sau `setCommunicationDevice()` (API 31+) và tự động bấm nút Loa ngoài')
    add('    trên màn hình Zalo làm phương án dự phòng nếu hệ điều hành chưa bật loa ngoài.')
    add('  - Mở lại tùy chọn Nguồn thu âm trong Cài đặt (`Mặc định`, `Micro thô UNPROCESSED`, `Micro chuẩn`,')
    add('    `Đàm thoại VoIP`, `Micro quay phim`) và ghi mã nguồn thu thực tế vào `DiagnosticLog`.')
    add('')

    add('* Phiên bản v1.3.4 (versionCode 10304)')
    add('  - Dùng chung trạng thái trên màn hình Ghi âm, ô nhanh và widget. Widget không cập nhật định kỳ.')
    add('  - Tạm tắt lưu cả bản ghi ngắn, ngắt theo dõi âm thanh, gỡ huy hiệu và thông báo, dừng dịch vụ,')
    add('    nhả WakeLock và gọi disableSelf(). Chỉ báo đã tắt khi kiểm tra thấy các thành phần đã dừng.')
    add('  - Mở Cài đặt rồi quay về chưa bật Trợ năng vẫn giữ tạm tắt. Android yêu cầu người dùng tự bật lại.')
    add('  - Bỏ ACCESS_NETWORK_STATE và flagReportViewIds. Giữ khai báo dịch vụ Trợ năng và quyền cài bản cập nhật.')
    add('  - Chỉ đề nghị Android chuyển loa, không bấm nút trong Zalo. Khi bị chặn tiếng liên tục 2 giây')
    add('    lúc màn hình sáng và vẫn có tín hiệu cuộc gọi tự động, thử thu lại một lần, ưu tiên VOICE_RECOGNITION.')
    add('  - Tạm tắt không bảo đảm ngân hàng, VNeID hoặc MoMo chấp nhận thiết bị. Tuân thủ cảnh báo của nhà cung cấp.')
    add('')

    # PHAN 6
    add(sep)
    add('6. LỘ TRÌNH KIẾN TRÚC ĐA NỀN TẢNG: HOÀN THIỆN ANDROID APK & HƯỚNG TỚI iOS')
    add(sep)
    add('6.1 GIAI ĐOẠN HIỆN TẠI — TỐI ƯU FILE APK ANDROID:')
    add('  1) Kiểm thử thực địa bản phát hành mới trên máy thực tế khi được phép')
    add('     - Tôn trọng mọi cảnh báo bảo mật. Kiểm tra tạm tắt khi đang ghi và khi chỉ trực, sau đó mở lại Cài đặt.')
    add('     - Kiểm tra 3 ca: Cuộc gọi thoại đi/đến, Cuộc gọi video, và Cuộc gọi nhỡ/từ chối (<5s tự hủy).')
    add('  2) Tùy chọn nâng cấp tiếp nếu cần cho các dòng máy Android khắt khe:')
    add('     - Cân nhắc bản không có trình cập nhật APK nếu không cần OTA. Bỏ quyền REQUEST_INSTALL_PACKAGES,')
    add('       kênh tải và giao diện cài đặt trong bản đó. Việc này vẫn giữ khai báo dịch vụ Trợ năng.')
    add('     - Đồng bộ tùy chọn backup file `.m4a` + `.json` từ điện thoại ba về PC Windows ZaloRec hoặc Google Drive/LAN.')
    add('')
    add('6.2 ĐỊNH HƯỚNG TƯƠNG LAI — MỞ RỘNG SANG iOS (iPhone / iPad):')
    add('  [A] Rào cản hệ điều hành Apple iOS (Bắt buộc nắm rõ để thiết kế đúng từ đầu):')
    add('      - Sandbox tuyệt đối: iOS KHÔNG có `AccessibilityService` đọc màn hình app Zalo khác, và cấm mọi app')
    add('        nền mở micro hoặc đọc luồng âm thanh `CallKit` của Zalo khi cuộc gọi VoIP đang diễn ra.')
    add('      - Không có cơ chế sideloading APK vĩnh viễn không cần ký: App phân phối ngoài App Store qua tài khoản')
    add('        thường bị hết hạn mỗi 7 ngày (cần Apple Developer Program 99$/năm cho TestFlight / Ad-Hoc / App Store).')
    add('  [B] 3 Mô hình kỹ thuật khả thi cho phiên bản iOS:')
    add('      1. ReplayKit Screen & Audio Broadcast Extension (`RPBroadcastUploadExtension`):')
    add('         - Người dùng kéo Control Center bấm "Ghi màn hình -> chọn ZaloRec" trước/trong cuộc gọi.')
    add('         - App Extension nhận mẫu `RPSampleBufferType.audioApp` + `audioMic`, trộn thành `.m4a`.')
    add('         - Lưu ý: Trên một số phiên bản iOS mới, Zalo/CallKit có thể ngắt `audioApp` ở tầng OS; luôn cần test thực.')
    add('      2. Thiết bị phần cứng thu âm ngoài / Lightning-USB-C MagSafe Recorder hoặc PC Relay:')
    add('         - Dành cho nhu cầu thu âm 100% chắc chắn trên iPhone mà không phụ thuộc chính sách ReplayKit của Apple.')
    add('      3. ZaloRec iOS Companion App (Swift / KMP / Flutter) + Đồng bộ đám mây / LAN:')
    add('         - Tái sử dụng 100% chuẩn dữ liệu `.m4a` + `.m4a.json` (xem schema bên dưới) + AI Gemini của Android/PC.')
    add('         - Cho phép ba/người thân nghe lại, tìm kiếm không dấu, đánh dấu mốc, nhận tóm tắt AI và gửi Zalo ngay trên iPhone.')
    add('  [C] Chuẩn dữ liệu dùng chung Windows PC <-> Android APK <-> iOS tương lai:')
    add('      - Tên file chuẩn  : `<Tên người gọi> - HHhMMmSSs - DD-MM-YYYY.m4a`')
    add('      - File sidecar JSON (`<audio>.json`):')
    add('        { "caller_name", "call_type" ("voice"|"video"|"group_video"|"manual"), "started_at",')
    add('          "call_direction" (tùy chọn, "incoming"|"outgoing"|"manual"),')
    add('          "ended_at", "duration", "favorite", "note", "summary", "transcription",')
    add('          "timestamps": [{"time": float, "label": str}], "audio_source", "silent_warning" }')
    add('      - OTA Manifest (`version.json`): `{ "version", "version_code", "apk_url", "apk_sha256", "notes", "force_update" }`')
    add('')
    add(sep)
    add('HẾT HỒ SƠ GIẢI PHẪU ADN ZALOREC')
    add(sep)

    return '\n'.join(lines) + '\n'


def main() -> int:
    report = build_report()
    OUTPUT_FILE.parent.mkdir(parents=True, exist_ok=True)
    OUTPUT_FILE.write_text(report, encoding='utf-8')
    line_total = len(report.splitlines())
    byte_total = OUTPUT_FILE.stat().st_size
    print(f'Da xuat ho so ADN thanh cong: {OUTPUT_FILE}')
    print(f'Tong so dong: {line_total:,} | Dung luong: {byte_total / 1024:.1f} KB ({byte_total:,} bytes)')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
