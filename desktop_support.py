"""Windows single-instance signalling, tray, and rotating diagnostic logs."""
import ctypes
from ctypes import wintypes
import logging
from logging.handlers import RotatingFileHandler
from pathlib import Path
import sys
import threading
import time


def setup_logger(folder):
    logger = logging.getLogger('zcc')
    if not logger.handlers:
        folder.mkdir(parents=True, exist_ok=True)
        handler = RotatingFileHandler(folder / 'companion.log', maxBytes=1_000_000,
                                      backupCount=3, encoding='utf-8')
        handler.setFormatter(logging.Formatter('%(asctime)s %(levelname)s %(message)s'))
        logger.addHandler(handler)
        logger.setLevel(logging.INFO)
    return logger


class SingleInstance:
    def __init__(self, name='ZaloRec'):
        self.api = ctypes.WinDLL('kernel32', use_last_error=True)
        self.api.CreateMutexW.argtypes = [ctypes.c_void_p, wintypes.BOOL, wintypes.LPCWSTR]
        self.api.CreateMutexW.restype = wintypes.HANDLE
        self.api.CreateEventW.argtypes = [ctypes.c_void_p, wintypes.BOOL, wintypes.BOOL, wintypes.LPCWSTR]
        self.api.CreateEventW.restype = wintypes.HANDLE
        self.api.SetEvent.argtypes = [wintypes.HANDLE]
        self.api.WaitForSingleObject.argtypes = [wintypes.HANDLE, wintypes.DWORD]
        self.api.CloseHandle.argtypes = [wintypes.HANDLE]
        self.mutex = self.api.CreateMutexW(None, False, f'Local\\{name}.Instance')
        if not self.mutex:
            raise ctypes.WinError(ctypes.get_last_error())
        self.primary = ctypes.get_last_error() != 183
        self.event = self.api.CreateEventW(None, False, False, f'Local\\{name}.Show')
        if not self.event:
            self.api.CloseHandle(self.mutex)
            raise ctypes.WinError(ctypes.get_last_error())
        if not self.primary:
            self.api.SetEvent(self.event)

    def requested_show(self):
        return self.api.WaitForSingleObject(self.event, 0) == 0

    def close(self):
        for handle in (self.event, self.mutex):
            if handle:
                self.api.CloseHandle(handle)
        self.event = self.mutex = None


def create_tray(events, icon_path):
    import pystray
    from PIL import Image
    icon = pystray.Icon('ZaloRec', Image.open(icon_path), 'ZaloRec',
        pystray.Menu(
            pystray.MenuItem('Mở ứng dụng', lambda *_: events.put(('show', '')), default=True),
            pystray.MenuItem('Mở Thư viện bản ghi', lambda *_: events.put(('library', ''))),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem('● Ghi thủ công ngay', lambda *_: events.put(('start_manual', ''))),
            pystray.MenuItem('🚩 Đánh dấu mốc (khi đang ghi)', lambda *_: events.put(('bookmark', ''))),
            pystray.MenuItem('■ Dừng & lưu', lambda *_: events.put(('stop', ''))),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem('Thoát ứng dụng', lambda *_: events.put(('quit', '')))))
    icon.run_detached()
    return icon


class _DATA_BLOB(ctypes.Structure):
    _fields_ = [
        ('cbData', wintypes.DWORD),
        ('pbData', ctypes.POINTER(ctypes.c_char)),
    ]


def protect_secret(plaintext: str) -> str:
    """Encrypt a local secret (such as an API key) using Windows user-scoped DPAPI."""
    text = (plaintext or '').strip()
    if not text:
        return ''
    if sys.platform != 'win32':
        return text
    import base64
    raw = text.encode('utf-8')
    buf = ctypes.create_string_buffer(raw, len(raw))
    in_blob = _DATA_BLOB(len(raw), ctypes.cast(buf, ctypes.POINTER(ctypes.c_char)))
    out_blob = _DATA_BLOB()
    crypt32 = ctypes.WinDLL('crypt32', use_last_error=True)
    kernel32 = ctypes.WinDLL('kernel32', use_last_error=True)
    crypt32.CryptProtectData.argtypes = [
        ctypes.POINTER(_DATA_BLOB), wintypes.LPCWSTR, ctypes.POINTER(_DATA_BLOB),
        ctypes.c_void_p, ctypes.c_void_p, wintypes.DWORD, ctypes.POINTER(_DATA_BLOB),
    ]
    crypt32.CryptProtectData.restype = wintypes.BOOL
    kernel32.LocalFree.argtypes = [ctypes.c_void_p]
    kernel32.LocalFree.restype = ctypes.c_void_p
    CRYPTPROTECT_UI_FORBIDDEN = 0x01
    if not crypt32.CryptProtectData(ctypes.byref(in_blob), 'ZaloRec', None, None, None,
                                    CRYPTPROTECT_UI_FORBIDDEN, ctypes.byref(out_blob)):
        return text
    try:
        encrypted = ctypes.string_at(out_blob.pbData, out_blob.cbData)
        return 'dpapi:' + base64.b64encode(encrypted).decode('ascii')
    finally:
        if out_blob.pbData:
            kernel32.LocalFree(ctypes.cast(out_blob.pbData, ctypes.c_void_p))


def unprotect_secret(stored: str) -> str:
    """Decrypt a DPAPI-protected secret, or transparently return legacy plaintext."""
    value = (stored or '').strip()
    if not value:
        return ''
    if not value.startswith('dpapi:'):
        return value
    if sys.platform != 'win32':
        return ''
    import base64
    try:
        raw = base64.b64decode(value[6:].encode('ascii'))
    except Exception:
        return ''
    if not raw:
        return ''
    buf = ctypes.create_string_buffer(raw, len(raw))
    in_blob = _DATA_BLOB(len(raw), ctypes.cast(buf, ctypes.POINTER(ctypes.c_char)))
    out_blob = _DATA_BLOB()
    crypt32 = ctypes.WinDLL('crypt32', use_last_error=True)
    kernel32 = ctypes.WinDLL('kernel32', use_last_error=True)
    crypt32.CryptUnprotectData.argtypes = [
        ctypes.POINTER(_DATA_BLOB), ctypes.c_void_p, ctypes.POINTER(_DATA_BLOB),
        ctypes.c_void_p, ctypes.c_void_p, wintypes.DWORD, ctypes.POINTER(_DATA_BLOB),
    ]
    crypt32.CryptUnprotectData.restype = wintypes.BOOL
    kernel32.LocalFree.argtypes = [ctypes.c_void_p]
    kernel32.LocalFree.restype = ctypes.c_void_p
    CRYPTPROTECT_UI_FORBIDDEN = 0x01
    if not crypt32.CryptUnprotectData(ctypes.byref(in_blob), None, None, None, None,
                                      CRYPTPROTECT_UI_FORBIDDEN, ctypes.byref(out_blob)):
        return ''
    try:
        return ctypes.string_at(out_blob.pbData, out_blob.cbData).decode('utf-8', errors='replace')
    finally:
        if out_blob.pbData:
            kernel32.LocalFree(ctypes.cast(out_blob.pbData, ctypes.c_void_p))


def set_autostart(enabled):
    import winreg
    if not getattr(sys, 'frozen', False):
        raise RuntimeError('Chỉ bật khởi động cùng Windows trong bản EXE đã cài.')
    with winreg.CreateKey(winreg.HKEY_CURRENT_USER, r'Software\Microsoft\Windows\CurrentVersion\Run') as key:
        if enabled:
            winreg.SetValueEx(key, 'ZaloRec', 0, winreg.REG_SZ, f'"{sys.executable}"')
        else:
            try:
                winreg.DeleteValue(key, 'ZaloRec')
            except FileNotFoundError:
                pass


def autostart_enabled():
    import winreg
    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, r'Software\Microsoft\Windows\CurrentVersion\Run') as key:
            return bool(winreg.QueryValueEx(key, 'ZaloRec')[0])
    except OSError:
        return False


TRAY_STATES = {
    'idle': ('Đang chờ cuộc gọi', '#0A84FF'),
    'starting': ('Đang mở thiết bị', '#FF9F0A'),
    'recording': ('Đang thu âm', '#FF453A'),
    'saving': ('Đang lưu bản ghi', '#FF9F0A'),
    'error': ('Có lỗi — mở ứng dụng để kiểm tra', '#BF5AF2'),
}


def tray_state_image(state):
    from PIL import Image, ImageDraw
    image = Image.new('RGBA', (64, 64), (0, 0, 0, 0))
    draw = ImageDraw.Draw(image)
    color = TRAY_STATES.get(state, TRAY_STATES['idle'])[1]
    draw.rounded_rectangle((4, 4, 60, 60), radius=18, fill=color)
    if state == 'recording':
        draw.ellipse((20, 20, 44, 44), fill='white')
    elif state == 'error':
        draw.line((32, 17, 32, 35), fill='white', width=6)
        draw.ellipse((29, 42, 35, 48), fill='white')
    elif state in ('starting', 'saving'):
        draw.line((32, 15, 32, 38), fill='white', width=5)
        draw.line((22, 29, 32, 39, 42, 29), fill='white', width=5)
        draw.line((19, 47, 45, 47), fill='white', width=5)
    else:
        draw.rounded_rectangle((25, 14, 39, 35), radius=7, fill='white')
        draw.arc((19, 23, 45, 43), 0, 180, fill='white', width=4)
        draw.line((32, 43, 32, 50), fill='white', width=4)
    return image


def update_tray_state(icon, state):
    state = state if state in TRAY_STATES else 'error'
    if getattr(icon, '_companion_state', None) == state:
        return
    icon.icon = tray_state_image(state)
    icon.title = 'ZaloRec - ' + TRAY_STATES[state][0]
    icon._companion_state = state


class GlobalHotkeyListener(threading.Thread):
    """Listen for Ctrl+Shift+R to toggle recording from anywhere."""
    def __init__(self, events_queue, modifiers=0x0002 | 0x0004 | 0x4000, vk=0x52):
        super().__init__(daemon=True)
        self.events = events_queue
        self.modifiers = modifiers
        self.vk = vk
        self._stop = threading.Event()

    def run(self):
        user32 = ctypes.WinDLL('user32', use_last_error=True)
        user32.RegisterHotKey.argtypes = [wintypes.HWND, ctypes.c_int, wintypes.UINT, wintypes.UINT]
        user32.RegisterHotKey.restype = wintypes.BOOL
        user32.UnregisterHotKey.argtypes = [wintypes.HWND, ctypes.c_int]
        user32.UnregisterHotKey.restype = wintypes.BOOL
        user32.PeekMessageW.argtypes = [ctypes.POINTER(wintypes.MSG), wintypes.HWND, wintypes.UINT, wintypes.UINT, wintypes.UINT]
        user32.PeekMessageW.restype = wintypes.BOOL

        HOTKEY_ID = 101
        WM_HOTKEY = 0x0312
        registered = user32.RegisterHotKey(None, HOTKEY_ID, self.modifiers, self.vk)
        if not registered and (self.modifiers & 0x4000):
            registered = user32.RegisterHotKey(None, HOTKEY_ID, self.modifiers & ~0x4000, self.vk)
        if not registered:
            return
        msg = wintypes.MSG()
        try:
            while not self._stop.is_set():
                while user32.PeekMessageW(ctypes.byref(msg), None, 0, 0, 1):
                    if msg.message == WM_HOTKEY:
                        self.events.put(('hotkey', 'toggle'))
                time.sleep(0.05)
        finally:
            user32.UnregisterHotKey(None, HOTKEY_ID)

    def stop(self):
        self._stop.set()


def play_audio_cue(cue_type='start'):
    def _run():
        try:
            import winsound
            if cue_type == 'start':
                winsound.Beep(988, 80)
                winsound.Beep(1318, 120)
            elif cue_type == 'stop':
                winsound.Beep(1175, 80)
                winsound.Beep(659, 140)
            elif cue_type == 'mark':
                winsound.Beep(1568, 70)
        except Exception:
            pass
    threading.Thread(target=_run, daemon=True).start()
