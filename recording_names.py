"""Conservative call-title parsing and Windows-safe recording filenames."""
import re
import unicodedata
from datetime import datetime


CALL_LABEL = (
    r'(?:cuộc gọi(?: video nhóm| đến| đi| video| thoại| nhóm)?'
    r'|đang gọi(?: video| thoại)?|gọi video nhóm|gọi video|gọi thoại|gọi nhóm'
    r'|zalo video|zalo meeting|chia sẻ màn hình|đang chia sẻ màn hình'
    r'|incoming call|outgoing call|group video call|video call|voice call|group call'
    r'|screen share|sharing screen|calling|zalo call)'
)

TRANSIENT_TITLES = (
    r'(?:zalo|zavi|' + CALL_LABEL
    + r'|đang kết nối|đang đổ chuông|đang gọi|chờ phản hồi|đang chờ'
    + r'|cuộc gọi kết thúc|đã kết thúc|không trả lời|không bắt máy'
    + r'|ringing|connecting|calling|reconnecting|call ended|missed call)'
)

NON_CALL_UI_PLAIN = (
    r'(?<!\w)(?:tin nhan|cai dat|settings|photo viewer|image viewer|file picker'
    r'|danh ba|lich su|chia se tep|chia se anh|chia se tin nhan|chia se lien ket|chia se vi tri'
    r'|trang ca nhan|thong tin|dang nhap|login)(?!\w)'
)


def _plain(text: str) -> str:
    norm = unicodedata.normalize('NFD', text.lower()).replace('đ', 'd')
    return ''.join(c for c in norm if unicodedata.category(c) != 'Mn')


def caller_from_title(title: str, is_call_window: bool = False) -> str:
    title = unicodedata.normalize('NFC', title or '').strip()
    if not title:
        return ''
    clean = re.sub(r'\s*[-–—|]\s*Zalo\s*$', '', title, flags=re.I)
    clean = re.sub(r'^Zalo\s*[-–—|]\s*', '', clean, flags=re.I)
    # Strip trailing call timer like "Nguyen Van A - 01:23" or "(00:45)"
    clean = re.sub(r'\s*(?:[-–—|]\s*)?\(?\d{1,2}:\d{2}(?::\d{2})?\)?\s*$', '', clean).strip()
    # Strip trailing ellipsis so transient states like "Đang kết nối..." are recognized
    clean_no_dots = clean.rstrip('.… ').strip()

    match = re.match(rf'^{CALL_LABEL}\s*(?:[-–—|:]\s*|(?:với|từ|with|from|to)\s+)(.+)$', clean_no_dots, re.I)
    if match:
        candidate = match.group(1).strip(' .…')
    else:
        match = re.match(rf'^(.+?)\s*[-–—|]\s*{CALL_LABEL}$', clean_no_dots, re.I)
        candidate = match.group(1).strip(' .…') if match else ''

    if not candidate and is_call_window:
        if not re.search(NON_CALL_UI_PLAIN, _plain(clean_no_dots), re.I):
            candidate = clean_no_dots

    if not candidate:
        return ''
    # Reject pure timers (e.g. "00:15", "01:02:03") or transient status labels
    if re.fullmatch(r'\d{1,2}:\d{2}(?::\d{2})?', candidate):
        return ''
    if re.fullmatch(TRANSIENT_TITLES, candidate, re.I):
        return ''
    if re.search(NON_CALL_UI_PLAIN, _plain(candidate), re.I):
        return ''
    return candidate


def recording_stem(caller: str, when: datetime) -> str:
    name = unicodedata.normalize('NFC', caller or '')
    name = re.sub(r'[<>:"/\\|?*\x00-\x1f\x7f]', ' ', name)
    name = ''.join(c for c in name if unicodedata.category(c) != 'Cf')
    name = ' '.join(name.split()).strip(' .')[:80].rstrip(' .') or 'Zalo'
    if re.fullmatch(r'(?:CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³])(?:\..*)?', name, re.I):
        name = '_' + name
    return f'{name} - {when:%Hh%Mm%Ss - %d-%m-%Y}'
