"""Best-effort, non-invasive Zalo desktop call/window detection.

Zalo does not expose a verified public desktop call event interface to this app.
Windows enumeration and OS CapabilityAccessManager media state are heuristic,
and a diagnostic snapshot helps calibrate them.
No call audio or video frames are accessed by this module.
"""
from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
import ctypes
from ctypes import wintypes
import os
import re
import sys
import unicodedata

try:
    import psutil
except ImportError:
    psutil = None

MEDIA_SESSION_KEY = -1001
DEDICATED_CALL_PROCESSES = ('zalocall.exe', 'zavimeet.exe')


@dataclass(frozen=True)
class WindowInfo:
    hwnd: int
    pid: int
    title: str
    klass: str
    width: int
    height: int
    process_name: str = ''


@dataclass(frozen=True)
class MediaActivity:
    mic_active: bool = False
    cam_active: bool = False
    mic_apps: tuple[str, ...] = ()
    cam_apps: tuple[str, ...] = ()

    @property
    def any_active(self) -> bool:
        return self.mic_active or self.cam_active


@dataclass(frozen=True)
class CallSignal:
    key: int
    kind: str
    reason: str
    call_type: str = 'voice'  # 'voice' | 'video' | 'group_video'


def plain(text: str) -> str:
    normalized = unicodedata.normalize('NFD', text.lower()).replace('đ', 'd')
    return ''.join(c for c in normalized if unicodedata.category(c) != 'Mn')


CALL_PATTERNS = (
    'cuoc goi den', 'cuoc goi di', 'dang goi', 'goi thoai', 'goi video',
    'cuoc goi video', 'cuoc goi thoai',
    'cuoc goi nhom', 'goi nhom', 'goi video nhom', 'cuoc goi video nhom',
    'incoming call', 'outgoing call', 'video call', 'voice call',
    'group call', 'group video', 'zalo video', 'zalo meeting', 'zavi',
    'chia se man hinh', 'dang chia se man hinh', 'screen share', 'sharing screen',
    'zalo call', 'calling', 'ringing', 'in a call',
)
VIDEO_CALL_PATTERNS = (
    'goi video', 'cuoc goi video', 'video call', 'goi video nhom',
    'cuoc goi video nhom', 'group video', 'zalo video', 'zalo meeting',
    'zavi', 'chia se man hinh', 'dang chia se man hinh', 'screen share', 'sharing screen',
)
GROUP_CALL_PATTERNS = (
    'cuoc goi nhom', 'goi nhom', 'goi video nhom', 'cuoc goi video nhom',
    'group call', 'group video', 'zalo meeting', 'zavi',
)
EXCLUDE_PATTERNS = (
    'cuoc goi ket thuc', 'da ket thuc', 'ket thuc cuoc goi', 'call ended',
    'call finished', 'missed call', 'khong tra loi', 'khong bat may',
    'lich su cuoc goi', 'lich su goi', 'call history', 'cuoc goi nho',
    'cai dat', 'settings', 'tin nhan', 'contact', 'danh ba',
    'trang ca nhan', 'profile', 'nhom chat', 'group chat',
    'thong tin tai khoan', 'thong tin ca nhan', 'thong tin lien he',
    'thong tin nhom', 'account info', 'user info', 'contact info',
    'xem anh', 'trinh xem anh', 'photo viewer', 'image viewer',
    'chia se tep', 'chia se anh', 'chia se tin nhan', 'chia se lien ket', 'chia se vi tri',
    'share file', 'share photo', 'share link', 'share message',
    'chon tep', 'file picker', 'dang nhap', 'login',
)


def looks_like_call_title(title: str) -> bool:
    s = plain(title)
    return bool(s) and not any(t in s for t in EXCLUDE_PATTERNS) and any(
        re.search(r'(?<!\w)' + re.escape(t) + r'(?!\w)', s) for t in CALL_PATTERNS)


def classify_call_type(title: str = '', process_name: str = '', media: MediaActivity | None = None) -> str:
    s = plain(title or '')
    proc = (process_name or '').lower()
    if proc == 'zavimeet.exe' or any(re.search(r'(?<!\w)' + re.escape(t) + r'(?!\w)', s) for t in GROUP_CALL_PATTERNS):
        return 'group_video'
    if (media and media.cam_active) or any(re.search(r'(?<!\w)' + re.escape(t) + r'(?!\w)', s) for t in VIDEO_CALL_PATTERNS):
        return 'video'
    return 'voice'


def is_call_process_window(window: WindowInfo, allow_pip: bool = False) -> bool:
    """A generic Zalo/chat window is never enough evidence to record."""
    min_w, min_h = (110, 65) if allow_pip else (275, 170)
    return (window.process_name.lower() in DEDICATED_CALL_PROCESSES
            and window.width >= min_w and window.height >= min_h
            and not any(t in plain(window.title) for t in EXCLUDE_PATTERNS))


def is_zalo_process(name: str) -> bool:
    name = name.lower().removesuffix('.exe')
    return name in ('zalo', 'zalopc', 'zalodesktop', 'zalocall', 'zalomedia', 'zavimeet') or (
        name.startswith('zalo') and 'companion' not in name and 'recorder' not in name and 'rec' not in name
    )


def zalo_processes() -> dict[int, str]:
    if psutil is None:
        return {}
    found = {}
    try:
        for p in psutil.process_iter(['pid', 'name', 'exe']):
            try:
                nm = p.info.get('name') or ''
                if is_zalo_process(nm):
                    found[p.pid] = p.info.get('exe') or ''
            except (psutil.NoSuchProcess, psutil.AccessDenied):
                continue
    except Exception:
        return {}
    return found


def zalo_media_activity(running_processes: dict[int, str] | None = None) -> MediaActivity:
    """Read Windows CapabilityAccessManager ConsentStore to detect active Zalo Mic/Webcam usage."""
    if sys.platform != 'win32':
        return MediaActivity()
    if running_processes is not None:
        if not running_processes:
            return MediaActivity()
        abs_paths = {str(Path(p)).lower() for p in running_processes.values() if p and Path(p).is_absolute()}
        # Only match host registry entries when real absolute process paths are present,
        # so mock unit tests passing bare names like {'10': 'Zalo.exe'} stay isolated.
        if not abs_paths:
            return MediaActivity()
        running_names = {Path(p).name.lower() for p in abs_paths}
    else:
        abs_paths = None
        running_names = None

    import winreg
    base = r'SOFTWARE\Microsoft\Windows\CurrentVersion\CapabilityAccessManager\ConsentStore'
    active_by_cap: dict[str, list[str]] = {'microphone': [], 'webcam': []}
    for cap in ('microphone', 'webcam'):
        subpath = f'{base}\\{cap}\\NonPackaged'
        try:
            with winreg.OpenKey(winreg.HKEY_CURRENT_USER, subpath) as root:
                index = 0
                while True:
                    try:
                        subkey_name = winreg.EnumKey(root, index)
                        index += 1
                    except OSError:
                        break
                    decoded = subkey_name.replace('#', '\\')
                    exe_name = Path(decoded).name.lower()
                    if not is_zalo_process(exe_name):
                        continue
                    if abs_paths is not None:
                        decoded_low = decoded.lower()
                        if decoded_low not in abs_paths and exe_name not in (running_names or ()):
                            continue
                        # Prefer exact path match whenever available; otherwise require exe_name match
                        # with at least one running process sharing the same installation directory.
                        if decoded_low not in abs_paths:
                            parent_low = str(Path(decoded_low).parent)
                            if not any(parent_low == str(Path(ap).parent) for ap in abs_paths):
                                continue
                    try:
                        with winreg.OpenKey(root, subkey_name) as item:
                            start_val, _ = winreg.QueryValueEx(item, 'LastUsedTimeStart')
                            stop_val, _ = winreg.QueryValueEx(item, 'LastUsedTimeStop')
                            if int(start_val) > 0 and int(stop_val) == 0:
                                active_by_cap[cap].append(Path(decoded).name)
                    except OSError:
                        continue
        except OSError:
            continue

    mic_apps = tuple(sorted(set(active_by_cap['microphone'])))
    cam_apps = tuple(sorted(set(active_by_cap['webcam'])))
    return MediaActivity(
        mic_active=bool(mic_apps),
        cam_active=bool(cam_apps),
        mic_apps=mic_apps,
        cam_apps=cam_apps,
    )


def windows_for_pids(pids: set[int]) -> list[WindowInfo]:
    if sys.platform != 'win32' or not pids:
        return []
    user32 = ctypes.WinDLL('user32', use_last_error=True)
    enum_callback = ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM)
    user32.EnumWindows.argtypes = [enum_callback, wintypes.LPARAM]
    user32.EnumWindows.restype = wintypes.BOOL
    user32.GetWindowThreadProcessId.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.DWORD)]
    user32.GetWindowThreadProcessId.restype = wintypes.DWORD
    user32.GetWindowTextLengthW.argtypes = [wintypes.HWND]
    user32.GetWindowTextLengthW.restype = ctypes.c_int
    user32.GetWindowTextW.argtypes = [wintypes.HWND, wintypes.LPWSTR, ctypes.c_int]
    user32.GetWindowTextW.restype = ctypes.c_int
    user32.GetClassNameW.argtypes = [wintypes.HWND, wintypes.LPWSTR, ctypes.c_int]
    user32.GetClassNameW.restype = ctypes.c_int
    user32.IsWindowVisible.argtypes = [wintypes.HWND]
    user32.IsWindowVisible.restype = wintypes.BOOL
    user32.GetWindowRect.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.RECT)]
    user32.GetWindowRect.restype = wintypes.BOOL
    class WINDOWPLACEMENT(ctypes.Structure):
        _fields_ = [('length', wintypes.UINT), ('flags', wintypes.UINT), ('showCmd', wintypes.UINT),
                    ('ptMinPosition', wintypes.POINT), ('ptMaxPosition', wintypes.POINT),
                    ('rcNormalPosition', wintypes.RECT)]
    user32.IsIconic.argtypes = [wintypes.HWND]
    user32.IsIconic.restype = wintypes.BOOL
    user32.GetWindowPlacement.argtypes = [wintypes.HWND, ctypes.POINTER(WINDOWPLACEMENT)]
    user32.GetWindowPlacement.restype = wintypes.BOOL
    items: list[WindowInfo] = []
    process_names = {}
    if psutil is not None:
        for pid in pids:
            try:
                process_names[pid] = psutil.Process(pid).name()
            except psutil.Error:
                pass

    @enum_callback
    def cb(hwnd, _):
        pid = wintypes.DWORD()
        user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
        if pid.value not in pids or not user32.IsWindowVisible(hwnd):
            return True
        rect = wintypes.RECT()
        if not user32.GetWindowRect(hwnd, ctypes.byref(rect)):
            return True
        if user32.IsIconic(hwnd):
            placement = WINDOWPLACEMENT()
            placement.length = ctypes.sizeof(placement)
            if user32.GetWindowPlacement(hwnd, ctypes.byref(placement)):
                rect = placement.rcNormalPosition
        width = max(0, rect.right - rect.left)
        height = max(0, rect.bottom - rect.top)
        if width < 100 or height < 65:
            return True
        n = user32.GetWindowTextLengthW(hwnd)
        title_buffer = ctypes.create_unicode_buffer(max(1, n + 1))
        user32.GetWindowTextW(hwnd, title_buffer, len(title_buffer))
        class_buffer = ctypes.create_unicode_buffer(256)
        user32.GetClassNameW(hwnd, class_buffer, len(class_buffer))
        items.append(WindowInfo(int(hwnd), int(pid.value), title_buffer.value,
                                class_buffer.value, width, height, process_names.get(pid.value, '')))
        return True
    user32.EnumWindows(cb, 0)
    return items


class ZaloCallDetector:
    """Track stable Zalo windows and OS media state, avoiding reprompting on a declined call."""
    def __init__(self):
        self.baseline: set[int] = set()
        self.seen: dict[int, int] = {}
        self.absent: dict[int, int] = {}
        self.active_keys: set[int] = set()
        self.ignored: set[int] = set()
        self.named_keys: set[int] = set()
        self.connected = False
        self.allow_new_windows = True
        self.allow_media_fallback = True
        self._new_window_age = 0
        self._media_age = 0

    def reset(self):
        self.baseline.clear()
        self.seen.clear()
        self.absent.clear()
        self.active_keys.clear()
        self.ignored.clear()
        self.named_keys.clear()
        self.connected = False
        self._media_age = 0

    @staticmethod
    def _is_strong_media_call(media: MediaActivity | None) -> bool:
        if not media or not media.any_active:
            return False
        dedicated = {p.lower() for p in (*media.mic_apps, *media.cam_apps)}
        if any(p in DEDICATED_CALL_PROCESSES for p in dedicated):
            return True
        return bool(media.cam_active and media.mic_active)

    def update(self, windows: list[WindowInfo], running: bool, media: MediaActivity | None = None) -> tuple[list[CallSignal], set[int]]:
        """Return new call signals, and current active call keys.

        Need two polls for a call title, three for a dedicated call-process window
        or Windows OS camera/microphone session fallback.
        Generic Zalo windows are never evidence of a call, including new windows.
        """
        if not running:
            self.reset()
            return [], set()

        strong_media_call = bool(self.allow_media_fallback and self._is_strong_media_call(media))
        current = {w.hwnd: w for w in windows}
        if not self.connected:
            if not current:
                if strong_media_call:
                    self._media_age += 1
                    if self._media_age >= 3:
                        self.connected = True
                    else:
                        return [], set()
                else:
                    return [], set()
            else:
                self.connected = True
                self.baseline = set(current)
                # A window explicitly titled as a call may already be active.
                self.seen = {key: 1 for key, w in current.items() if looks_like_call_title(w.title)
                             or (self.allow_new_windows and is_call_process_window(w))}
                self.named_keys.update(key for key, w in current.items() if looks_like_call_title(w.title))
                if strong_media_call:
                    self._media_age = 1
                return [], set()

        signals = []
        valid: set[int] = set()
        for w in windows:
            named = looks_like_call_title(w.title)
            if named:
                self.named_keys.add(w.hwnd)
            already_active = w.hwnd in self.active_keys
            generic_candidate = self.allow_new_windows and is_call_process_window(w, allow_pip=already_active)
            if not (named or generic_candidate):
                self.seen.pop(w.hwnd, None)
                continue
            age = self.seen.get(w.hwnd, 0) + 1
            self.seen[w.hwnd] = age
            if age < (2 if named else 3):
                continue
            valid.add(w.hwnd)
            if w.hwnd not in self.active_keys and w.hwnd not in self.ignored:
                ctype = classify_call_type(w.title, w.process_name, media)
                if ctype == 'group_video':
                    kind = 'Họp Video nhóm Zalo'
                    reason = 'Phát hiện cuộc gọi Video nhóm / Zalo Meeting'
                elif ctype == 'video':
                    kind = 'Gọi Video Zalo'
                    reason = 'Phát hiện cuộc gọi Video Zalo' + (' (Camera đang bật)' if media and media.cam_active else '')
                else:
                    kind = 'Gọi Zalo' if not named else 'Gọi video/thoại Zalo'
                    reason = ('Tiêu đề cửa sổ Zalo có dấu hiệu cuộc gọi'
                              if named else 'Cửa sổ thuộc tiến trình gọi ZaloCall')
                signals.append(CallSignal(w.hwnd, kind, reason, call_type=ctype))
                self.active_keys.add(w.hwnd)

        # OS Camera/Mic capability fallback when video call is minimized/fullscreen or untitled
        if strong_media_call:
            self._media_age += 1
            if not valid and self._media_age >= 3:
                valid.add(MEDIA_SESSION_KEY)
                if MEDIA_SESSION_KEY not in self.active_keys and MEDIA_SESSION_KEY not in self.ignored:
                    is_group = any(p.lower() == 'zavimeet.exe' for p in (*media.mic_apps, *media.cam_apps))
                    ctype = 'group_video' if is_group else ('video' if media.cam_active else 'voice')
                    if ctype == 'group_video':
                        kind = 'Họp Video nhóm Zalo'
                        reason = 'Phát hiện phiên họp Video Zalo (ZaviMeet) đang dùng Micro/Camera'
                    elif ctype == 'video':
                        kind = 'Gọi Video Zalo'
                        reason = 'Phát hiện Camera & Micro Zalo đang hoạt động'
                    else:
                        kind = 'Gọi Zalo'
                        reason = 'Phát hiện tiến trình ZaloCall đang dùng Micro'
                    signals.append(CallSignal(MEDIA_SESSION_KEY, kind, reason, call_type=ctype))
                    self.active_keys.add(MEDIA_SESSION_KEY)
        else:
            self._media_age = 0

        # If a named window becomes untitled while call ongoing, don't drop it
        # on the first poll (e.g. switch between video and audio).
        for hwnd in (self.active_keys | self.ignored):
            if hwnd not in valid:
                self.absent[hwnd] = self.absent.get(hwnd, 0) + 1
            else:
                self.absent.pop(hwnd, None)
        for hwnd, count in list(self.absent.items()):
            if count >= 5:
                self.absent.pop(hwnd, None)
                self.active_keys.discard(hwnd)
                self.ignored.discard(hwnd)
                self.seen.pop(hwnd, None)
        for hwnd in list(self.seen):
            if hwnd not in current and hwnd not in self.active_keys and hwnd not in self.ignored:
                self.seen.pop(hwnd, None)
        self.named_keys.intersection_update(current)
        return signals, valid

    def dismiss(self, key: int):
        self.ignored.add(key)
        self.active_keys.discard(key)


def find_zalo_launcher(running_processes: dict[int, str]) -> Path | None:
    valid_exes = [Path(exe) for exe in running_processes.values() if exe and Path(exe).is_file()]
    for p in valid_exes:
        if p.name.lower() == 'zalo.exe':
            return p
    if valid_exes:
        return valid_exes[0]
    base = Path.home()
    env = os.environ
    roots = [
        base / 'Desktop',
        base / 'OneDrive' / 'Desktop',
        Path(env.get('APPDATA', base)) / 'Microsoft' / 'Windows' / 'Start Menu' / 'Programs',
        Path(env.get('PROGRAMDATA', 'C:/ProgramData')) / 'Microsoft' / 'Windows' / 'Start Menu' / 'Programs',
        Path(env.get('LOCALAPPDATA', base)) / 'Programs' / 'Zalo',
        Path(env.get('LOCALAPPDATA', base)) / 'Zalo',
    ]
    for root in roots:
        if not root.exists():
            continue
        for pattern in ('Zalo.lnk', 'Zalo.exe', 'Zalo*/Zalo.lnk', 'Zalo*/Zalo.exe'):
            matches = sorted(root.glob(pattern), reverse=True)
            if matches:
                return matches[0]
    return None


def describe_windows(windows: list[WindowInfo], processes: dict[int, str], media: MediaActivity | None = None) -> str:
    lines = [
        'ZaloRec - chẩn đoán nhận diện cửa sổ & thiết bị gọi',
        'Chỉ gồm thông tin cửa sổ và trạng thái thiết bị, không chứa tin nhắn hay bản ghi.',
        'Nếu cần nhờ hỗ trợ, hãy kiểm tra tên cửa sổ trước khi chia sẻ.', '',
        'Tiến trình:',
    ]
    lines.extend(f'  PID={pid} path={path or "(ẩn)"}' for pid, path in processes.items())
    if media is not None:
        lines.extend([
            '',
            'Trạng thái thiết bị gọi (Windows OS):',
            f'  Micro Zalo : {"Đang hoạt động (" + ", ".join(media.mic_apps) + ")" if media.mic_active else "Không"}',
            f'  Camera Zalo: {"Đang hoạt động (" + ", ".join(media.cam_apps) + ")" if media.cam_active else "Không"}',
        ])
    lines.extend(['', 'Cửa sổ đang hiển thị:'])
    lines.extend(f'  HWND={w.hwnd} PID={w.pid} {w.width}x{w.height} '
                 f'class={w.klass!r} process={w.process_name!r} title={w.title!r}' for w in windows)
    if not windows:
        lines.append('  (Không tìm thấy cửa sổ Zalo thuộc tiến trình nhận diện)')
    return '\n'.join(lines) + '\n'
