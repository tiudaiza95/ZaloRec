import io
import json
import math
import struct
import tempfile
import unittest
import urllib.error
import wave
from pathlib import Path
from unittest.mock import MagicMock, Mock, patch

import customtkinter as ctk

import audio_engine
import main
from desktop_support import protect_secret, unprotect_secret
from library_window import LibraryWindow
from recording_library import (
    atomic_json,
    extract_audio_peaks,
    format_call_minutes_markdown,
    format_call_minutes_word_html,
    parse_time_input,
    probe_audio_duration,
    read_json,
    transcribe_with_gemini,
    verify_gemini_api_key,
)
from recording_names import caller_from_title
from ui_effects import cancel_root_callbacks
from zalo_detector import find_zalo_launcher


class UXAndEngineeringUpgradesTests(unittest.TestCase):
    def setUp(self):
        self.temp_dir = tempfile.TemporaryDirectory()
        self.dir = Path(self.temp_dir.name)

    def tearDown(self):
        self.temp_dir.cleanup()

    def _make_speech_wav(self, name: str, loud_middle: bool = True) -> Path:
        p = self.dir / name
        rate = 16000
        frames = bytearray()
        for i in range(rate * 2):  # 2 seconds
            if loud_middle and rate // 2 <= i < (3 * rate) // 2:
                val = int(18000 * math.sin(2 * math.pi * 440 * i / rate))
            else:
                val = 0
            frames += struct.pack('<h', val)
        with wave.open(str(p), 'wb') as wf:
            wf.setnchannels(1)
            wf.setsampwidth(2)
            wf.setframerate(rate)
            wf.writeframes(bytes(frames))
        return p

    def test_caller_from_title_filters_transient_states_and_timers(self):
        for transient in (
            'Đang kết nối...', 'Đang đổ chuông…', 'Connecting...', 'Ringing...',
            '00:15', '01:02:45', 'Cài đặt', 'Tin nhắn', 'Danh bạ - Zalo',
        ):
            self.assertEqual(caller_from_title(transient, is_call_window=True), '', f'Failed for {transient!r}')

        self.assertEqual(caller_from_title('Nguyễn Văn A - 02:15', is_call_window=True), 'Nguyễn Văn A')
        self.assertEqual(caller_from_title('Cuộc gọi với Trần Thị B (00:42) - Zalo'), 'Trần Thị B')

    def test_find_zalo_launcher_prefers_main_zalo_exe_over_plugins(self):
        cap = self.dir / 'ZaloCap.exe'
        call = self.dir / 'ZaloCall.exe'
        zalo = self.dir / 'Zalo.exe'
        cap.write_bytes(b'MZ')
        call.write_bytes(b'MZ')
        zalo.write_bytes(b'MZ')
        procs = {10: str(cap), 20: str(call), 30: str(zalo)}
        self.assertEqual(find_zalo_launcher(procs), zalo)

    def test_dpapi_secret_protection_roundtrip(self):
        secret = 'AIzaSyD-RealWorldSecretKey_98765'
        protected = protect_secret(secret)
        self.assertTrue(protected.startswith('dpapi:'))
        self.assertNotIn(secret, protected)
        self.assertEqual(unprotect_secret(protected), secret)
        # Legacy plaintext transparent migration
        self.assertEqual(unprotect_secret('legacy_plaintext_key'), 'legacy_plaintext_key')
        self.assertEqual(protect_secret(''), '')
        self.assertEqual(unprotect_secret(''), '')

    def test_parse_time_input_flexible_formats(self):
        self.assertAlmostEqual(parse_time_input('90'), 90.0)
        self.assertAlmostEqual(parse_time_input('45,5'), 45.5)
        self.assertAlmostEqual(parse_time_input('01:30'), 90.0)
        self.assertAlmostEqual(parse_time_input('1:05:30'), 3930.0)
        with self.assertRaises(ValueError):
            parse_time_input('')
        with self.assertRaises(ValueError):
            parse_time_input('-10')
        with self.assertRaises(ValueError):
            parse_time_input('abc')

    def test_real_wav_peaks_and_caller_name_persisted_on_save(self):
        spk = self._make_speech_wav('speaker.wav', loud_middle=True)
        mic = self._make_speech_wav('microphone.wav', loud_middle=False)
        peaks = audio_engine.compute_wav_peaks([spk, mic], bars=72)
        self.assertEqual(len(peaks), 72)
        # Middle of recording is loud (near 1.0), start/end are quiet (0.08 floor)
        self.assertLessEqual(peaks[2], 0.15)
        self.assertGreaterEqual(peaks[36], 0.85)

        # Verify extract_audio_peaks caches into sidecar
        extracted = extract_audio_peaks(spk, bars=72)
        self.assertEqual(len(extracted), 72)
        meta = read_json(spk.with_suffix('.wav.json'))
        self.assertEqual(len(meta.get('peaks', [])), 72)
        self.assertAlmostEqual(probe_audio_duration(spk), 2.0, delta=0.1)

    @unittest.skipUnless(audio_engine.find_ffmpeg(), 'Needs FFmpeg')
    def test_save_tracks_writes_caller_name_and_peaks(self):
        import queue
        temp = self.dir / 'zcc_temp_test'
        temp.mkdir()
        self._make_speech_wav('speaker.wav')
        (self.dir / 'speaker.wav').replace(temp / 'speaker.wav')
        self._make_speech_wav('microphone.wav')
        (self.dir / 'microphone.wav').replace(temp / 'microphone.wav')
        atomic_json(temp / 'session.json', {
            'created': '2026-11-17T10:00:00',
            'caller_name': 'Khách Hàng VIP',
            'session_details': {'devices': {'microphone': 'Mic', 'speaker': 'Spk'}, 'purpose': 'call'},
        })

        session = audio_engine.AudioSession(queue.Queue())
        session._caller_name = 'Khách Hàng VIP'
        session._started = {'speaker': 1.0, 'microphone': 1.0}
        dest = self.dir / 'out.mp3'
        saved = session._save_tracks(temp, dest, 'MP3')
        sidecar = read_json(saved.with_suffix('.mp3.json'))
        self.assertEqual(sidecar.get('caller_name'), 'Khách Hàng VIP')
        self.assertEqual(len(sidecar.get('peaks', [])), 72)

    def test_gemini_both_task_and_429_fallback_and_fastpath_summary(self):
        wav = self._make_speech_wav('meeting.wav')
        atomic_json(wav.with_suffix('.wav.json'), {'caller_name': 'Anh Minh', 'channel_mode': 'split'})

        call_count = {'n': 0}

        def fake_urlopen(req, timeout=90):
            call_count['n'] += 1
            if call_count['n'] == 1:
                # Simulate HTTP 429 rate-limit on first model -> should fall back to next model!
                raise urllib.error.HTTPError(req.full_url, 429, 'Too Many Requests', {}, io.BytesIO(b'quota'))
            resp = MagicMock()
            resp.read.return_value = json.dumps({
                'candidates': [{
                    'content': {
                        'parts': [{
                            'text': (
                                '📌 TÓM TẮT: Chốt đơn 500 triệu\n✅ ACTION ITEMS: Gửi hợp đồng\n'
                                '===TRANSCRIPT===\n'
                                '[00:01] Bạn: Chào anh Minh, hôm nay chúng ta chốt các điều khoản thanh toán hợp đồng 500 triệu nhé.\n'
                                '[00:10] Anh Minh: Nhất trí, bên anh sẽ chuyển khoản đặt cọc ngay trong chiều nay để kịp tiến độ giao hàng.'
                            )
                        }]
                    }
                }]
            }).encode('utf-8')
            resp.__enter__.return_value = resp
            return resp

        with patch('urllib.request.urlopen', side_effect=fake_urlopen):
            summary = transcribe_with_gemini('test_key', wav, model='gemini-2.5-flash', task='both')
            self.assertIn('Chốt đơn 500 triệu', summary)
            self.assertEqual(call_count['n'], 2)

        meta = read_json(wav.with_suffix('.wav.json'))
        self.assertIn('Chốt đơn 500 triệu', meta['summary'])
        self.assertIn('Anh Minh: Nhất trí', meta['transcription'])

        # Fast-path summary: since transcription >= 120 chars already exists, task='summary' should NOT prepare audio!
        with patch('recording_library.prepare_audio_for_gemini', side_effect=AssertionError('Should use text fast-path')), \
             patch('urllib.request.urlopen') as mock_text_call:
            resp2 = MagicMock()
            resp2.read.return_value = json.dumps({
                'candidates': [{'content': {'parts': [{'text': '📌 Tóm tắt nhanh từ văn bản có sẵn'}]}}],
            }).encode('utf-8')
            mock_text_call.return_value.__enter__.return_value = resp2
            res2 = transcribe_with_gemini('test_key', wav, task='summary')
            self.assertIn('Tóm tắt nhanh', res2)

    def test_verify_gemini_api_key(self):
        with patch('urllib.request.urlopen') as mock_url:
            resp = MagicMock()
            resp.read.return_value = json.dumps({
                'models': [{'name': 'models/gemini-2.5-flash'}, {'name': 'models/gemini-2.0-flash'}],
            }).encode('utf-8')
            mock_url.return_value.__enter__.return_value = resp
            msg = verify_gemini_api_key('valid_key')
            self.assertIn('2 model Gemini', msg)

    def test_word_html_and_markdown_minutes_export(self):
        wav = self._make_speech_wav('export_test.wav')
        atomic_json(wav.with_suffix('.wav.json'), {
            'caller_name': 'Công ty <ABC & Co>',
            'started_at': '2026-11-17T09:30:00',
            'duration': 185.0,
            'summary': '📌 Thỏa thuận xong',
            'timestamps': [{'time': 30, 'label': 'Báo giá'}],
            'note': 'Ưu tiên giao sớm',
            'transcription': 'Nội dung hội thoại...',
        })
        doc_html = format_call_minutes_word_html(wav)
        self.assertIn('urn:schemas-microsoft-com:office:word', doc_html)
        self.assertIn('Công ty &lt;ABC &amp; Co&gt;', doc_html)  # Properly HTML-escaped!
        self.assertIn('📌 Thỏa thuận xong', doc_html)

        md = format_call_minutes_markdown(wav)
        self.assertIn('# 📋 Biên Bản Cuộc Gọi Zalo', md)
        self.assertIn('`[00:30]`', md)

    def test_auto_device_label_follows_live_windows_default(self):
        devices = [
            {'name': 'Laptop Speakers', 'index': 1},
            {'name': 'AirPods Pro Stereo', 'index': 7},
        ]
        idx = main.resolve_device(devices, main.AUTO_DEVICE_LABEL, fallback_index=7)
        self.assertEqual(idx, 7)

    def test_library_toggle_favorite_updates_star_immediately(self):
        root = ctk.CTk()
        root.withdraw()
        root.recorder = Mock(state='idle')
        root.reduce_motion = True
        try:
            wav = self._make_speech_wav('star_test.wav')
            lib = LibraryWindow(root, self.dir, Mock())
            lib.withdraw()
            lib.select_path(wav)
            lib.toggle_favorite()
            row_values = lib.tree.item(str(wav), 'values')
            self.assertTrue(row_values[0].startswith('★ '))
            lib.destroy()
        finally:
            cancel_root_callbacks(root)
            root.destroy()


if __name__ == '__main__':
    unittest.main()
