"""Recording metadata, recovery discovery and safe local file operations."""
from datetime import datetime
from pathlib import Path
import json
import os
import re
import threading
import uuid
import wave

_METADATA_LOCK = threading.RLock()

import psutil
import subprocess


def read_json(path):
    try:
        data = json.loads(Path(path).read_text(encoding='utf-8'))
        return data if isinstance(data, dict) else {}
    except (OSError, ValueError):
        return {}


def atomic_json(path, data):
    path = Path(path)
    temporary = path.with_name(f'.{path.name}.{uuid.uuid4().hex[:8]}.writing')
    try:
        temporary.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding='utf-8')
        temporary.replace(path)
    finally:
        if temporary.exists():
            try:
                temporary.unlink(missing_ok=True)
            except OSError:
                pass


def unique_path(path):
    path = Path(path)
    candidate, number = path, 2
    while candidate.exists():
        candidate = path.with_name(f'{path.stem}_{number}{path.suffix}')
        number += 1
    return candidate


def track_duration(path):
    try:
        with wave.open(str(path), 'rb') as wav:
            if wav.getnframes() < 1 or wav.getframerate() < 1:
                return 0.0
            # Do not mistake a header claiming frames for actual recorded data.
            if not wav.readframes(1):
                return 0.0
            return wav.getnframes() / wav.getframerate()
    except (OSError, EOFError, wave.Error):
        return 0.0


def parse_time_input(text: str) -> float:
    """Parse either seconds ('90.5') or MM:SS / HH:MM:SS ('01:30', '1:05:30') into seconds."""
    raw = str(text or '').strip()
    if not raw:
        raise ValueError('Vui lòng nhập mốc thời gian (ví dụ: 01:30 hoặc 90).')
    if ':' in raw:
        parts = raw.split(':')
        if len(parts) not in (2, 3):
            raise ValueError('Định dạng thời gian không hợp lệ. Hãy nhập MM:SS, HH:MM:SS hoặc số giây.')
        try:
            nums = [float(p.strip()) for p in parts]
        except ValueError:
            raise ValueError('Mốc thời gian chỉ được chứa chữ số (ví dụ: 01:30).') from None
        if any(n < 0 for n in nums):
            raise ValueError('Thời gian không được âm.')
        if len(nums) == 2:
            return nums[0] * 60.0 + nums[1]
        return nums[0] * 3600.0 + nums[1] * 60.0 + nums[2]
    try:
        val = float(raw.replace(',', '.'))
    except ValueError:
        raise ValueError('Thời gian không hợp lệ. Nhập số giây (vd: 45.5) hoặc phút:giây (vd: 00:45).') from None
    if val < 0:
        raise ValueError('Thời gian không được âm.')
    return val


def probe_audio_duration(path) -> float:
    """Return accurate audio duration in seconds for both WAV and MP3 files."""
    path = Path(path)
    sidecar = path.with_suffix(path.suffix + '.json')
    meta = read_json(sidecar)
    try:
        dur = float(meta.get('duration') or 0.0)
        if dur > 0 and __import__('math').isfinite(dur):
            return dur
    except (TypeError, ValueError, OverflowError):
        pass
    wav_dur = track_duration(path)
    if wav_dur > 0:
        return wav_dur
    try:
        from audio_engine import find_ffmpeg
        ffmpeg = find_ffmpeg()
        if ffmpeg and path.is_file():
            proc = subprocess.run(
                [ffmpeg, '-hide_banner', '-nostdin', '-i', str(path)],
                capture_output=True, text=True, timeout=8,
                creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0),
            )
            m = re.search(r'Duration:\s*(\d+):(\d+):(\d+(?:\.\d+)?)', proc.stderr or '')
            if m:
                dur = int(m.group(1)) * 3600 + int(m.group(2)) * 60 + float(m.group(3))
                if dur > 0:
                    try:
                        update_record_metadata(path, duration=round(dur, 2))
                    except Exception:
                        pass
                    return dur
    except Exception:
        pass
    return 0.0


def extract_audio_peaks(path, bars=72) -> list[float]:
    """Return real normalized waveform peaks (cached in sidecar JSON once computed)."""
    from array import array
    path = Path(path)
    if not path.is_file():
        return []
    sidecar = path.with_suffix(path.suffix + '.json')
    meta = read_json(sidecar)
    cached = meta.get('peaks')
    if isinstance(cached, list) and len(cached) == bars:
        try:
            return [max(0.05, min(1.0, float(x))) for x in cached]
        except (TypeError, ValueError):
            pass
    if path.suffix.lower() == '.wav':
        from audio_engine import compute_wav_peaks
        peaks = compute_wav_peaks([path], bars=bars)
        if peaks:
            try:
                update_record_metadata(path, peaks=peaks)
            except Exception:
                pass
            return peaks
    try:
        from audio_engine import find_ffmpeg
        ffmpeg = find_ffmpeg()
        if not ffmpeg:
            return []
        proc = subprocess.run(
            [ffmpeg, '-hide_banner', '-loglevel', 'error', '-nostdin',
             '-i', str(path), '-vn', '-ac', '1', '-ar', '1000', '-f', 's16le', '-'],
            capture_output=True, timeout=20,
            creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0),
        )
        raw = proc.stdout or b''
        even_len = len(raw) - (len(raw) % 2)
        if proc.returncode != 0 or even_len < 4:
            return []
        samples = array('h', raw[:even_len])
        total = len(samples)
        peaks_raw = []
        for i in range(bars):
            s0 = int(i * total / bars)
            s1 = max(s0 + 1, int((i + 1) * total / bars))
            chunk = samples[s0:min(total, s1)]
            if chunk:
                lo, hi = min(chunk), max(chunk)
                peaks_raw.append(max(-lo, hi) / 32768.0)
            else:
                peaks_raw.append(0.0)
        top = max(peaks_raw, default=0.0)
        peaks = ([0.08] * bars if top <= 0.001
                 else [round(max(0.08, min(1.0, (v / top) ** 0.7)), 3) for v in peaks_raw])
        updates = {'peaks': peaks}
        if not meta.get('duration'):
            updates['duration'] = round(total / 1000.0, 2)
        try:
            update_record_metadata(path, **updates)
        except Exception:
            pass
        return peaks
    except Exception:
        return []


def live_owner(manifest):
    if manifest.get('active') is False:
        return False
    try:
        proc = psutil.Process(int(manifest['pid']))
        return abs(proc.create_time() - float(manifest['process_created'])) < 0.01
    except (KeyError, ValueError, TypeError, psutil.Error):
        return False


def recovery_candidates(folder):
    result = []
    for temp in Path(folder).glob('zcc_temp_*'):
        if not temp.is_dir():
            continue
        manifest = read_json(temp / 'session.json')
        if manifest.get('saved_to') or live_owner(manifest):
            continue
        if any(track_duration(temp / f'{role}.wav') for role in ('speaker', 'microphone')):
            result.append(temp)
    return sorted(result, key=lambda p: p.stat().st_mtime, reverse=True)


def list_recordings(folder):
    records = []
    for path in Path(folder).iterdir() if Path(folder).is_dir() else []:
        if not path.is_file() or path.suffix.lower() not in ('.mp3', '.wav') or '.partial.' in path.name:
            continue
        try:
            stat = path.stat()
        except OSError:
            continue  # Another process may move a file during a refresh.
        metadata = read_json(path.with_suffix(path.suffix + '.json'))
        try:
            recorded_at = datetime.fromisoformat(metadata.get('started_at'))
        except (ValueError, TypeError):
            recorded_at = datetime.fromtimestamp(stat.st_mtime)
        duration = metadata.get('duration')
        try:
            duration = float(duration)
            if not __import__('math').isfinite(duration) or duration < 0:
                duration = None
        except (TypeError, ValueError, OverflowError):
            duration = track_duration(path) if path.suffix.lower() == '.wav' else None
        records.append({'path': path, 'name': path.name, 'size': stat.st_size,
                        'date': recorded_at.strftime('%d/%m/%Y %H:%M'),
                        'duration': duration, 'metadata': metadata,
                        'timestamp': recorded_at.isoformat(),
                        'status': metadata.get('status', 'Bản ghi cũ')})
    return sorted(records, key=lambda r: r['timestamp'], reverse=True)



def delete_recording(path):
    path = Path(path)
    sidecar = path.with_suffix(path.suffix + '.json')
    import time
    for _ in range(5):
        try:
            if path.is_file():
                path.unlink()
            if sidecar.is_file():
                sidecar.unlink()
            return True
        except PermissionError:
            time.sleep(0.1)
    if path.is_file():
        path.unlink()
    if sidecar.is_file():
        sidecar.unlink()
    return True

def rename_recording(path, name):
    path = Path(path)
    name = name.strip()
    if name.lower().endswith(path.suffix.lower()):
        name = name[:-len(path.suffix)].strip()
    if not name or name in ('.', '..') or name.endswith(('.', ' ')) or len(name) > 160:
        raise ValueError('Tên tệp không hợp lệ hoặc quá dài.')
    if re.search(r'[<>:"/\\|?*\x00-\x1f]', name) or re.match(r'^(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\.|$)', name, re.I):
        raise ValueError('Tên chứa ký tự Windows không cho phép.')
    dest = path.with_name(name + path.suffix)
    if dest == path:
        return path
    if dest.exists():
        raise FileExistsError('Đã có bản ghi cùng tên.')
    path.rename(dest)
    sidecar = path.with_suffix(path.suffix + '.json')
    if sidecar.exists():
        try:
            sidecar.rename(dest.with_suffix(dest.suffix + '.json'))
        except OSError:
            dest.rename(path)
            raise
    return dest


def matches_date(record, period, now=None):
    from datetime import timedelta
    now = now or datetime.now()
    try:
        day = datetime.fromisoformat(record['timestamp']).date()
    except (ValueError, KeyError, TypeError):
        return period == 'Tất cả ngày'
    if period == 'Hôm nay':
        return day == now.date()
    if period == '7 ngày qua':
        return now.date() - timedelta(days=6) <= day <= now.date()
    if period == '30 ngày qua':
        return now.date() - timedelta(days=29) <= day <= now.date()
    return True


def call_type_label(call_type: str) -> str:
    ctype = (call_type or '').strip().lower()
    if ctype == 'video':
        return '📹 Cuộc gọi Video'
    if ctype == 'group_video':
        return '👥 Họp Video nhóm'
    if ctype == 'voice':
        return '📞 Cuộc gọi thoại'
    return '📞 Cuộc gọi Zalo'


def session_description(path):
    data = read_json(Path(path).with_suffix(Path(path).suffix + '.json'))
    def stamp(value):
        try:
            return datetime.fromisoformat(value).strftime('%H:%M:%S • %d/%m/%Y')
        except (ValueError, TypeError):
            return 'Không có dữ liệu (bản cũ hoặc phiên bị gián đoạn)'
    caller = data.get('caller_name', '').strip()
    devices = data.get('devices') or {}
    lines = []
    if caller:
        lines.append(f"Người liên hệ: {caller}")
    if data.get('call_type'):
        lines.append(f"Loại cuộc gọi: {call_type_label(data.get('call_type'))}")
    lines.extend([
        f"Bắt đầu: {stamp(data.get('started_at'))}",
        f"Kết thúc: {stamp(data.get('ended_at'))}",
        f"Micro: {devices.get('microphone', 'Chưa lưu thông tin')}",
        f"Loa / tai nghe: {devices.get('speaker', 'Chưa lưu thông tin')}",
        f"Nguồn thu: {data.get('status', 'Không có dữ liệu')}"
    ])
    for role, duration in (data.get('source_durations') or {}).items():
        lines.append(f"{'Micro' if role == 'microphone' else 'Loa'}: {duration:.1f} giây")
    if data.get('reconnected'):
        lines.append('Tự nối lại thiết bị: Có (đã chuyển đổi tai nghe/loa liền mạch giữa cuộc gọi)')
    if data.get('warnings'):
        lines.append('Lưu ý: ' + '; '.join(data['warnings']))
    lines.append('Đủ hai nguồn nghĩa là có dữ liệu ở cả hai luồng, không đảm bảo cả hai đều có tiếng nói.')
    return '\n'.join(lines)


def search_key(text):
    import unicodedata
    value = unicodedata.normalize('NFD', str(text).casefold()).replace('đ', 'd')
    return ''.join(c for c in value if unicodedata.category(c) != 'Mn')


def update_record_metadata(path, **changes):
    path = Path(path)
    with _METADATA_LOCK:
        if not path.is_file():
            raise FileNotFoundError('Bản ghi đã được di chuyển hoặc xóa.')
        sidecar = path.with_suffix(path.suffix + '.json')
        data = read_json(sidecar)
        # Preserve the recording date before creating metadata for a legacy file.
        data.setdefault('started_at', datetime.fromtimestamp(path.stat().st_mtime).isoformat())
        data.update(changes)
        atomic_json(sidecar, data)
        return data


def filter_records(records, query='', period='Tất cả ngày', starred=False, order='Mới nhất', call_type='Tất cả'):
    query = search_key(query.strip())
    ctype_filter = search_key(str(call_type or 'Tất cả'))

    def _matches_query(r):
        if not query:
            return True
        meta = r.get('metadata') or {}
        search_targets = [
            r.get('name', ''),
            str(meta.get('note', '')),
            str(meta.get('summary', '')),
            str(meta.get('transcription', '')),
            str(meta.get('caller_name', '')),
            call_type_label(meta.get('call_type', '')),
        ]
        for ts in meta.get('timestamps', []):
            search_targets.append(str(ts.get('label', '')))
        return query in search_key(' '.join(search_targets))

    def _matches_call_type(r):
        if not ctype_filter or 'tat ca' in ctype_filter:
            return True
        meta_ct = str((r.get('metadata') or {}).get('call_type', 'voice') or 'voice').lower()
        if 'video' in ctype_filter:
            return meta_ct in ('video', 'group_video')
        if 'thoai' in ctype_filter:
            return meta_ct == 'voice'
        return True

    items = [r for r in records if _matches_query(r) and _matches_call_type(r)
             and matches_date(r, period) and (not starred or r.get('metadata', {}).get('favorite') is True)]
    if order == 'Tên A–Z':
        return sorted(items, key=lambda r: search_key(r['name']))
    if order == 'Dài nhất':
        return sorted(items, key=lambda r: r.get('duration') or 0, reverse=True)
    return sorted(items, key=lambda r: r.get('timestamp', ''), reverse=order != 'Cũ nhất')


def filter_date_range(records, start='', end=''):
    def parse(value):
        try:
            return datetime.strptime(value.strip(), '%d/%m/%Y').date() if value.strip() else None
        except ValueError:
            raise ValueError('Ngày phải theo dạng DD/MM/YYYY, ví dụ 27/10/2026.') from None
    first, last = parse(start), parse(end)
    if first and last and first > last:
        raise ValueError('Ngày bắt đầu không được sau ngày kết thúc.')
    result = []
    for record in records:
        try:
            day = datetime.fromisoformat(record['timestamp']).date()
        except (ValueError, TypeError, KeyError):
            continue
        if (first is None or day >= first) and (last is None or day <= last):
            result.append(record)
    return result


def export_recordings_csv(records, destination):
    import csv
    import tempfile
    destination = Path(destination)
    def cell(value):
        value = str(value if value is not None else '')
        # Spreadsheet applications must treat user names and notes as text.
        return "'" + value if value.lstrip().startswith(('=', '+', '-', '@')) else value
    temporary = None
    try:
        with tempfile.NamedTemporaryFile(mode='w', encoding='utf-8-sig', newline='',
                dir=destination.parent, suffix='.tmp', delete=False) as stream:
            temporary = Path(stream.name)
            writer = csv.writer(stream)
            writer.writerow(['Tên bản ghi', 'Ngày ghi', 'Thời lượng (giây)', 'Dung lượng (byte)',
                             'Trạng thái', 'Quan trọng', 'Ghi chú', 'Loại cuộc gọi'])
            for record in records:
                data = record.get('metadata', {})
                writer.writerow([cell(record['name']), cell(record.get('date')), record.get('duration'),
                    record.get('size'), cell(record.get('status')), 'Có' if data.get('favorite') else '',
                    cell(data.get('note')), cell(call_type_label(data.get('call_type', '')))])
        temporary.replace(destination)
    finally:
        if temporary and temporary.exists():
            temporary.unlink()


def cleanup_old_recordings(folder, days):
    if not days or days <= 0:
        return 0
    from datetime import timedelta
    cutoff = datetime.now() - timedelta(days=days)
    deleted = 0
    folder = Path(folder)
    if not folder.is_dir():
        return 0
    for path in folder.iterdir():
        if not path.is_file() or path.suffix.lower() not in ('.mp3', '.wav'):
            continue
        sidecar = path.with_suffix(path.suffix + '.json')
        meta = read_json(sidecar)
        if meta.get('favorite') is True:
            continue
        try:
            ts = meta.get('started_at')
            dt = datetime.fromisoformat(ts) if ts else datetime.fromtimestamp(path.stat().st_mtime)
        except Exception:
            dt = datetime.fromtimestamp(path.stat().st_mtime)
        if dt < cutoff:
            try:
                path.unlink(missing_ok=True)
                sidecar.unlink(missing_ok=True)
                deleted += 1
            except OSError:
                pass
    return deleted


def cleanup_stale_temp_files(folder, audio_checks_folder=None, max_age_hours=1.0, keep_audio_checks=3):
    """Remove orphaned temporary compression/partial files, empty crash dirs, and old test clips."""
    import shutil
    import time

    now = time.time()
    age_cutoff = now - max_age_hours * 3600
    empty_dir_cutoff = now - 24 * 3600
    removed = 0

    folder = Path(folder)
    if folder.is_dir():
        for item in folder.iterdir():
            try:
                if item.is_file() and (item.name.startswith('~gemini_opt_') or '.partial.' in item.name):
                    if item.stat().st_mtime < age_cutoff:
                        item.unlink(missing_ok=True)
                        removed += 1
                elif item.is_dir() and item.name.startswith('zcc_temp_'):
                    manifest = read_json(item / 'session.json')
                    if live_owner(manifest):
                        continue
                    has_audio = any(track_duration(item / f'{role}.wav') > 0 for role in ('speaker', 'microphone'))
                    if not has_audio and item.stat().st_mtime < empty_dir_cutoff:
                        shutil.rmtree(item, ignore_errors=True)
                        removed += 1
            except OSError:
                pass

    if audio_checks_folder:
        checks = Path(audio_checks_folder)
        if checks.is_dir():
            clips = [p for p in checks.iterdir() if p.is_file() and p.suffix.lower() in ('.mp3', '.wav')]
            clips.sort(key=lambda p: p.stat().st_mtime, reverse=True)
            for old_clip in clips[max(0, int(keep_audio_checks)):]:
                try:
                    old_clip.unlink(missing_ok=True)
                    old_clip.with_suffix(old_clip.suffix + '.json').unlink(missing_ok=True)
                    removed += 1
                except OSError:
                    pass
            for item in checks.iterdir():
                if item.is_dir() and item.name.startswith('zcc_temp_'):
                    try:
                        manifest = read_json(item / 'session.json')
                        if not live_owner(manifest) and item.stat().st_mtime < age_cutoff:
                            shutil.rmtree(item, ignore_errors=True)
                            removed += 1
                    except OSError:
                        pass
    return removed


def add_timestamp_mark(path, seconds, label=''):
    path = Path(path)
    with _METADATA_LOCK:
        sidecar = path.with_suffix(path.suffix + '.json')
        data = read_json(sidecar)
        marks = data.setdefault('timestamps', [])
        sec = max(0.0, round(float(seconds), 1))
        tag = str(label).strip() or f'{int(sec//60):02d}:{int(sec%60):02d}'
        marks.append({'time': sec, 'label': tag})
        marks.sort(key=lambda m: m['time'])
        atomic_json(sidecar, data)
        return data


def remove_timestamp_mark(path, index):
    path = Path(path)
    with _METADATA_LOCK:
        sidecar = path.with_suffix(path.suffix + '.json')
        data = read_json(sidecar)
        marks = data.get('timestamps', [])
        if 0 <= index < len(marks):
            marks.pop(index)
            atomic_json(sidecar, data)
        return data


def trim_audio(source_path, start_seconds, end_seconds, destination_path=None):
    from audio_engine import find_ffmpeg
    ffmpeg = find_ffmpeg()
    if not ffmpeg:
        raise RuntimeError('Không tìm thấy FFmpeg.')
    source = Path(source_path)
    if not source.is_file():
        raise FileNotFoundError(f'Không tìm thấy file: {source_path}')
    start_seconds = max(0.0, float(start_seconds))
    end_seconds = float(end_seconds)
    if end_seconds <= start_seconds:
        raise ValueError('Thời gian kết thúc phải lớn hơn thời gian bắt đầu.')
    if destination_path is None:
        start_str = f'{int(start_seconds)}s'
        end_str = f'{int(end_seconds)}s'
        destination_path = source.with_name(f'{source.stem}_cut_{start_str}_{end_str}{source.suffix}')
    else:
        destination_path = Path(destination_path)
    cmd = [
        ffmpeg, '-hide_banner', '-loglevel', 'error', '-nostdin', '-y',
        '-ss', str(start_seconds),
        '-to', str(end_seconds),
        '-i', str(source)
    ]
    if source.suffix.lower() == '.mp3':
        cmd += ['-c:a', 'libmp3lame', '-b:a', '192k']
    else:
        cmd += ['-c:a', 'pcm_s16le']
    cmd.append(str(destination_path))
    proc = subprocess.run(cmd, capture_output=True, text=True,
                          creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0))
    if proc.returncode != 0 or not destination_path.is_file():
        raise RuntimeError('Lỗi cắt âm thanh: ' + proc.stderr[-500:])
    source_sidecar = source.with_suffix(source.suffix + '.json')
    if source_sidecar.is_file():
        meta = read_json(source_sidecar)
        trimmed_meta = dict(meta)
        trimmed_meta['duration'] = round(end_seconds - start_seconds, 2)
        cut_note = f'Cắt từ {source.name} [{int(start_seconds)}s - {int(end_seconds)}s]'
        old_note = meta.get('note', '').strip()
        trimmed_meta['note'] = f'{cut_note}\n{old_note}'.strip()
        if 'timestamps' in meta and isinstance(meta['timestamps'], list):
            new_ts = []
            for ts in meta['timestamps']:
                t = float(ts.get('time', 0))
                if start_seconds <= t <= end_seconds:
                    new_ts.append({'time': round(t - start_seconds, 1), 'label': ts.get('label', '')})
            trimmed_meta['timestamps'] = new_ts
        atomic_json(destination_path.with_suffix(destination_path.suffix + '.json'), trimmed_meta)
    return destination_path


def prepare_audio_for_gemini(source_path, max_bytes=18 * 1024 * 1024):
    """Prepares an audio file for Gemini API inline submission.
    If the file is already a compact MP3 and <= max_bytes, returns (source_path, False).
    Otherwise, downsamples/compresses to a speech-optimized Mono 16kHz MP3 to dramatically reduce
    payload size (e.g. 60 mins -> ~14MB, 30 mins -> ~7MB), overcoming the 20MB limit.
    Returns (prepared_path, is_temp).
    """
    source = Path(source_path)
    if not source.is_file():
        raise FileNotFoundError(f'Không tìm thấy file: {source_path}')

    file_size = source.stat().st_size
    if source.suffix.lower() == '.mp3' and file_size <= max_bytes:
        return source, False

    from audio_engine import find_ffmpeg
    ffmpeg = find_ffmpeg()
    if not ffmpeg:
        if file_size > 20 * 1024 * 1024:
            raise ValueError('File âm thanh quá 20MB và không tìm thấy FFmpeg để nén.')
        return source, False

    dur = track_duration(source)
    if dur <= 0.0:
        sidecar = source.with_suffix(source.suffix + '.json')
        if sidecar.is_file():
            try:
                dur = float(read_json(sidecar).get('duration') or 0.0)
            except (ValueError, TypeError):
                dur = 0.0
    bitrate = '32k'
    if dur > 6000:  # > 100 mins
        bitrate = '16k'
    elif dur > 4500:  # > 75 mins
        bitrate = '24k'

    import uuid
    temp_dir = source.parent
    temp_file = temp_dir / f'~gemini_opt_{uuid.uuid4().hex}.mp3'

    cmd = [
        ffmpeg, '-hide_banner', '-loglevel', 'error', '-nostdin', '-y',
        '-i', str(source),
        '-vn',
        '-ac', '1',
        '-ar', '16000',
        '-c:a', 'libmp3lame',
        '-b:a', bitrate,
        str(temp_file)
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True,
                          creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0))
    if proc.returncode != 0 or not temp_file.is_file():
        if temp_file.exists():
            temp_file.unlink(missing_ok=True)
        if file_size > 20 * 1024 * 1024:
            raise RuntimeError(f'Lỗi nén âm thanh cho Gemini: {proc.stderr[:200]}')
        return source, False

    if temp_file.stat().st_size > 20 * 1024 * 1024:
        temp_file.unlink(missing_ok=True)
        raise ValueError('Bản ghi quá dài vượt quá dung lượng xử lý tối đa của AI (hãy dùng công cụ Cắt đoạn để tóm tắt từng phần).')

    return temp_file, True


def format_call_minutes(path, metadata=None):
    """Formats full call minutes/summary memo ready for export or copy to clipboard."""
    path = Path(path)
    if metadata is None:
        metadata = read_json(path.with_suffix(path.suffix + '.json'))

    def _fmt_time(iso_str):
        try:
            return datetime.fromisoformat(iso_str).strftime('%H:%M:%S ngày %d/%m/%Y')
        except (ValueError, TypeError):
            return str(iso_str or 'Không rõ')

    caller = metadata.get('caller_name') or metadata.get('name') or path.stem
    ctype_str = call_type_label(metadata.get('call_type', ''))
    started = _fmt_time(metadata.get('started_at'))
    ended = _fmt_time(metadata.get('ended_at'))
    dur = metadata.get('duration')
    dur_str = f"{int(dur // 60):02d} phút {int(dur % 60):02d} giây" if isinstance(dur, (int, float)) else "Chưa xác định"

    lines = [
        "============================================================",
        "              BIÊN BẢN TÓM TẮT CUỘC GỌI ZALO",
        "============================================================",
        f"👤 Người liên hệ: {caller}",
        f"🎥 Loại cuộc gọi : {ctype_str}",
        f"📅 Thời gian gọi : {started}",
        f"⏱ Thời lượng    : {dur_str}",
        f"📁 Tệp ghi âm    : {path.name}",
        "------------------------------------------------------------",
    ]

    summary = metadata.get('summary', '').strip()
    if summary:
        lines.append("\n📌 TÓM TẮT NỘI DUNG CUỘC GỌI:")
        lines.append(summary)
        lines.append("\n" + "-" * 60)

    timestamps = metadata.get('timestamps', [])
    if timestamps:
        lines.append("\n⏱ CÁC MỐC THỜI GIAN ĐÁNH DẤU:")
        for ts in timestamps:
            sec = ts.get('time', 0)
            lbl = ts.get('label', '')
            lines.append(f"• [{int(sec//60):02d}:{int(sec%60):02d}] {lbl}")
        lines.append("\n" + "-" * 60)

    note = metadata.get('note', '').strip()
    if note:
        lines.append("\n📝 GHI CHÚ RIÊNG:")
        lines.append(note)
        lines.append("\n" + "-" * 60)

    transcription = metadata.get('transcription', '').strip()
    if transcription:
        lines.append("\n🎙 TOÀN VĂN BẢN BÓC BĂNG (TRANSCRIPT):")
        lines.append(transcription)
        lines.append("\n" + "-" * 60)

    lines.append("Xuất tự động từ phần mềm ZaloRec • Hỗ trợ bởi Gemini AI")
    lines.append("============================================================")
    return "\n".join(lines)


def format_call_minutes_markdown(path, metadata=None) -> str:
    """Format call minutes as clean Markdown (.md)."""
    path = Path(path)
    if metadata is None:
        metadata = read_json(path.with_suffix(path.suffix + '.json'))

    def _fmt_time(iso_str):
        try:
            return datetime.fromisoformat(iso_str).strftime('%H:%M:%S ngày %d/%m/%Y')
        except (ValueError, TypeError):
            return str(iso_str or 'Không rõ')

    caller = metadata.get('caller_name') or metadata.get('name') or path.stem
    ctype_str = call_type_label(metadata.get('call_type', ''))
    started = _fmt_time(metadata.get('started_at'))
    dur = metadata.get('duration')
    dur_str = f"{int(dur // 60):02d} phút {int(dur % 60):02d} giây" if isinstance(dur, (int, float)) else "Chưa xác định"

    md = [
        f"# 📋 Biên Bản Cuộc Gọi Zalo — {caller}",
        "",
        "| Thông tin | Chi tiết |",
        "| :--- | :--- |",
        f"| **Người liên hệ** | {caller} |",
        f"| **Loại cuộc gọi** | {ctype_str} |",
        f"| **Thời gian gọi** | {started} |",
        f"| **Thời lượng** | {dur_str} |",
        f"| **Tệp ghi âm** | `{path.name}` |",
        "",
    ]
    if metadata.get('summary', '').strip():
        md.extend(["## 📌 Tóm tắt & Việc cần làm", "", metadata['summary'].strip(), ""])
    timestamps = metadata.get('timestamps', [])
    if timestamps:
        md.extend(["## ⏱ Các mốc thời gian đánh dấu", ""])
        for ts in timestamps:
            sec = ts.get('time', 0)
            md.append(f"- **`[{int(sec//60):02d}:{int(sec%60):02d}]`** {ts.get('label', '')}")
        md.append("")
    if metadata.get('note', '').strip():
        md.extend(["## 📝 Ghi chú riêng", "", metadata['note'].strip(), ""])
    if metadata.get('transcription', '').strip():
        md.extend(["## 🎙 Toàn văn bóc băng (Transcript)", "", metadata['transcription'].strip(), ""])
    md.extend(["---", "*Xuất tự động từ phần mềm **ZaloRec** • Hỗ trợ bởi Google Gemini AI*"])
    return "\n".join(md)


def format_call_minutes_word_html(path, metadata=None) -> str:
    """Generate a rich Microsoft Word (.doc) compatible HTML document with clean Vietnamese styling."""
    import html as html_lib
    path = Path(path)
    if metadata is None:
        metadata = read_json(path.with_suffix(path.suffix + '.json'))

    def _fmt_time(iso_str):
        try:
            return datetime.fromisoformat(iso_str).strftime('%H:%M:%S ngày %d/%m/%Y')
        except (ValueError, TypeError):
            return str(iso_str or 'Không rõ')

    def _esc(val):
        return html_lib.escape(str(val or '')).replace('\n', '<br>')

    caller = metadata.get('caller_name') or metadata.get('name') or path.stem
    ctype_str = call_type_label(metadata.get('call_type', ''))
    started = _fmt_time(metadata.get('started_at'))
    dur = metadata.get('duration')
    dur_str = f"{int(dur // 60):02d} phút {int(dur % 60):02d} giây" if isinstance(dur, (int, float)) else "Chưa xác định"

    sections = []
    if metadata.get('summary', '').strip():
        sections.append(
            "<h2 style='color:#0A84FF;border-bottom:1px solid #D1D1D6;padding-bottom:4pt;'>📌 Tóm tắt nội dung & Việc cần làm</h2>"
            f"<div style='background:#F2F8FF;border-left:4px solid #0A84FF;padding:10pt;line-height:1.5;'>{_esc(metadata['summary'].strip())}</div>"
        )
    timestamps = metadata.get('timestamps', [])
    if timestamps:
        items = "".join(
            f"<li><b>[{int(ts.get('time', 0)//60):02d}:{int(ts.get('time', 0)%60):02d}]</b> {_esc(ts.get('label', ''))}</li>"
            for ts in timestamps
        )
        sections.append(
            "<h2 style='color:#C93400;border-bottom:1px solid #D1D1D6;padding-bottom:4pt;'>⏱ Các mốc thời gian quan trọng</h2>"
            f"<ul style='line-height:1.5;'>{items}</ul>"
        )
    if metadata.get('note', '').strip():
        sections.append(
            "<h2 style='color:#248A3D;border-bottom:1px solid #D1D1D6;padding-bottom:4pt;'>📝 Ghi chú riêng</h2>"
            f"<p style='line-height:1.5;'>{_esc(metadata['note'].strip())}</p>"
        )
    if metadata.get('transcription', '').strip():
        sections.append(
            "<h2 style='color:#1C1C1E;border-bottom:1px solid #D1D1D6;padding-bottom:4pt;'>🎙 Toàn văn bản bóc băng (Transcript)</h2>"
            f"<div style='line-height:1.6;color:#2C2C2E;'>{_esc(metadata['transcription'].strip())}</div>"
        )

    return f"""<html xmlns:o='urn:schemas-microsoft-com:office:office' xmlns:w='urn:schemas-microsoft-com:office:word' xmlns='http://www.w3.org/TR/REC-html40'>
<head><meta charset='utf-8'><title>Biên bản cuộc gọi - {html_lib.escape(caller)}</title></head>
<body style='font-family:"Segoe UI",Arial,sans-serif;font-size:11pt;color:#1C1C1E;margin:24pt;'>
  <h1 style='color:#0066CC;margin-bottom:4pt;'>BIÊN BẢN TÓM TẮT CUỘC GỌI ZALO</h1>
  <p style='color:#636366;margin-top:0;'>Xuất từ phần mềm ZaloRec • Hỗ trợ bởi Google Gemini AI</p>
  <table style='border-collapse:collapse;width:100%;margin:12pt 0;border:1px solid #D1D1D6;'>
    <tr><td style='padding:6pt 10pt;background:#F2F2F7;width:150pt;'><b>Người liên hệ</b></td><td style='padding:6pt 10pt;'>{_esc(caller)}</td></tr>
    <tr><td style='padding:6pt 10pt;background:#F2F2F7;'><b>Loại cuộc gọi</b></td><td style='padding:6pt 10pt;'>{_esc(ctype_str)}</td></tr>
    <tr><td style='padding:6pt 10pt;background:#F2F2F7;'><b>Thời gian gọi</b></td><td style='padding:6pt 10pt;'>{_esc(started)}</td></tr>
    <tr><td style='padding:6pt 10pt;background:#F2F2F7;'><b>Thời lượng</b></td><td style='padding:6pt 10pt;'>{_esc(dur_str)}</td></tr>
    <tr><td style='padding:6pt 10pt;background:#F2F2F7;'><b>Tệp ghi âm</b></td><td style='padding:6pt 10pt;'>{_esc(path.name)}</td></tr>
  </table>
  {''.join(sections)}
</body></html>"""


def verify_gemini_api_key(api_key: str) -> str:
    """Verify a Gemini API key in <1s without consuming generation tokens."""
    import urllib.request
    import urllib.error
    key = (api_key or '').strip()
    if not key:
        raise ValueError('Vui lòng nhập Gemini API Key trước khi kiểm tra.')
    url = f'https://generativelanguage.googleapis.com/v1beta/models?key={key}'
    req = urllib.request.Request(url, method='GET')
    try:
        with urllib.request.urlopen(req, timeout=15) as resp:
            body = json.loads(resp.read().decode('utf-8'))
            models = [m.get('name', '').split('/')[-1] for m in body.get('models', []) if 'gemini' in m.get('name', '')]
            return f'Kết nối thành công! Tài khoản hỗ trợ {len(models)} model Gemini.'
    except urllib.error.HTTPError as ex:
        err_msg = ex.read().decode('utf-8', errors='ignore')
        if ex.code in (400, 401, 403):
            raise RuntimeError(f'API Key không hợp lệ hoặc đã bị thu hồi (HTTP {ex.code}). Hãy kiểm tra lại tại aistudio.google.com.') from ex
        raise RuntimeError(f'Máy chủ Gemini phản hồi lỗi HTTP {ex.code}: {err_msg[:120]}') from ex
    except Exception as ex:
        raise RuntimeError(f'Không thể kết nối tới Google Gemini: {ex}') from ex


def _call_gemini_generate(api_key: str, parts_payload: list, model: str) -> str:
    import urllib.request
    import urllib.error
    req_data = json.dumps({'contents': [{'parts': parts_payload}]}).encode('utf-8')
    models_to_try = [model]
    for fallback in ('gemini-2.5-flash', 'gemini-2.5-flash-lite', 'gemini-2.0-flash', 'gemini-1.5-flash'):
        if fallback not in models_to_try:
            models_to_try.append(fallback)

    last_error = None
    last_err_msg = ''
    for m in models_to_try:
        url = f'https://generativelanguage.googleapis.com/v1beta/models/{m}:generateContent?key={api_key}'
        req = urllib.request.Request(url, data=req_data, headers={'Content-Type': 'application/json'}, method='POST')
        try:
            with urllib.request.urlopen(req, timeout=120) as resp:
                body = json.loads(resp.read().decode('utf-8'))
                candidates = body.get('candidates') or []
                if not candidates:
                    block_reason = body.get('promptFeedback', {}).get('blockReason', 'Không rõ')
                    raise RuntimeError(f'Gemini không phản hồi văn bản (Bị chặn: {block_reason}).')
                parts = candidates[0].get('content', {}).get('parts', [])
                text = ''.join(p.get('text', '') for p in parts if isinstance(p, dict)).strip()
                if not text:
                    finish_reason = candidates[0].get('finishReason', 'Không có nội dung')
                    raise RuntimeError(f'Gemini không tạo được văn bản (Lý do: {finish_reason}).')
                return text
        except urllib.error.HTTPError as ex:
            last_error = ex
            try:
                last_err_msg = ex.read().decode('utf-8', errors='ignore')
            finally:
                try:
                    ex.close()
                except Exception:
                    pass
            if ex.code in (404, 429, 500, 502, 503, 504):
                continue
            if ex.code in (400, 401, 403):
                raise RuntimeError(
                    f'Lỗi xác thực Gemini API ({ex.code}): Vui lòng kiểm tra lại Google Gemini API Key trong Cài đặt '
                    f'(lấy key miễn phí tại https://aistudio.google.com/app/apikey). Chi tiết: {last_err_msg[:120]}'
                ) from ex
            raise RuntimeError(f'Lỗi Gemini API ({ex.code}): {last_err_msg[:200]}') from ex
        except RuntimeError:
            raise
        except Exception as ex:
            raise RuntimeError(f'Không kết nối được Gemini API: {ex}') from ex

    if last_error is not None:
        if last_error.code == 429:
            raise RuntimeError('Đã chạm giới hạn lượt gọi miễn phí (HTTP 429) trên các model Gemini. Vui lòng đợi khoảng 30–60 giây rồi thử lại.') from last_error
        raise RuntimeError(f'Không tìm thấy model AI khả dụng (HTTP {last_error.code}): {last_err_msg[:150] or "Vui lòng thử lại sau."}') from last_error
    raise RuntimeError('Không thể gửi yêu cầu tới Gemini AI.')


def _split_audio_chunks_for_gemini(source: Path, segment_sec: int = 2400) -> list[tuple[Path, int]]:
    """Split ultra-long recordings into speech-optimized MP3 chunks under 20MB."""
    import uuid
    from audio_engine import find_ffmpeg
    ffmpeg = find_ffmpeg()
    if not ffmpeg:
        raise ValueError('Không tìm thấy FFmpeg để chia nhỏ bản ghi dài.')
    total_dur = probe_audio_duration(source)
    if total_dur <= 0:
        total_dur = 7200.0
    chunks = []
    offset = 0
    while offset < total_dur:
        chunk_file = source.parent / f'~gemini_opt_{uuid.uuid4().hex}.mp3'
        cmd = [
            ffmpeg, '-hide_banner', '-loglevel', 'error', '-nostdin', '-y',
            '-ss', str(offset), '-t', str(segment_sec),
            '-i', str(source), '-vn', '-ac', '1', '-ar', '16000',
            '-c:a', 'libmp3lame', '-b:a', '24k', str(chunk_file),
        ]
        proc = subprocess.run(cmd, capture_output=True, text=True,
                              creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0))
        if proc.returncode != 0 or not chunk_file.is_file() or chunk_file.stat().st_size < 128:
            chunk_file.unlink(missing_ok=True)
            break
        chunks.append((chunk_file, offset))
        offset += segment_sec
    if not chunks:
        raise RuntimeError('Không thể chia nhỏ bản ghi âm thanh dài cho AI.')
    return chunks


def transcribe_with_gemini(api_key, path, model='gemini-2.5-flash', task='transcribe'):
    import base64
    api_key = (api_key or '').strip()
    if not api_key:
        raise ValueError('Chưa nhập Gemini API Key. Vui lòng nhập API Key trong Cài đặt (lấy key miễn phí tại https://aistudio.google.com/app/apikey).')
    path = Path(path)
    if not path.is_file():
        raise FileNotFoundError('Không tìm thấy file âm thanh.')

    meta = read_json(path.with_suffix(path.suffix + '.json'))
    caller = (meta.get('caller_name') or '').strip()
    channel_mode = meta.get('channel_mode', 'mixed')
    call_type = (meta.get('call_type') or '').strip().lower()
    speaker_hint = ''
    if caller:
        speaker_hint += f' Người liên hệ trong cuộc gọi là "{caller}".'
    if call_type == 'group_video':
        speaker_hint += ' Đây là cuộc họp Video nhóm trên Zalo (có thể có nhiều người tham gia và chia sẻ màn hình); hãy phân biệt rõ các người nói (Người nói 1, Người nói 2... hoặc theo tên nếu nhắc tới) và tóm tắt quyết định chung.'
    elif call_type == 'video':
        speaker_hint += ' Đây là âm thanh thu từ cuộc gọi Video Zalo (có thể có thảo luận trực tiếp qua hình ảnh hoặc chia sẻ màn hình).'
    if channel_mode == 'split':
        speaker_hint += ' Kênh âm thanh Trái là giọng của Bạn (người dùng), kênh Phải là giọng của Đối tác/Khách.'

    summary_format = (
        '📌 TÓM TẮT NỘI DUNG CUỘC GỌI:\n'
        '- (3-6 gạch đầu dòng tóm tắt các vấn đề cốt lõi, số liệu, thỏa thuận được thảo luận)\n\n'
        '✅ DANH SÁCH VIỆC CẦN LÀM (ACTION ITEMS):\n'
        '- (Các cam kết, nhiệm vụ, người phụ trách, thời hạn, mốc hẹn gặp hoặc thanh toán nếu có)\n\n'
        '💡 ĐÁNH GIÁ THÁI ĐỘ / CẢM XÚC:\n'
        '- (Tích cực / Hợp tác / Bình thường / Căng thẳng kèm lý do ngắn gọn)'
    )

    if task == 'summary':
        prompt = (
            f'Bạn là thư ký chuyên nghiệp.{speaker_hint} '
            'Hãy nghe bản ghi âm cuộc gọi này và thực hiện tóm tắt chi tiết bằng tiếng Việt theo định dạng sau:\n\n'
            + summary_format
        )
    elif task == 'both':
        prompt = (
            f'Bạn là thư ký chuyên nghiệp.{speaker_hint} '
            'Hãy nghe bản ghi âm cuộc gọi này và thực hiện ĐỒNG THỜI 2 phần bằng tiếng Việt, '
            'ngăn cách chính xác giữa Phần 1 và Phần 2 bằng dòng chữ `===TRANSCRIPT===`:\n\n'
            'PHẦN 1 (Tóm tắt):\n'
            + summary_format +
            '\n\n===TRANSCRIPT===\n'
            'PHẦN 2 (Bóc băng chi tiết toàn bộ hội thoại):\n'
            '- Ghi rõ vai người nói (Bạn / Tên đối tác hoặc Người gọi / Người nhận) và mốc thời gian `[MM:SS]`.\n'
            '- Bóc băng đầy đủ, chính xác, trình bày sạch sẽ.'
        )
    else:
        prompt = (
            f'Bạn là thư ký chuyên nghiệp.{speaker_hint} '
            'Hãy nghe bản ghi âm cuộc gọi này và bóc băng chi tiết toàn bộ nội dung hội thoại bằng tiếng Việt:\n'
            '- Ghi rõ vai người nói nếu phân biệt được (Bạn / Người gọi / Người nhận hoặc Tên).\n'
            '- Kèm mốc thời gian `[MM:SS]` theo diễn biến cuộc trò chuyện.\n'
            'Trình bày rõ ràng, sạch sẽ, chuẩn xác.'
        )

    # Fast-path: if summarizing and a detailed transcript (>= 120 chars) already exists, summarize instantly from text!
    existing_transcript = (meta.get('transcription') or '').strip()
    if task == 'summary' and len(existing_transcript) >= 120:
        text_prompt = (
            f'Bạn là thư ký chuyên nghiệp.{speaker_hint} '
            'Dựa trên toàn văn bản bóc băng cuộc gọi dưới đây, hãy tóm tắt chi tiết bằng tiếng Việt theo định dạng sau:\n\n'
            + summary_format
            + '\n\n--- BẢN BÓC BĂNG CUỘC GỌI ---\n'
            + existing_transcript
        )
        summary_text = _call_gemini_generate(api_key, [{'text': text_prompt}], model)
        update_record_metadata(path, summary=summary_text)
        return summary_text

    temp_files_to_clean = []
    try:
        try:
            upload_path, is_temp = prepare_audio_for_gemini(path)
            if is_temp:
                temp_files_to_clean.append(upload_path)
            chunks = [(upload_path, 0)]
        except ValueError:
            # Ultra-long call (> 20MB even after compression): split into 40-minute MP3 chunks!
            chunks = _split_audio_chunks_for_gemini(path)
            temp_files_to_clean.extend(p for p, _ in chunks)

        if len(chunks) == 1:
            raw_bytes = chunks[0][0].read_bytes()
            b64 = base64.b64encode(raw_bytes).decode('ascii')
            mime = 'audio/mp3' if chunks[0][0].suffix.lower() == '.mp3' else 'audio/wav'
            result = _call_gemini_generate(
                api_key,
                [{'text': prompt}, {'inline_data': {'mime_type': mime, 'data': b64}}],
                model,
            )
            if task == 'both':
                if '===TRANSCRIPT===' in result:
                    sum_part, trans_part = result.split('===TRANSCRIPT===', 1)
                else:
                    sum_part, trans_part = result, ''
                sum_part = sum_part.replace('PHẦN 1 (Tóm tắt):', '').strip()
                trans_part = re.sub(r'^PHẦN 2[^:]*:\s*', '', trans_part.strip())
                updates = {'summary': sum_part}
                if trans_part:
                    updates['transcription'] = trans_part
                update_record_metadata(path, **updates)
                return sum_part
            if task == 'summary':
                update_record_metadata(path, summary=result)
            else:
                update_record_metadata(path, transcription=result)
            return result

        # Multi-chunk processing for multi-hour recordings
        chunk_transcripts = []
        for idx, (chunk_path, offset_sec) in enumerate(chunks, 1):
            b64 = base64.b64encode(chunk_path.read_bytes()).decode('ascii')
            offset_label = f'{offset_sec // 3600:02d}:{(offset_sec % 3600) // 60:02d}:{offset_sec % 60:02d}'
            chunk_prompt = (
                f'Bạn là thư ký chuyên nghiệp.{speaker_hint} '
                f'Đây là phần {idx}/{len(chunks)} của cuộc gọi dài (bắt đầu từ mốc {offset_label}). '
                'Hãy bóc băng chi tiết toàn bộ hội thoại trong phần này bằng tiếng Việt, ghi rõ vai người nói.'
            )
            part_text = _call_gemini_generate(
                api_key,
                [{'text': chunk_prompt}, {'inline_data': {'mime_type': 'audio/mp3', 'data': b64}}],
                model,
            )
            chunk_transcripts.append(f'--- Phần {idx}/{len(chunks)} (từ {offset_label}) ---\n{part_text}')

        full_transcript = '\n\n'.join(chunk_transcripts)
        if task in ('transcribe', 'both'):
            update_record_metadata(path, transcription=full_transcript)
        if task in ('summary', 'both'):
            synth_prompt = (
                f'Bạn là thư ký chuyên nghiệp.{speaker_hint} '
                'Dưới đây là toàn văn bản bóc băng của một cuộc gọi dài. Hãy tổng hợp và tóm tắt bằng tiếng Việt theo định dạng:\n\n'
                + summary_format + '\n\n--- TOÀN VĂN CUỘC GỌI ---\n' + full_transcript
            )
            summary_text = _call_gemini_generate(api_key, [{'text': synth_prompt}], model)
            update_record_metadata(path, summary=summary_text)
            return summary_text
        return full_transcript
    finally:
        for tf in temp_files_to_clean:
            try:
                if tf.is_file():
                    tf.unlink(missing_ok=True)
            except Exception:
                pass
