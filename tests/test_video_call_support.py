import csv
import json
import math
import queue
import struct
import sys
import tempfile
import threading
import unittest
import wave
from pathlib import Path
from unittest.mock import MagicMock, Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import audio_engine as audio
import main
from recording_library import (
    atomic_json,
    call_type_label,
    export_recordings_csv,
    filter_records,
    format_call_minutes,
    format_call_minutes_markdown,
    format_call_minutes_word_html,
    read_json,
    session_description,
    transcribe_with_gemini,
)
from recording_names import caller_from_title
from zalo_detector import (
    MEDIA_SESSION_KEY,
    MediaActivity,
    WindowInfo,
    ZaloCallDetector,
    classify_call_type,
    describe_windows,
    is_zalo_process,
    looks_like_call_title,
    zalo_media_activity,
)


def _w(hwnd, title='Zalo', width=640, height=480, process_name='ZaloCall.exe'):
    return WindowInfo(hwnd, 200, title, 'Chrome_WidgetWin_1', width, height, process_name)


def _make_wav(path: Path, duration_sec: float = 1.0, rate: int = 16000, freq: float = 440.0) -> Path:
    frames = bytearray()
    nframes = int(rate * duration_sec)
    for i in range(nframes):
        val = int(12000 * math.sin(2 * math.pi * freq * i / rate))
        frames += struct.pack('<h', val)
    with wave.open(str(path), 'wb') as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(rate)
        wf.writeframes(bytes(frames))
    return path


class VideoCallSupportTests(unittest.TestCase):
    def setUp(self):
        self.temp_dir = tempfile.TemporaryDirectory()
        self.dir = Path(self.temp_dir.name)

    def tearDown(self):
        self.temp_dir.cleanup()

    def test_video_and_group_classification_and_title_parsing(self):
        self.assertTrue(is_zalo_process('ZaviMeet.exe'))
        self.assertEqual(classify_call_type('Gọi video - Nguyễn Văn A', 'Zalo.exe'), 'video')
        self.assertEqual(classify_call_type('Cuộc gọi video nhóm - Team Sales', 'Zalo.exe'), 'group_video')
        self.assertEqual(classify_call_type('Zalo Meeting', 'ZaviMeet.exe'), 'group_video')
        self.assertEqual(classify_call_type('Chia sẻ màn hình - Minh', 'ZaloCall.exe'), 'video')
        self.assertEqual(classify_call_type('Cuộc gọi đến - An', 'ZaloCall.exe'), 'voice')
        # Camera active upgrades voice title to video
        cam_on = MediaActivity(mic_active=True, cam_active=True, mic_apps=('ZaloCall.exe',), cam_apps=('ZaloCall.exe',))
        self.assertEqual(classify_call_type('Cuộc gọi đến - An', 'ZaloCall.exe', media=cam_on), 'video')

        self.assertEqual(caller_from_title('Gọi video nhóm - Team Sales - Zalo'), 'Team Sales')
        self.assertEqual(caller_from_title('Chia sẻ màn hình - Nguyễn Văn A'), 'Nguyễn Văn A')
        self.assertEqual(caller_from_title('Chia sẻ màn hình', is_call_window=True), '')

    def test_screen_share_does_not_kill_active_video_call_while_file_share_stays_excluded(self):
        # Non-call sharing windows must still be excluded
        for excluded in ('Chia sẻ tệp', 'Chia sẻ ảnh', 'Share file', 'Share photo'):
            self.assertFalse(looks_like_call_title(excluded))
        self.assertTrue(looks_like_call_title('Chia sẻ màn hình - Khách hàng A'))
        self.assertTrue(looks_like_call_title('Screen share - Client'))

        mon = ZaloCallDetector()
        mon.update([_w(1, 'Zalo', process_name='Zalo.exe')], True)
        mon.update([_w(1, 'Zalo', process_name='Zalo.exe'), _w(10, 'Gọi video - Khách hàng A')], True)
        sigs, active = mon.update([_w(1, 'Zalo', process_name='Zalo.exe'), _w(10, 'Gọi video - Khách hàng A')], True)
        self.assertEqual(len(sigs), 1)
        self.assertEqual(sigs[0].call_type, 'video')
        self.assertIn(10, active)

        # Mid-call screen share starts: title changes to "Chia sẻ màn hình - Khách hàng A"
        sigs2, active2 = mon.update(
            [_w(1, 'Zalo', process_name='Zalo.exe'), _w(10, 'Chia sẻ màn hình - Khách hàng A')], True
        )
        self.assertEqual(sigs2, [])
        self.assertIn(10, active2)

    def test_pip_mini_window_keeps_active_video_call_alive_without_false_new_toast(self):
        # Brand-new 180x110 toast must NEVER trigger a new call
        mon_new = ZaloCallDetector()
        mon_new.update([_w(1, 'Zalo', process_name='Zalo.exe')], True)
        for _ in range(5):
            sigs, active = mon_new.update([_w(1, 'Zalo', process_name='Zalo.exe'), _w(20, '', 180, 110, 'ZaloCall.exe')], True)
            self.assertFalse(sigs)
            self.assertNotIn(20, active)

        # Already-active video call shrinking to 180x110 PiP must stay active
        mon = ZaloCallDetector()
        mon.update([_w(1, 'Zalo', process_name='Zalo.exe')], True)
        for _ in range(3):
            mon.update([_w(1, 'Zalo', process_name='Zalo.exe'), _w(20, 'Gọi video - Nam', 640, 480, 'ZaloCall.exe')], True)
        self.assertIn(20, mon.active_keys)

        sigs_pip, active_pip = mon.update(
            [_w(1, 'Zalo', process_name='Zalo.exe'), _w(20, '', 180, 110, 'ZaloCall.exe')], True
        )
        self.assertEqual(sigs_pip, [])
        self.assertIn(20, active_pip)

    def test_os_media_activity_fallback_and_mock_isolation(self):
        # Mock safety: empty or non-absolute process paths never query host registry
        self.assertEqual(zalo_media_activity({}), MediaActivity())
        self.assertEqual(zalo_media_activity({10: 'Zalo.exe'}), MediaActivity())

        media = MediaActivity(mic_active=True, cam_active=True, mic_apps=('Zalo.exe',), cam_apps=('Zalo.exe',))
        mon = ZaloCallDetector()
        # Even with no visible call windows, 3 polls of Camera+Mic active triggers Video Call
        for _ in range(2):
            sigs, active = mon.update([], True, media=media)
            self.assertEqual(sigs, [])
        sigs, active = mon.update([], True, media=media)
        self.assertEqual(len(sigs), 1)
        self.assertEqual(sigs[0].key, MEDIA_SESSION_KEY)
        self.assertEqual(sigs[0].call_type, 'video')
        self.assertIn(MEDIA_SESSION_KEY, active)

        # Diagnostic output includes OS media status
        diag = describe_windows([], {10: 'C:\\Zalo\\Zalo.exe'}, media=media)
        self.assertIn('Camera Zalo: Đang hoạt động (Zalo.exe)', diag)

    def test_voice_to_video_mid_call_upgrade_in_poll(self):
        app = Mock()
        app.events = queue.Queue()
        app.recorder.state = 'recording'
        app.recorder.error_if_any.return_value = None
        app.recorder.recording_file = Path('C:/Rec/An.mp3')
        app.close_requested = False
        app.pending_popup = None
        app.library = None
        app.pending_signals = {}
        app.current_call_key = 55
        app.current_caller_name = 'An'
        app.current_call_type = 'voice'
        app.lost_call_since = None
        app.detect_media_activity = True
        app.mini_overlay = Mock()
        app.mini_overlay.winfo_exists.return_value = True

        win_video = _w(55, 'Gọi video - An', 640, 480, 'ZaloCall.exe')
        media = MediaActivity(mic_active=True, cam_active=True, mic_apps=('ZaloCall.exe',), cam_apps=('ZaloCall.exe',))
        app.detector.update.return_value = ([], {55})

        with patch.object(main, 'zalo_processes', return_value={200: 'C:\\Zalo\\ZaloCall.exe'}), \
             patch.object(main, 'windows_for_pids', return_value=[win_video]), \
             patch.object(main, 'zalo_media_activity', return_value=media), \
             patch.object(main.messagebox, 'showerror'):
            main.Companion._poll(app)

        app.stop_recording.assert_not_called()
        self.assertEqual(app.current_call_type, 'video')
        app.recorder.set_call_type.assert_called_once_with('video')
        app.mini_overlay.set_call_type.assert_called_once_with('video')

    def test_open_capture_stream_bluetooth_hfp_mono_fallback(self):
        pa = Mock()
        good_stream = Mock()
        calls = []

        def fake_open(**kwargs):
            calls.append((kwargs['channels'], kwargs['rate']))
            if kwargs['channels'] == 2:
                raise OSError('Invalid number of channels')
            return good_stream

        pa.open.side_effect = fake_open
        dev = {'maxInputChannels': 2, 'defaultSampleRate': 48000}
        stream, ch, rate = audio._open_capture_stream(pa, 3, dev)
        self.assertIs(stream, good_stream)
        self.assertEqual((ch, rate), (1, 48000))
        self.assertEqual(calls, [(2, 48000), (1, 48000)])

    @unittest.skipUnless(audio.find_ffmpeg(), 'Needs FFmpeg')
    def test_capture_track_auto_reconnect_and_multitrack_stitching(self):
        # 1. Simulate mid-call Bluetooth disconnect on capture_track(auto_reconnect=True)
        stop = threading.Event()
        started, faults = {}, []
        lock = threading.Lock()
        target = self.dir / 'speaker.wav'
        status = target.with_suffix('.json')

        stream1 = Mock()
        stream1.get_read_available.side_effect = [512, OSError('Device invalidated')]
        stream1.read.return_value = b'\x10\x00' * 512 * 2

        stream2 = Mock()
        read_calls = {'n': 0}

        def avail2():
            read_calls['n'] += 1
            if read_calls['n'] >= 2:
                stop.set()
            return 512

        stream2.get_read_available.side_effect = avail2
        stream2.read.return_value = b'\x20\x00' * 512

        pa1 = Mock()
        pa1.get_device_info_by_index.return_value = {'maxInputChannels': 2, 'defaultSampleRate': 48000}
        pa1.open.return_value = stream1

        pa2 = Mock()
        pa2.get_default_wasapi_loopback.return_value = {'index': 9}
        pa2.get_device_info_by_index.return_value = {'maxInputChannels': 1, 'defaultSampleRate': 16000}
        pa2.open.return_value = stream2

        backend = Mock()
        backend.paInt16 = 8
        backend.paWASAPI = 13
        backend.PyAudio.side_effect = [pa1, pa2]

        segments = []
        with patch.object(audio, 'pyaudio', backend):
            audio.capture_track('speaker', 1, target, stop, started, faults, lock,
                                status=status, auto_reconnect=True, segments_out=segments)

        self.assertEqual(faults, [])
        self.assertEqual(len(segments), 2)
        seg1_file = self.dir / 'speaker_seg1.wav'
        self.assertTrue(target.is_file())
        self.assertTrue(seg1_file.is_file())

        # 2. Verify real FFmpeg encode_audio stitches empty primary + segment 1 cleanly via AudioSession._save_tracks
        temp_dir = self.dir / 'zcc_temp_reconn'
        temp_dir.mkdir()
        # Empty header-only primary speaker.wav (simulates immediate A2DP->HFP switch at t~0)
        with wave.open(str(temp_dir / 'speaker.wav'), 'wb') as wf:
            wf.setnchannels(2)
            wf.setsampwidth(2)
            wf.setframerate(48000)
            wf.writeframes(b'')
        _make_wav(temp_dir / 'speaker_seg1.wav', duration_sec=1.5, rate=16000)
        _make_wav(temp_dir / 'microphone.wav', duration_sec=2.0, rate=48000)

        atomic_json(temp_dir / 'session.json', {
            'created': '2026-12-13T10:00:00',
            'caller_name': 'Chị Lan',
            'call_type': 'video',
            'session_details': {'devices': {'microphone': 'Mic', 'speaker': 'AirPods'}, 'purpose': 'call'},
        })

        session = audio.AudioSession(queue.Queue())
        session._call_type = 'video'
        session._caller_name = 'Chị Lan'
        session._started = {'speaker': 10.0, 'microphone': 10.0}
        session._segments = {
            'speaker': [{'file': 'speaker.wav', 'started': 10.0}, {'file': 'speaker_seg1.wav', 'started': 10.4}],
            'microphone': [{'file': 'microphone.wav', 'started': 10.0}],
        }
        dest = self.dir / 'video_reconn.mp3'
        saved = session._save_tracks(temp_dir, dest, 'MP3')
        self.assertTrue(saved.is_file())
        self.assertGreater(saved.stat().st_size, 1000)
        meta = read_json(saved.with_suffix('.mp3.json'))
        self.assertEqual(meta.get('call_type'), 'video')
        self.assertTrue(meta.get('reconnected'))
        self.assertEqual(set(meta.get('sources', [])), {'speaker', 'microphone'})

    def test_video_call_library_filter_export_and_gemini_prompt(self):
        records = [
            {'name': 'A.mp3', 'timestamp': '2026-12-13T10:00:00', 'duration': 60, 'size': 1000,
             'status': 'Đủ hai nguồn', 'metadata': {'call_type': 'video', 'note': 'Hợp đồng', 'favorite': True}},
            {'name': 'B.mp3', 'timestamp': '2026-12-13T11:00:00', 'duration': 45, 'size': 900,
             'status': 'Đủ hai nguồn', 'metadata': {'call_type': 'group_video', 'note': 'Sprint'}},
            {'name': 'C.mp3', 'timestamp': '2026-12-13T12:00:00', 'duration': 30, 'size': 800,
             'status': 'Đủ hai nguồn', 'metadata': {'call_type': 'voice', 'note': 'Gọi nhanh'}},
        ]
        self.assertEqual(len(filter_records(records, call_type='📹 Video')), 2)
        self.assertEqual(len(filter_records(records, call_type='📞 Thoại')), 1)
        self.assertEqual(call_type_label('group_video'), '👥 Họp Video nhóm')

        csv_out = self.dir / 'calls.csv'
        export_recordings_csv(records, csv_out)
        with csv_out.open(encoding='utf-8-sig', newline='') as f:
            rows = list(csv.reader(f))
        self.assertEqual(rows[0][6], 'Ghi chú')
        self.assertEqual(rows[0][7], 'Loại cuộc gọi')
        self.assertEqual(rows[1][7], '📹 Cuộc gọi Video')
        self.assertEqual(rows[2][7], '👥 Họp Video nhóm')

        wav = _make_wav(self.dir / 'group_meeting.wav', duration_sec=1.0)
        atomic_json(wav.with_suffix('.wav.json'), {
            'caller_name': 'Team Dev',
            'call_type': 'group_video',
            'reconnected': True,
            'started_at': '2026-12-13T14:00:00',
            'duration': 125.0,
        })
        desc = session_description(wav)
        self.assertIn('👥 Họp Video nhóm', desc)
        self.assertIn('Tự nối lại thiết bị: Có', desc)
        self.assertIn('👥 Họp Video nhóm', format_call_minutes(wav))
        self.assertIn('👥 Họp Video nhóm', format_call_minutes_markdown(wav))
        self.assertIn('👥 Họp Video nhóm', format_call_minutes_word_html(wav))

        with patch('urllib.request.urlopen') as mock_url:
            resp = MagicMock()
            resp.read.return_value = json.dumps({
                'candidates': [{'content': {'parts': [{'text': 'Biên bản họp nhóm'}]}}],
            }).encode('utf-8')
            mock_url.return_value.__enter__.return_value = resp
            transcribe_with_gemini('test_key', wav, task='transcribe')
            sent_payload = json.loads(mock_url.call_args[0][0].data.decode('utf-8'))
            sent_prompt = sent_payload['contents'][0]['parts'][0]['text']
            self.assertIn('cuộc họp Video nhóm trên Zalo', sent_prompt)


if __name__ == '__main__':
    unittest.main()
