"""Dual-source Windows WASAPI audio recording, WAV/MP3 after explicit start."""
from __future__ import annotations

from datetime import datetime
from pathlib import Path
import faulthandler
import json
import multiprocessing
import os
import queue
import shutil
import sys
import subprocess
import tempfile
import threading
import time
import wave
from array import array
import uuid
import psutil
from app_paths import app_root
from recording_names import recording_stem
from recording_library import atomic_json, read_json, unique_path, track_duration, live_owner

try:
    import pyaudiowpatch as pyaudio
except ImportError:
    pyaudio = None

OUTPUT_RATE = 48000
CHUNK_FRAMES = 1024
ENCODE_TIMEOUT = 600
STOP_TIMEOUT = 3


def find_ffmpeg():
    app_dir = app_root()
    bundled = app_dir / 'tools' / 'ffmpeg.exe'
    if bundled.is_file():
        return str(bundled)
    executable = shutil.which('ffmpeg')
    if executable:
        return executable
    packages = Path(os.environ.get('LOCALAPPDATA', str(Path.home()))) / 'Microsoft/WinGet/Packages'
    return next((str(p) for p in packages.glob('Gyan.FFmpeg_*/ffmpeg-*/bin/ffmpeg.exe')
                 if p.is_file()), None)


def write_status(path, data):
    temporary = path.with_suffix('.writing')
    temporary.write_text(json.dumps(data), encoding='utf-8')
    temporary.replace(path)


def capture_process(role, dev_index, target, stop_signal):
    """One PortAudio runtime per process; native crashes cannot kill the UI."""
    started, faults, segments = {}, [], []
    status = target.with_suffix('.json')
    auto_reconnect = bool(read_json(target.parent / 'session.json').get('auto_reconnect', True))
    with target.with_suffix('.crash.log').open('w', encoding='utf-8') as crash_log:
        faulthandler.enable(file=crash_log)
        try:
            capture_track(role, dev_index, target, stop_signal, started, faults,
                          threading.Lock(), status, auto_reconnect=auto_reconnect, segments_out=segments)
        finally:
            write_status(status, {'started': started.get(role), 'faults': faults, 'segments': segments})
            faulthandler.disable()


def scan_devices():
    if pyaudio is None:
        raise RuntimeError('Chưa cài thư viện PyAudioWPatch.')
    pa = pyaudio.PyAudio()
    try:
        host = pa.get_host_api_info_by_type(pyaudio.paWASAPI)
        api_id = int(host['index'])
        microphones = [dict(d) for d in pa.get_device_info_generator()
                       if int(d.get('hostApi', -1)) == api_id and
                       d.get('maxInputChannels', 0) > 0 and not d.get('isLoopbackDevice', False)]
        speakers = [dict(d) for d in pa.get_loopback_device_info_generator()]
        if not microphones or not speakers:
            raise RuntimeError('Không tìm thấy cả micro và thiết bị phát WASAPI. Kiểm tra cài đặt âm thanh Windows.')
        try:
            mic_index = int(host['defaultInputDevice'])
        except Exception:
            mic_index = int(microphones[0]['index'])
        try:
            output_index = int(pa.get_default_wasapi_loopback()['index'])
        except Exception:
            output_index = int(speakers[0]['index'])
        return microphones, speakers, mic_index, output_index
    finally:
        pa.terminate()


def _open_capture_stream(pa, dev_index, dev):
    """Open WASAPI stream with fallback matrix for Bluetooth HFP Mono / USB webcams."""
    max_ch = min(2, int(dev['maxInputChannels']))
    default_rate = int(dev['defaultSampleRate'])
    if max_ch < 1 or default_rate < 1:
        raise RuntimeError('Thiết bị âm thanh không hỗ trợ định dạng yêu cầu.')
    candidates = []
    for cand in ((max_ch, default_rate), (1, default_rate), (max_ch, OUTPUT_RATE), (1, 16000)):
        if cand not in candidates and cand[0] >= 1 and cand[1] >= 8000:
            candidates.append(cand)
    last_err = None
    for ch, rate in candidates:
        try:
            stream = pa.open(format=pyaudio.paInt16, channels=ch, rate=rate,
                             input=True, input_device_index=dev_index, frames_per_buffer=CHUNK_FRAMES)
            return stream, ch, rate
        except Exception as ex:
            last_err = ex
    raise last_err


def _resolve_live_device_index(pa, role, fallback_index):
    try:
        if role == 'speaker':
            return int(pa.get_default_wasapi_loopback()['index'])
        host = pa.get_host_api_info_by_type(pyaudio.paWASAPI)
        idx = int(host['defaultInputDevice'])
        if idx >= 0:
            return idx
    except Exception:
        pass
    return fallback_index


def capture_track(role, dev_index, target, stop_signal, started, faults, lock, status=None,
                  auto_reconnect=False, segments_out=None):
    pa = None
    stream = None
    segments = segments_out if segments_out is not None else []
    reconnect_count = 0
    max_reconnects = 3
    current_target = Path(target)
    current_dev_index = dev_index
    try:
        pa = pyaudio.PyAudio()
        dev = pa.get_device_info_by_index(current_dev_index)
        stream, channels, sample_rate = _open_capture_stream(pa, current_dev_index, dev)
        seg_started = time.perf_counter()
        with lock:
            started[role] = seg_started
        segments.append({'file': current_target.name, 'started': seg_started})
        if status is not None:
            write_status(status, {'started': started[role], 'faults': [], 'segments': segments, 'reconnected': reconnect_count})

        while not stop_signal.is_set():
            reconnecting = False
            with current_target.open('wb', buffering=0) as raw, wave.open(raw, 'wb') as f:
                f.setnchannels(channels)
                f.setsampwidth(2)
                f.setframerate(sample_rate)
                f.writeframes(b'')
                frames_written = 0
                last_report = time.monotonic()
                peak = 0.0
                while not stop_signal.is_set():
                    try:
                        available = stream.get_read_available()
                        if available > 0:
                            data = stream.read(min(CHUNK_FRAMES, available), exception_on_overflow=False)
                            f.writeframes(data)
                            frames_written += len(data) // (channels * 2)
                            even_len = len(data) - (len(data) % 2)
                            if even_len > 0:
                                samples = array('h', data[:even_len])
                                lo, hi = min(samples), max(samples)
                                peak = max(peak, max(-lo, hi) / 32768.0)
                        else:
                            # WASAPI loopback supplies no packets when the endpoint is silent.
                            # Never wait in a blocking read for packets that may never arrive.
                            if role == 'speaker':
                                elapsed_frames = int((time.perf_counter() - seg_started) * sample_rate)
                                missing = elapsed_frames - frames_written - int(sample_rate * 0.1)
                                if missing > 0:
                                    count = min(missing, CHUNK_FRAMES)
                                    f.writeframes(b'\0' * (count * channels * 2))
                                    frames_written += count
                            stop_signal.wait(0.01)
                    except (OSError, IOError, RuntimeError):
                        if not auto_reconnect or reconnect_count >= max_reconnects or stop_signal.is_set():
                            raise
                        reconnecting = True
                        break
                    now = time.monotonic()
                    if status is not None and now - last_report >= 0.2:
                        try:
                            write_status(status, {'started': started[role], 'faults': [],
                                                 'level': peak, 'updated': now,
                                                 'segments': segments, 'reconnected': reconnect_count})
                        except OSError:
                            pass  # A brief status-file conflict must not interrupt recording.
                        last_report, peak = now, 0.0
            if not reconnecting:
                break
            reconnect_count += 1
            if stream is not None:
                try:
                    stream.stop_stream()
                    stream.close()
                except Exception:
                    pass
                stream = None
            if pa is not None:
                try:
                    pa.terminate()
                except Exception:
                    pass
                pa = None
            stop_signal.wait(0.35)
            if stop_signal.is_set():
                break
            pa = pyaudio.PyAudio()
            current_dev_index = _resolve_live_device_index(pa, role, current_dev_index)
            dev = pa.get_device_info_by_index(current_dev_index)
            stream, channels, sample_rate = _open_capture_stream(pa, current_dev_index, dev)
            current_target = Path(target).with_name(f'{role}_seg{reconnect_count}.wav')
            seg_started = time.perf_counter()
            segments.append({'file': current_target.name, 'started': seg_started})
            if status is not None:
                try:
                    write_status(status, {'started': started[role], 'faults': [],
                                         'segments': segments, 'reconnected': reconnect_count})
                except OSError:
                    pass
    except Exception as ex:
        with lock:
            faults.append(f'{role}: {ex}')
        stop_signal.set()
    finally:
        if stream is not None:
            try:
                stream.stop_stream()
                stream.close()
            except Exception:
                pass
        if pa is not None:
            try:
                pa.terminate()
            except Exception:
                pass


def compute_wav_peaks(wav_paths, bars=72) -> list[float]:
    """O(1) constant-time waveform peak sampling across one or more WAV tracks."""
    combined = [0.0] * bars
    has_any = False
    for wav_path in wav_paths:
        try:
            with wave.open(str(wav_path), 'rb') as wf:
                nframes = wf.getnframes()
                sampwidth = wf.getsampwidth()
                nchannels = wf.getnchannels()
                if nframes < 1 or sampwidth != 2 or nchannels < 1:
                    continue
                has_any = True
                window = min(2048, max(64, nframes // bars))
                for i in range(bars):
                    pos = min(max(0, nframes - 1), int(i * nframes / bars))
                    wf.setpos(pos)
                    raw = wf.readframes(window)
                    even_len = len(raw) - (len(raw) % 2)
                    if even_len > 0:
                        arr = array('h', raw[:even_len])
                        lo, hi = min(arr), max(arr)
                        amp = max(-lo, hi) / 32768.0
                        if amp > combined[i]:
                            combined[i] = amp
        except Exception:
            continue
    if not has_any:
        return []
    top = max(combined)
    if top <= 0.001:
        return [0.08] * bars
    return [round(max(0.08, min(1.0, (v / top) ** 0.7)), 3) for v in combined]


def encode_audio(speaker_file, microphone_file, started, destination, kind, channel_mode='mixed', normalize=False, denoise=False, extra_segments=None):
    ffmpeg = find_ffmpeg()
    if not ffmpeg:
        raise RuntimeError('Không tìm thấy FFmpeg. Chạy: winget install -e --id Gyan.FFmpeg, rồi mở lại ứng dụng.')
    role_segments = []
    for role, primary in (('speaker', speaker_file), ('microphone', microphone_file)):
        segs = []
        if track_duration(primary) > 0:
            segs.append((Path(primary), started.get(role, 0)))
        if extra_segments and role in extra_segments:
            for seg_path, seg_start in extra_segments[role]:
                if track_duration(seg_path) > 0:
                    segs.append((Path(seg_path), seg_start))
        if segs:
            role_segments.append((role, segs))
    if not role_segments:
        raise RuntimeError('Không có nguồn âm thanh hợp lệ để lưu.')
    all_starts = [st for _, segs in role_segments for _, st in segs]
    if any(not isinstance(st, (int, float)) or st <= 0 for st in all_starts):
        role_segments = [(r, [(p, 0) for p, _ in segs]) for r, segs in role_segments]
        origin = 0
    else:
        origin = min(all_starts)
    cmd = [ffmpeg, '-hide_banner', '-loglevel', 'error', '-nostdin', '-n']
    graph = []
    tracks = [(role, segs[0][0]) for role, segs in role_segments]
    track_roles = [role for role, _ in tracks]
    input_idx = 0
    for role_idx, (role, segs) in enumerate(role_segments):
        dsp = []
        if denoise:
            if role == 'microphone':
                dsp.extend(['highpass=f=70', 'afftdn=nf=-25'])
            else:
                dsp.append('afftdn=nf=-22')
        if normalize:
            dsp.append('dynaudnorm=f=150:g=15:m=8:s=12:c=0')

        if len(segs) == 1:
            seg_path, seg_st = segs[0]
            cmd += ['-i', str(seg_path)]
            delay = max(0, round(1000 * (seg_st - origin)))
            chain = [f'aresample={OUTPUT_RATE}', f'adelay={delay}:all=1'] + dsp
            graph.append(f'[{input_idx}:a]' + ','.join(chain) + f'[a{role_idx}]')
            input_idx += 1
        else:
            seg_labels = []
            for k, (seg_path, seg_st) in enumerate(segs):
                cmd += ['-i', str(seg_path)]
                delay = max(0, round(1000 * (seg_st - origin)))
                lbl = f'sr{role_idx}_{k}'
                graph.append(f'[{input_idx}:a]aresample={OUTPUT_RATE},adelay={delay}:all=1[{lbl}]')
                seg_labels.append(f'[{lbl}]')
                input_idx += 1
            comb = ''.join(seg_labels) + f'amix=inputs={len(segs)}:duration=longest:dropout_transition=0:normalize=0'
            if dsp:
                comb += ',' + ','.join(dsp)
            graph.append(comb + f'[a{role_idx}]')
    if len(tracks) == 2 and channel_mode == 'split':
        mic_idx = track_roles.index('microphone')
        spk_idx = track_roles.index('speaker')
        graph.append(f'[a{mic_idx}]aformat=channel_layouts=mono[mic_m]')
        graph.append(f'[a{spk_idx}]aformat=channel_layouts=mono[spk_m]')
        graph.append('[mic_m][spk_m]amerge=inputs=2,alimiter=limit=0.95[out]')
    elif len(tracks) == 2:
        graph.append('[a0][a1]amix=inputs=2:duration=longest:dropout_transition=0:normalize=0,alimiter=limit=0.95[out]')
    else:
        graph.append('[a0]alimiter=limit=0.95[out]')
    cmd += ['-filter_complex', ';'.join(graph), '-map', '[out]', '-ac', '2', '-ar', str(OUTPUT_RATE)]
    if kind == 'MP3':
        cmd += ['-c:a', 'libmp3lame', '-b:a', '192k']
    else:
        cmd += ['-c:a', 'pcm_s16le']
    destination = Path(destination)
    temporary = destination.with_name(f'.{uuid.uuid4().hex}.partial{destination.suffix}')
    cmd.append(str(temporary))
    try:
        proc = subprocess.run(cmd, capture_output=True, text=True,
                              timeout=ENCODE_TIMEOUT,
                              creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0))
    except subprocess.TimeoutExpired as ex:
        raise RuntimeError('FFmpeg quá thời gian xử lý; WAV gốc được giữ lại để khôi phục.') from ex
    if proc.returncode:
        raise RuntimeError('Không thể ghép âm thanh: ' + proc.stderr[-1300:])
    if not temporary.is_file() or temporary.stat().st_size <= 44:
        raise RuntimeError('FFmpeg không tạo ra tệp có dữ liệu.')
    if destination.exists():
        raise FileExistsError(f'Tệp đã tồn tại, không ghi đè: {destination}')
    temporary.rename(destination)


class AudioSession:
    def __init__(self, events: queue.Queue):
        self.events = events
        self.state = 'idle'
        self.recorded_from: float | None = None
        self.recording_file: Path | None = None
        self._context = multiprocessing.get_context('spawn')
        self._workers = []
        self._stop = self._context.Event()
        self._lock = threading.Lock()
        self._started: dict[str, float] = {}
        self._faults: list[str] = []
        self._temporary: Path | None = None
        self._file_kind = 'MP3'
        self._forced_workers = set()
        self.elapsed = 0.0
        self.levels = {'speaker': 0.0, 'microphone': 0.0}
        self._launch_time = None
        self.session_details = {}
        self._ended_at = None
        self._channel_mode = 'mixed'
        self._normalize = False
        self._denoise = False
        self._live_bookmarks = []
        self._is_automatic = False
        self._filter_short_calls = True
        self._caller_name = ''
        self._call_type = 'voice'
        self._auto_reconnect = True
        self._segments: dict[str, list[dict]] = {}
        self._reported_reconnects: dict[str, int] = {}

    def start(self, microphone: int, speaker: int, folder: Path, file_kind: str, caller_name: str = '',
              channel_mode: str = 'mixed', normalize: bool = False, denoise: bool = False,
              is_automatic: bool = False, filter_short_calls: bool = True,
              call_type: str = 'voice', auto_reconnect: bool = True):
        if self.state != 'idle':
            return False
        if pyaudio is None:
            raise RuntimeError('Chưa cài PyAudioWPatch.')
        if not find_ffmpeg():
            raise RuntimeError('Không tìm thấy FFmpeg. Vui lòng mở lại ứng dụng sau khi cài FFmpeg.')
        folder.mkdir(parents=True, exist_ok=True)
        if shutil.disk_usage(folder).free < 256 * 1024 * 1024:
            raise RuntimeError('Ổ lưu bản ghi còn dưới 256 MB. Hãy giải phóng dung lượng trước khi ghi.')
        self._storage_checked = 0.0
        temp = Path(tempfile.mkdtemp(prefix='zcc_temp_', dir=folder))
        self._temporary = temp
        self._stop = self._context.Event()
        self._started = {}
        self._faults = []
        self._forced_workers = set()
        self.elapsed = 0.0
        self.levels = {'speaker': 0.0, 'microphone': 0.0}
        self._file_kind = file_kind
        self._channel_mode = channel_mode
        self._normalize = normalize
        self._denoise = bool(denoise)
        self._live_bookmarks = []
        self._is_automatic = bool(is_automatic)
        self._filter_short_calls = bool(filter_short_calls)
        self._caller_name = (caller_name or '').strip()
        self._call_type = call_type if call_type in ('voice', 'video', 'group_video') else 'voice'
        self._auto_reconnect = bool(auto_reconnect)
        self._segments = {}
        self._reported_reconnects = {}
        self._session_date = datetime.now()
        self._ended_at = None
        filename = recording_stem(caller_name, self._session_date)
        dest = folder / f'{filename}.{file_kind.lower()}'
        i = 2
        while dest.exists():
            dest = folder / f'{filename}_{i}.{file_kind.lower()}'
            i += 1
        self.recording_file = dest
        atomic_json(temp / 'session.json', {'pid': os.getpid(), 'process_created': psutil.Process().create_time(),
                    'active': True, 'destination': str(dest), 'format': file_kind,
                    'caller_name': self._caller_name, 'call_type': self._call_type,
                    'auto_reconnect': self._auto_reconnect,
                    'created': self._session_date.isoformat(),
                    'session_details': dict(self.session_details)})
        self._workers = [
            self._context.Process(name='speaker', target=capture_process,
                                  args=('speaker', speaker, temp / 'speaker.wav', self._stop)),
            self._context.Process(name='microphone', target=capture_process,
                                  args=('microphone', microphone, temp / 'microphone.wav', self._stop)),
        ]
        self.state = 'starting'
        self.recorded_from = None
        self._launch_time = time.monotonic()
        launched = []
        try:
            for worker in self._workers:
                worker.start()
                launched.append(worker)
        except Exception as ex:
            self._workers = launched
            with self._lock:
                self._faults.append(f'Không khởi động được luồng thu âm: {ex}')
            self.stop()
            return False
        self.events.put(('info', 'Đang mở micro và thiết bị phát trong tiến trình riêng...'))
        return True

    def set_caller_name(self, name):
        """Update the destination before saving, without restarting capture."""
        if not name or self.state not in ('starting', 'recording'):
            return
        stem = recording_stem(name, self._session_date)
        destination = self.recording_file.with_name(stem + self.recording_file.suffix)
        index = 2
        while destination.exists():
            destination = destination.with_name(f'{stem}_{index}{self.recording_file.suffix}')
            index += 1
        self._caller_name = name.strip()
        manifest = self._temporary / 'session.json'
        data = json.loads(manifest.read_text(encoding='utf-8'))
        data['destination'] = str(destination)
        data['caller_name'] = self._caller_name
        atomic_json(manifest, data)
        self.recording_file = destination

    def set_call_type(self, call_type: str):
        """Upgrade call_type (e.g. voice -> video) live without interrupting capture."""
        if call_type not in ('voice', 'video', 'group_video') or self.state not in ('starting', 'recording'):
            return
        self._call_type = call_type
        if self._temporary:
            try:
                manifest_path = self._temporary / 'session.json'
                manifest = read_json(manifest_path)
                manifest['call_type'] = call_type
                atomic_json(manifest_path, manifest)
            except OSError:
                pass

    def add_bookmark(self, seconds, label='Mốc đánh dấu'):
        sec = max(0.0, round(float(seconds), 1))
        with self._lock:
            self._live_bookmarks.append({'time': sec, 'label': str(label)})

    def stop(self):
        if self.state not in ('starting', 'recording'):
            return False
        self.elapsed = max(0, time.monotonic() - self.recorded_from) if self.recorded_from else 0
        self._ended_at = datetime.now().isoformat()
        if self._temporary:
            try:
                manifest_path = self._temporary / 'session.json'
                manifest = read_json(manifest_path)
                manifest['ended_at'] = self._ended_at
                atomic_json(manifest_path, manifest)
            except OSError as ex:
                self.events.put(('info', 'Không lưu được thời điểm kết thúc: ' + str(ex)))
        self.state = 'saving'
        self._stop.set()
        threading.Thread(target=self._complete, daemon=True).start()
        return True

    def error_if_any(self) -> str | None:
        self._read_worker_status()
        if self.state in ('starting', 'recording') and self._temporary and time.monotonic() - getattr(self, '_storage_checked', 0) >= 5:
            self._storage_checked = time.monotonic()
            try:
                if shutil.disk_usage(self._temporary).free < 128 * 1024 * 1024:
                    with self._lock:
                        warning = 'Dung lượng còn dưới 128 MB; dừng thu để lưu phần đã ghi.'
                        if warning not in self._faults:
                            self._faults.append(warning)
            except OSError as ex:
                with self._lock:
                    warning = 'Không truy cập được ổ lưu bản ghi: ' + str(ex)
                    if warning not in self._faults:
                        self._faults.append(warning)
        with self._lock:
            return '; '.join(self._faults) if self._faults else None

    def _read_worker_status(self):
        with self._lock:
            for worker in self._workers:
                role = worker.name
                if self._temporary is not None and isinstance(role, str):
                    try:
                        data = json.loads((self._temporary / f'{role}.json').read_text(encoding='utf-8'))
                        if data.get('started') is not None:
                            self._started[role] = data['started']
                        if isinstance(data.get('segments'), list):
                            self._segments[role] = data['segments']
                        reconn = int(data.get('reconnected') or 0)
                        if reconn > self._reported_reconnects.get(role, 0):
                            self._reported_reconnects[role] = reconn
                            label_role = 'loa/tai nghe' if role == 'speaker' else 'micro'
                            self.events.put(('info', f'Đã tự động nối lại {label_role} sau khi thay đổi thiết bị âm thanh.'))
                        self.levels[role] = float(data.get('level', 0)) if time.monotonic() - data.get('updated', 0) < 1.5 else 0
                        for fault in data.get('faults', []):
                            if fault not in self._faults:
                                self._faults.append(fault)
                    except (OSError, ValueError):
                        pass
                code = worker.exitcode
                if isinstance(code, int) and code != 0 and role not in self._forced_workers:
                    fault = f'{role}: tiến trình thu âm bị lỗi (0x{code & 0xffffffff:08X}). WAV/log tạm: {self._temporary}'
                    if fault not in self._faults:
                        self._faults.append(fault)
                    self._stop.set()
            if self.state == 'starting' and len(self._started) == 2 and not self._faults:
                self.recorded_from = time.monotonic() - max(0, time.perf_counter() - min(self._started.values()))
                self.state = 'recording'
                self.events.put(('ready', 'Hai nguồn thu đã sẵn sàng.'))
            elif self.state == 'starting' and self._launch_time and time.monotonic() - self._launch_time > 15:
                if 'Quá thời gian mở thiết bị.' not in self._faults:
                    self._faults.append('Quá thời gian mở thiết bị.')

    def refresh(self):
        if self.state in ('starting', 'recording'):
            self._read_worker_status()

    def _collect_extra_segments(self, temp):
        extra = {}
        for role in ('speaker', 'microphone'):
            role_segs = []
            recorded_segs = getattr(self, '_segments', {}).get(role, [])
            if len(recorded_segs) > 1:
                for seg in recorded_segs[1:]:
                    seg_path = temp / seg['file']
                    if track_duration(seg_path) > 0:
                        role_segs.append((seg_path, seg.get('started') or self._started.get(role, 0)))
            else:
                # Recovery fallback: check for *_seg*.wav files on disk
                prev_end = (self._started.get(role, 0) or 0) + track_duration(temp / f'{role}.wav')
                for seg_path in sorted(temp.glob(f'{role}_seg*.wav')):
                    d = track_duration(seg_path)
                    if d > 0:
                        role_segs.append((seg_path, prev_end))
                        prev_end += d
            if role_segs:
                extra[role] = role_segs
        return extra

    def _save_tracks(self, temp, destination, kind, recovering=False):
        sources = {role: temp / f'{role}.wav' for role in ('speaker', 'microphone')}
        extra_segments = self._collect_extra_segments(temp)
        available = [role for role, path in sources.items() if track_duration(path) > 0 or bool(extra_segments.get(role))]
        if not available:
            raise RuntimeError('Chưa thu được dữ liệu âm thanh. Hãy kiểm tra thiết bị.')
        incomplete = len(available) < 2 or bool(self._faults)
        label = ('Chỉ micro' if available == ['microphone'] else 'Chỉ loa') if len(available) == 1 else ('Không đầy đủ' if incomplete else 'Đủ hai nguồn')
        if incomplete:
            destination = destination.with_stem(destination.stem + ' - ' + label)
        destination = unique_path(destination)
        has_dsp = (getattr(self, '_channel_mode', 'mixed') != 'mixed'
                   or getattr(self, '_normalize', False)
                   or getattr(self, '_denoise', False))
        if has_dsp or extra_segments:
            kwargs = {
                'channel_mode': getattr(self, '_channel_mode', 'mixed'),
                'normalize': getattr(self, '_normalize', False),
                'denoise': getattr(self, '_denoise', False),
            }
            if extra_segments:
                kwargs['extra_segments'] = extra_segments
            encode_audio(sources['speaker'], sources['microphone'], self._started, destination, kind, **kwargs)
        else:
            encode_audio(sources['speaker'], sources['microphone'], self._started, destination, kind)
        self.recording_file = destination
        role_durations = {}
        for r in available:
            base_dur = track_duration(sources[r])
            extra_list = extra_segments.get(r, [])
            if extra_list and self._started.get(r, 0) > 0:
                last_p, last_st = extra_list[-1]
                role_durations[r] = max(base_dur, (last_st - self._started[r]) + track_duration(last_p))
            else:
                role_durations[r] = base_dur + sum(track_duration(p) for p, _ in extra_list)
        duration = max(role_durations.values())
        manifest = read_json(temp / 'session.json')
        details = manifest.get('session_details', {})
        ended_at = (manifest.get('ended_at') if recovering else self._ended_at)
        try:
            existing_ts = details.get('timestamps', [])
            combined_ts = list(existing_ts) + list(self._live_bookmarks)
            combined_ts.sort(key=lambda m: m.get('time', 0))
            saved_caller = (manifest.get('caller_name', '') if recovering
                            else (getattr(self, '_caller_name', '') or manifest.get('caller_name', '')))
            saved_call_type = (manifest.get('call_type', 'voice') if recovering
                               else (getattr(self, '_call_type', 'voice') or manifest.get('call_type', 'voice')))
            peak_wavs = (
                [sources[r] for r in available if track_duration(sources[r]) > 0]
                + [p for r in available for p, _ in extra_segments.get(r, [])]
            )
            peaks = compute_wav_peaks(peak_wavs)
            meta_payload = {
                'duration': duration, 'status': label, 'sources': available,
                'caller_name': saved_caller,
                'call_type': saved_call_type,
                'reconnected': bool(extra_segments),
                'timestamps': combined_ts,
                'created': datetime.now().isoformat(), 'recovered': recovering,
                'started_at': manifest.get('created'), 'ended_at': ended_at,
                'devices': details.get('devices', {}), 'purpose': details.get('purpose', 'call'),
                'source_durations': role_durations,
                'channel_mode': getattr(self, '_channel_mode', 'mixed'),
                'normalized': getattr(self, '_normalize', False),
                'denoised': getattr(self, '_denoise', False),
                'warnings': list(self._faults),
            }
            if peaks:
                meta_payload['peaks'] = peaks
            atomic_json(destination.with_suffix(destination.suffix + '.json'), meta_payload)
            manifest = read_json(temp / 'session.json')
            manifest.update(active=False, saved_to=str(destination), ended_at=ended_at)
            atomic_json(temp / 'session.json', manifest)
        except OSError as ex:
            self.events.put(('info', f'Đã lưu âm thanh, nhưng chưa lưu được thông tin bổ sung: {ex}'))
        if incomplete or recovering:
            self.events.put(('info', f'{label}. Giữ WAV gốc tại: {temp}'))
        else:
            shutil.rmtree(temp, ignore_errors=True)
        return destination

    def _complete(self):
        temp = self._temporary
        outcome = None
        try:
            deadline = time.monotonic() + STOP_TIMEOUT
            for worker in self._workers:
                worker.join(timeout=max(0, deadline - time.monotonic()))
            for worker in self._workers:
                if worker.is_alive():
                    self._forced_workers.add(worker.name)
                    worker.terminate()
                    worker.join(timeout=2)
                    self.events.put(('info', f'Đã yêu cầu kết thúc nguồn {worker.name} bị treo; lưu dữ liệu đã thu.'))
            if any(worker.is_alive() for worker in self._workers):
                self.state = 'blocked'
                self.events.put(('blocked', 'Thiết bị chưa dừng. Đang chờ giải phóng micro/loa; chưa thể ghi phiên mới.'))
                return
            self._read_worker_status()
            if getattr(self, '_is_automatic', False) and getattr(self, '_filter_short_calls', True) and self.session_details.get('purpose') != 'audio_check':
                sources = {role: temp / f'{role}.wav' for role in ('speaker', 'microphone')}
                extra_segments = self._collect_extra_segments(temp)
                available = [role for role, p in sources.items() if track_duration(p) > 0 or bool(extra_segments.get(role))]
                max_dur = max(
                    (track_duration(sources[r]) + sum(track_duration(p) for p, _ in extra_segments.get(r, []))
                     for r in available),
                    default=0.0,
                )
                if max_dur < 5.0:
                    shutil.rmtree(temp, ignore_errors=True)
                    outcome = ('discarded', f'Cuộc gọi kết thúc quá nhanh ({max_dur:.1f}s, nhỡ hoặc từ chối) — tự động bỏ qua.')
                    return
            self._save_tracks(temp, self.recording_file, self._file_kind)
            outcome = ('saved', str(self.recording_file))
        except Exception as ex:
            outcome = ('error', f'{ex}\n\nTệp WAV tạm (nếu có): {temp}')
            if temp is not None:
                try:
                    manifest = read_json(temp / 'session.json')
                    manifest['active'] = False
                    atomic_json(temp / 'session.json', manifest)
                except OSError:
                    pass
        finally:
            if outcome is not None:
                self.recorded_from = None
                self.state = 'idle'
                self.events.put(outcome)

    def recover(self, temp, kind='MP3'):
        if self.state != 'idle':
            raise RuntimeError('Hãy chờ phiên hiện tại lưu xong.')
        temp = Path(temp)
        manifest = read_json(temp / 'session.json')
        if live_owner(manifest):
            raise RuntimeError('Phiên này đang được ứng dụng khác sử dụng.')
        if manifest.get('saved_to'):
            raise RuntimeError('Phiên này đã được lưu: ' + manifest['saved_to'])
        if not manifest:
            for proc in psutil.process_iter(['name', 'pid']):
                if proc.info['pid'] != os.getpid() and (proc.info['name'] or '').lower() in ('zalorec.exe', 'zalocallcompanion.exe'):
                    # Old versions do not write a manifest, so do not recover while they may be writing.
                    try:
                        if proc.pid not in {p.pid for p in psutil.Process().parents()}:
                            raise RuntimeError('Hãy đóng các bản Companion cũ trước khi khôi phục phiên cũ.')
                    except psutil.NoSuchProcess:
                        pass
        self.state = 'saving'
        self._faults = []
        self.elapsed = 0
        self._started = {role: read_json(temp / f'{role}.json').get('started', 0) or 0 for role in ('speaker', 'microphone')}
        def complete_recovery():
            try:
                name = Path(manifest.get('destination', '')).stem or ('Khoi phuc - ' + temp.name)
                destination = temp.parent / (name + ' - Khoi phuc.' + kind.lower())
                result = self._save_tracks(temp, destination, kind, recovering=True)
                outcome = ('saved', str(result))
            except Exception as ex:
                outcome = ('error', f'Không khôi phục được: {ex}\nWAV gốc: {temp}')
            self.state = 'idle'
            self.events.put(outcome)
        threading.Thread(target=complete_recovery, daemon=True).start()

    def retry_completion(self):
        """Called by the UI poll; never reuse devices while old workers live."""
        if self.state == 'blocked' and not any(w.is_alive() for w in self._workers):
            self.state = 'saving'
            threading.Thread(target=self._complete, daemon=True).start()
