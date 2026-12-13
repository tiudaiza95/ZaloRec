from pathlib import Path
import os
import queue
import subprocess
import threading
import time
import tkinter as tk
from tkinter import ttk, messagebox, filedialog
import customtkinter as ctk

from audio_player import AudioPlayer
from ui_effects import fade_in, ManagedToplevel
from recording_library import (
    delete_recording, list_recordings, recovery_candidates, rename_recording, matches_date,
    session_description, filter_records, read_json, atomic_json,
    update_record_metadata, filter_date_range, export_recordings_csv,
    add_timestamp_mark, remove_timestamp_mark, transcribe_with_gemini,
    trim_audio, format_call_minutes, format_call_minutes_markdown,
    format_call_minutes_word_html, parse_time_input, probe_audio_duration,
    extract_audio_peaks,
)
from desktop_support import play_audio_cue
from audio_engine import track_duration


def _fmt_mmss(seconds: float) -> str:
    sec = max(0, int(round(float(seconds or 0.0))))
    if sec >= 3600:
        return f'{sec // 3600:d}:{(sec % 3600) // 60:02d}:{sec % 60:02d}'
    return f'{sec // 60:02d}:{sec % 60:02d}'


def _same_path(a, b) -> bool:
    if not a or not b:
        return False
    if a == b:
        return True
    if isinstance(a, Path) and isinstance(b, Path):
        try:
            return a.resolve() == b.resolve()
        except OSError:
            return str(a) == str(b)
    return False


class WaveformCanvas(tk.Canvas):
    def __init__(self, parent, on_seek=None, **kwargs):
        super().__init__(parent, highlightthickness=0, cursor='hand2', **kwargs)
        self.on_seek = on_seek
        self.peaks = []
        self.progress = 0.0
        self.marks = []
        self.mark_labels = []
        self.duration_sec = 0.0
        self._hover_x = None
        self.bind('<Configure>', lambda _: self.redraw())
        self.bind('<Button-1>', self._on_click)
        self.bind('<B1-Motion>', self._on_click)
        self.bind('<Motion>', self._on_motion)
        self.bind('<Leave>', self._on_leave)

    def set_audio(self, duration_sec, marks=None, peaks=None, mark_labels=None):
        self.duration_sec = max(0.0, float(duration_sec or 0.0))
        if isinstance(peaks, list) and len(peaks) >= 16:
            self.peaks = [max(0.06, min(1.0, float(x))) for x in peaks[:72]]
            if len(self.peaks) < 72:
                self.peaks.extend([0.1] * (72 - len(self.peaks)))
        else:
            import random
            seed = int(float(duration_sec or 1.0) * 10)
            rng = random.Random(seed)
            self.peaks = [0.2 + 0.75 * rng.random() for _ in range(72)]
        self.marks = list(marks or [])
        self.mark_labels = list(mark_labels or [])
        self.redraw()

    def set_progress(self, progress):
        self.progress = max(0.0, min(1.0, float(progress)))
        self.redraw()

    def _on_motion(self, event):
        self._hover_x = event.x
        self.redraw()

    def _on_leave(self, _event):
        if self._hover_x is not None:
            self._hover_x = None
            self.redraw()

    def _on_click(self, event):
        width = self.winfo_width()
        if width > 0 and self.on_seek:
            frac = max(0.0, min(1.0, event.x / width))
            self.on_seek(frac)

    def redraw(self):
        self.delete('all')
        w = self.winfo_width()
        h = self.winfo_height()
        if w <= 1 or h <= 1:
            return
        dark = ctk.get_appearance_mode() == 'Dark'
        bg_color = '#111114' if dark else '#F2F2F7'
        if getattr(self, '_current_bg', None) != bg_color:
            self.configure(bg=bg_color)
            self._current_bg = bg_color
        bar_count = len(self.peaks) if self.peaks else 72
        gap = 2
        bar_w = max(2, (w - (bar_count - 1) * gap) / bar_count)
        current_idx = int(self.progress * bar_count)
        for i in range(bar_count):
            val = self.peaks[i] if self.peaks else 0.4
            bar_h = max(3, val * (h - 6))
            x0 = i * (bar_w + gap)
            x1 = x0 + bar_w
            y0 = (h - bar_h) / 2
            y1 = y0 + bar_h
            color = '#007AFF' if i <= current_idx else ('#38383A' if dark else '#D1D1D6')
            self.create_rectangle(x0, y0, x1, y1, fill=color, outline='')
        for m in self.marks:
            if 0.0 <= m <= 1.0:
                mx = m * w
                self.create_polygon(mx - 4, 0, mx + 4, 0, mx, 6, fill='#FF9500', outline='')
                self.create_line(mx, 6, mx, h, fill='#FF9500', width=1, dash=(2, 2))
        if self._hover_x is not None and 0 <= self._hover_x <= w and self.duration_sec > 0:
            hx = self._hover_x
            frac = max(0.0, min(1.0, hx / w))
            hover_text = _fmt_mmss(frac * self.duration_sec)
            for idx, m in enumerate(self.marks):
                if abs(m * w - hx) <= 8 and idx < len(self.mark_labels) and self.mark_labels[idx]:
                    hover_text = f'🚩 {hover_text} · {self.mark_labels[idx][:24]}'
                    break
            self.create_line(hx, 0, hx, h, fill='#0A84FF' if dark else '#0066CC', width=1)
            tx = min(max(36, hx), max(36, w - 70))
            badge_bg = '#2C2C2E' if dark else '#1C1C1E'
            item = self.create_text(tx, 9, text=hover_text, fill='#FFFFFF', font=('Segoe UI', 8, 'bold'))
            bbox = self.bbox(item)
            if bbox:
                bg_rect = self.create_rectangle(bbox[0] - 4, bbox[1] - 1, bbox[2] + 4, bbox[3] + 1,
                                                fill=badge_bg, outline='')
                self.tag_lower(bg_rect, item)


class TrimDialog(ManagedToplevel):
    def __init__(self, parent, path, current_pos_sec, duration_sec, on_success):
        super().__init__(parent)
        self.title('Cắt gọt bản ghi âm')
        self.geometry('520x400')
        self.resizable(False, False)
        self.transient(parent)
        self.path = Path(path)
        self.duration = float(duration_sec or 0.0)
        if self.duration <= 0:
            self.duration = probe_audio_duration(self.path)
        self.on_success = on_success
        self._busy = False

        body = ctk.CTkFrame(self, corner_radius=16)
        body.pack(fill='both', expand=True, padx=16, pady=16)

        ctk.CTkLabel(body, text='✂ Cắt gọt âm thanh', font=('Segoe UI', 16, 'bold')).pack(pady=(12, 4))
        ctk.CTkLabel(body, text=self.path.name, font=('Segoe UI', 12), text_color='#8E8E93', wraplength=460).pack(pady=(0, 8))

        dur_text = _fmt_mmss(self.duration)
        ctk.CTkLabel(
            body,
            text=f'Tổng thời lượng: {dur_text} ({self.duration:.1f} giây)\nCó thể nhập dạng Phút:Giây (vd 01:30) hoặc số giây (vd 90)',
            font=('Segoe UI', 11),
        ).pack(pady=(0, 10))

        row1 = ctk.CTkFrame(body, fg_color='transparent')
        row1.pack(fill='x', padx=20, pady=4)
        ctk.CTkLabel(row1, text='Bắt đầu:', width=95, anchor='w').pack(side='left')
        self.start_entry = ctk.CTkEntry(row1, width=135, placeholder_text='00:00 hoặc 0.0')
        self.start_entry.insert(0, '00:00')
        self.start_entry.pack(side='left', padx=4)
        ctk.CTkButton(row1, text='Lấy vị trí đang nghe', width=145, height=28,
                      command=lambda: self._set_field(self.start_entry, self._get_current_pos(current_pos_sec))).pack(side='left', padx=6)

        row2 = ctk.CTkFrame(body, fg_color='transparent')
        row2.pack(fill='x', padx=20, pady=4)
        ctk.CTkLabel(row2, text='Kết thúc:', width=95, anchor='w').pack(side='left')
        self.end_entry = ctk.CTkEntry(row2, width=135, placeholder_text=dur_text)
        self.end_entry.insert(0, dur_text if self.duration >= 1 else f'{self.duration:.1f}')
        self.end_entry.pack(side='left', padx=4)
        ctk.CTkButton(row2, text='Lấy vị trí đang nghe', width=145, height=28,
                      command=lambda: self._set_field(self.end_entry, self._get_current_pos(current_pos_sec))).pack(side='left', padx=6)

        self.status_lbl = ctk.CTkLabel(body, text='', font=('Segoe UI', 11), text_color='#FF9500', wraplength=460)
        self.status_lbl.pack(pady=8)

        btn_row = ctk.CTkFrame(body, fg_color='transparent')
        btn_row.pack(pady=(4, 12))
        ctk.CTkButton(btn_row, text='Hủy', width=100, command=self.destroy, fg_color='#48484A').pack(side='left', padx=6)
        self.cut_btn = ctk.CTkButton(btn_row, text='Cắt & Lưu file mới', width=170, command=self._do_trim, fg_color='#007AFF')
        self.cut_btn.pack(side='left', padx=6)

    def _get_current_pos(self, fallback):
        try:
            if hasattr(self.master, 'player') and _same_path(self.master.player.path, self.path):
                _, pos_ms = self.master.player.status()
                return pos_ms / 1000.0
        except Exception:
            pass
        return fallback

    def _set_field(self, entry, val):
        sec = max(0.0, float(val or 0.0))
        entry.delete(0, 'end')
        if sec == int(sec):
            entry.insert(0, _fmt_mmss(sec))
        else:
            entry.insert(0, f'{sec:.1f}')

    def _do_trim(self):
        if self._busy:
            return
        try:
            s = parse_time_input(self.start_entry.get())
            e = parse_time_input(self.end_entry.get())
            if s >= e:
                self.status_lbl.configure(text='Mốc bắt đầu phải nhỏ hơn mốc kết thúc!')
                return
            if self.duration > 0 and s >= self.duration:
                self.status_lbl.configure(text=f'Mốc bắt đầu vượt quá thời lượng bản ghi ({_fmt_mmss(self.duration)})!')
                return
            if self.duration > 0 and e > self.duration + 0.5:
                e = self.duration
            self._busy = True
            self.cut_btn.configure(state='disabled')
            self.status_lbl.configure(text='Đang cắt âm thanh... Vui lòng đợi.')
            self.update_idletasks()
            result_q = queue.Queue()

            def run_trim():
                try:
                    out = trim_audio(self.path, s, e)
                    result_q.put(('ok', out))
                except Exception as ex:
                    result_q.put(('err', str(ex)))

            def poll_trim():
                if not self.winfo_exists():
                    return
                try:
                    status, payload = result_q.get_nowait()
                except queue.Empty:
                    self.after(80, poll_trim)
                    return
                if status == 'ok':
                    self._on_trim_success(payload)
                else:
                    self._busy = False
                    self.cut_btn.configure(state='normal')
                    self.status_lbl.configure(text='Lỗi: ' + payload)

            threading.Thread(target=run_trim, daemon=True).start()
            self.after(80, poll_trim)
        except Exception as ex:
            self.status_lbl.configure(text=str(ex))

    def _on_trim_success(self, out):
        self.status_lbl.configure(text='✓ Đã cắt thành công!', text_color='#30D158')
        if self.on_success:
            self.on_success(out)
        self.after(450, self.destroy)


class LibraryWindow(ManagedToplevel):
    def __init__(self, parent, folder, on_recover):
        super().__init__(parent)
        self.transient(parent)
        self.owner = parent
        self.player = AudioPlayer()
        self._tick_id = None
        self._search_job = None
        self._dragging_seek = False
        self._cached_records = []
        self._ai_busy = False
        self._ai_timer_job = None
        self._peaks_loading = set()
        self._ui_queue = queue.Queue()
        self._column_sort_asc = False
        self.protocol('WM_DELETE_WINDOW', self.destroy)
        self.title('ZaloRec - Thư viện bản ghi cuộc gọi')
        self.configure(fg_color=('#F2F2F7', '#111114'))
        self.geometry('1100x800')
        self.minsize(900, 680)
        self.folder = Path(folder)
        self.on_recover = on_recover
        preferences = read_json(self.folder / '.library-preferences.json')
        try:
            self.player.set_volume(float(preferences.get('volume', 80)))
        except (ValueError, TypeError, OverflowError):
            self.player.set_volume(80)

        header = ctk.CTkFrame(self, fg_color='transparent')
        header.pack(fill='x', padx=22, pady=(16, 0))
        ctk.CTkLabel(header, text='Thư viện cuộc gọi', font=('Segoe UI', 24, 'bold')).pack(side='left')
        self.overview = ctk.CTkLabel(header, text='', font=('Segoe UI', 12), text_color=('#636366', '#AEAEB2'))
        ctk.CTkButton(header, text='📂 Mở thư mục', width=120, height=32, command=self.open_folder).pack(side='right', padx=(12, 0))
        self.overview.pack(side='right')

        self.search = ctk.CTkEntry(
            self,
            placeholder_text='🔍 Tìm theo tên, người gọi, ghi chú hoặc nội dung cuộc trò chuyện (không cần gõ dấu)…  [Ctrl+F]',
            height=38, corner_radius=12, fg_color=('#FFFFFF', '#1C1C1E'),
            border_color=('#E5E5EA', '#38383A'), text_color=('#1C1C1E', '#F5F5F7'),
        )
        self.search.pack(fill='x', padx=18, pady=(12, 6))
        self.search.bind('<KeyRelease>', self._schedule_search)
        self.bind('<Control-f>', lambda _: self.search.focus_set())
        self.bind('<F5>', lambda _: self.refresh(True))
        self.bind('<Control-e>', lambda _: self.export_minutes_selected())
        self.bind('<Control-d>', lambda _: self.show_details())

        top_filters = ctk.CTkFrame(self, fg_color='transparent')
        top_filters.pack(fill='x', padx=18, pady=(0, 6))
        self.date_filter = ctk.CTkSegmentedButton(
            top_filters, values=['Tất cả ngày', 'Hôm nay', '7 ngày qua', '30 ngày qua'],
            command=lambda _: self.refresh(False), height=32,
        )
        self.date_filter.set('Tất cả ngày')
        self.date_filter.pack(side='left', fill='x', expand=True, padx=(0, 8))

        self.call_type_filter = ctk.CTkSegmentedButton(
            top_filters, values=['Tất cả', '📹 Video', '📞 Thoại'],
            command=lambda _: self.refresh(False), height=32,
        )
        self.call_type_filter.set('Tất cả')
        self.call_type_filter.pack(side='right')

        filters = ctk.CTkFrame(self, fg_color='transparent')
        filters.pack(fill='x', padx=20, pady=(0, 2))
        self.favorite_filter = ctk.CTkSwitch(filters, text='Chỉ bản quan trọng (★)', command=lambda: self.refresh(False))
        self.favorite_filter.pack(side='left')
        self.range_start = ctk.CTkEntry(filters, placeholder_text='Từ DD/MM/YYYY', width=130, height=30)
        self.range_start.pack(side='left', padx=(18, 4))
        self.range_end = ctk.CTkEntry(filters, placeholder_text='Đến DD/MM/YYYY', width=130, height=30)
        self.range_end.pack(side='left', padx=4)
        ctk.CTkButton(filters, text='Lọc ngày', width=76, height=30, command=lambda: self.refresh(False)).pack(side='left', padx=4)
        ctk.CTkButton(filters, text='Xóa lọc', width=70, height=30, fg_color=('#E5E5EA', '#38383A'),
                      text_color=('#1C1C1E', '#F5F5F7'), hover_color=('#D1D1D6', '#48484A'),
                      command=self.clear_date_range).pack(side='left', padx=2)

        ctk.CTkButton(filters, text='📊 Xuất CSV', width=96, height=30, command=self.export_csv).pack(side='right', padx=(8, 0))
        self.sort_menu = ctk.CTkOptionMenu(
            filters, values=['Mới nhất', 'Cũ nhất', 'Tên A–Z', 'Dài nhất'],
            command=lambda _: self.refresh(False), width=135, height=30,
        )
        self.sort_menu.pack(side='right')

        self.tabs = ctk.CTkTabview(self, fg_color=('#FFFFFF', '#1C1C1E'), corner_radius=16)
        self.tabs.pack(fill='both', expand=True, padx=18, pady=(4, 6))
        saved = self.tabs.add('Bản ghi')
        recovery = self.tabs.add('Khôi phục')

        self.apply_tree_theme()
        self.tree = ttk.Treeview(
            saved, height=6, columns=('name', 'date', 'duration', 'status'),
            style='Recordings.Treeview', show='headings', selectmode='browse',
        )
        for key, label, width in [
            ('name', 'Tên bản ghi (nháy đúp để nghe · chuột phải mở menu)', 430),
            ('date', 'Ngày ghi', 140),
            ('duration', 'Thời lượng', 90),
            ('status', 'Nguồn thu', 130),
        ]:
            self.tree.heading(key, text=label, command=lambda c=key: self._sort_by_column(c))
            self.tree.column(key, width=width)

        saved.grid_rowconfigure(0, weight=1)
        saved.grid_columnconfigure(0, weight=1)
        self.tree.grid(row=0, column=0, sticky='nsew')
        scrollbar = ttk.Scrollbar(saved, orient='vertical', command=self.tree.yview)
        scrollbar.grid(row=0, column=1, sticky='ns')
        self.tree.configure(yscrollcommand=scrollbar.set)
        self.tree.bind('<ButtonRelease-1>', self._select_recording)
        self.tree.bind('<Double-1>', self._on_double_click)
        self.tree.bind('<Button-3>', self._show_context_menu)
        self.tree.bind('<KeyRelease-Up>', self._select_recording)
        self.tree.bind('<KeyRelease-Down>', self._select_recording)
        self.tree.bind('<Delete>', lambda _: self.delete_selected())
        self.tree.bind('<Return>', lambda _: self.play())
        self.tree.bind('<space>', lambda _: self._key_action(self.play))
        self.tree.bind('<Left>', lambda _: self._key_action(lambda: self._skip(-10)))
        self.tree.bind('<Right>', lambda _: self._key_action(lambda: self._skip(10)))

        player = ctk.CTkFrame(saved, fg_color=('#F2F2F7', '#111114'), corner_radius=12)
        player.grid(row=1, column=0, columnspan=2, sticky='ew', pady=(8, 0))
        player.grid_columnconfigure(1, weight=1)

        self.play_hint = ctk.CTkLabel(player, text='Chọn một bản ghi (hoặc nháy đúp chuột) để nghe ngay', anchor='w')
        self.play_hint.configure(wraplength=860, font=('Segoe UI', 12, 'bold'), text_color=('#1C1C1E', '#F5F5F7'))
        self.play_hint.grid(row=0, column=0, columnspan=3, sticky='ew', padx=14, pady=(8, 4))

        self.play_button = ctk.CTkButton(player, text='▶ Phát', width=98, height=36, corner_radius=10, command=self.play)
        self.play_button.grid(row=1, column=0, padx=(10, 6), pady=4)

        slider_frame = ctk.CTkFrame(player, fg_color='transparent')
        slider_frame.grid(row=1, column=1, sticky='ew', padx=6, pady=2)
        slider_frame.grid_columnconfigure(0, weight=1)

        self.waveform = WaveformCanvas(slider_frame, height=28, on_seek=self._seek_from_waveform)
        self.waveform.pack(fill='x', pady=(0, 2))

        self.seek_bar = ctk.CTkSlider(slider_frame, from_=0, to=1, height=14, command=self._seek)
        self.seek_bar.bind('<ButtonPress-1>', lambda _: setattr(self, '_dragging_seek', True), add=True)
        self.seek_bar.bind('<ButtonRelease-1>', lambda _: setattr(self, '_dragging_seek', False), add=True)
        self.seek_bar.set(0)
        self.seek_bar.pack(fill='x', pady=(2, 0))

        self.play_time = ctk.CTkLabel(player, text='00:00 / 00:00', width=115, font=('Segoe UI', 12))
        self.play_time.grid(row=1, column=2, padx=(6, 12), pady=4)

        transport = ctk.CTkFrame(player, fg_color='transparent')
        transport.grid(row=2, column=0, columnspan=3, sticky='ew', padx=8, pady=(0, 8))
        for title, seconds in [('⏪ −10 giây', -10), ('+10 giây ⏩', 10)]:
            ctk.CTkButton(transport, text=title, width=92, height=28,
                          command=lambda n=seconds: self._skip(n)).pack(side='left', padx=3)
        self.volume_label = ctk.CTkLabel(transport, text=f'Âm lượng {self.player.volume}%', width=105)
        self.volume_label.pack(side='left', padx=(10, 2))
        self.volume_slider = ctk.CTkSlider(transport, from_=0, to=100, width=130, command=self._volume)
        self.volume_slider.set(self.player.volume)
        self.volume_slider.pack(side='left', padx=2)

        ctk.CTkLabel(transport, text='Tốc độ:', width=48).pack(side='left', padx=(12, 2))
        self.speed_menu = ctk.CTkSegmentedButton(
            transport, values=['0.75x', '1.0x', '1.25x', '1.5x', '2.0x'],
            command=self._change_speed, height=28,
        )
        self.speed_menu.set('1.0x')
        self.speed_menu.pack(side='left', padx=2)

        # Two clean, non-clipping toolbar rows with semantic button styling
        actions_wrap = ctk.CTkFrame(saved, fg_color='transparent')
        actions_wrap.grid(row=2, column=0, columnspan=2, sticky='ew', pady=(8, 4))

        row_manage = ctk.CTkFrame(actions_wrap, fg_color='transparent')
        row_manage.pack(fill='x', pady=(0, 5))
        manage_items = [
            ('⏹ Dừng nghe', self.stop_playback, False),
            ('📝 Chi tiết & Ghi chú', self.show_details, False),
            ('★ Quan trọng', self.toggle_favorite, False),
            ('🚩 + Đánh dấu mốc', self.add_bookmark, False),
            ('✂ Cắt đoạn', self.open_trim_dialog, False),
            ('✏ Đổi tên', self.rename, False),
            ('📂 Hiện tệp', self.reveal_selected_in_explorer, False),
            ('🗑 Xóa', self.delete_selected, True),
        ]
        for lbl, cmd, is_danger in manage_items:
            fg = ('#FFF0EF', '#3A2023') if is_danger else ('#E8F2FF', '#172C46')
            hov = ('#FFE1DE', '#542A30') if is_danger else ('#D7E8FC', '#203C5C')
            tc = ('#D93025', '#FF6961') if is_danger else ('#0066CC', '#64ADFF')
            ctk.CTkButton(
                row_manage, text=lbl, height=34, corner_radius=10,
                fg_color=fg, hover_color=hov, text_color=tc,
                font=('Segoe UI', 12, 'bold'), command=cmd,
            ).pack(side='left', padx=3)

        row_ai = ctk.CTkFrame(actions_wrap, fg_color='transparent')
        row_ai.pack(fill='x')
        self.ai_both_btn = ctk.CTkButton(
            row_ai, text='✨ AI Toàn diện (Bóc băng + Tóm tắt)', height=34, corner_radius=10,
            fg_color=('#007AFF', '#0A84FF'), hover_color='#0064D4', text_color='#FFFFFF',
            font=('Segoe UI', 12, 'bold'), command=self.ai_full_analysis,
        )
        self.ai_both_btn.pack(side='left', padx=3)

        self.ai_transcribe_btn = ctk.CTkButton(
            row_ai, text='🎙 Bóc băng AI', height=34, corner_radius=10,
            fg_color=('#E8F2FF', '#172C46'), hover_color=('#D7E8FC', '#203C5C'),
            text_color=('#0066CC', '#64ADFF'), font=('Segoe UI', 12, 'bold'),
            command=self.ai_transcribe,
        )
        self.ai_transcribe_btn.pack(side='left', padx=3)

        self.ai_summary_btn = ctk.CTkButton(
            row_ai, text='📌 Tóm tắt AI', height=34, corner_radius=10,
            fg_color=('#E8F2FF', '#172C46'), hover_color=('#D7E8FC', '#203C5C'),
            text_color=('#0066CC', '#64ADFF'), font=('Segoe UI', 12, 'bold'),
            command=self.ai_summary,
        )
        self.ai_summary_btn.pack(side='left', padx=3)

        ctk.CTkButton(
            row_ai, text='📄 Xuất biên bản (.doc / .txt)', height=34, corner_radius=10,
            fg_color=('#E8F8EE', '#163322'), hover_color=('#D1F0DC', '#1E472F'),
            text_color=('#1E7E34', '#30D158'), font=('Segoe UI', 12, 'bold'),
            command=self.export_minutes_selected,
        ).pack(side='left', padx=3)

        ctk.CTkButton(
            row_ai, text='🔄 Làm mới', width=92, height=34, corner_radius=10,
            fg_color=('#E5E5EA', '#2C2C2E'), hover_color=('#D1D1D6', '#3A3A3C'),
            text_color=('#1C1C1E', '#F5F5F7'), font=('Segoe UI', 12),
            command=lambda: self.refresh(True),
        ).pack(side='right', padx=3)

        self.recovery_tree = ttk.Treeview(
            recovery, columns=('name',), style='Recordings.Treeview',
            show='headings', selectmode='browse',
        )
        self.recovery_tree.heading('name', text='Phiên chưa lưu — WAV gốc được giữ lại an toàn sau khi khôi phục')
        recovery.grid_rowconfigure(0, weight=1)
        recovery.grid_columnconfigure(0, weight=1)
        self.recovery_tree.grid(row=0, column=0, sticky='nsew')
        ctk.CTkButton(recovery, text='Khôi phục phiên đã chọn', command=self.recover).grid(row=1, column=0, pady=10)

        self.summary = ctk.CTkLabel(self, text='', font=('Segoe UI', 11), text_color=('#636366', '#AEAEB2'))
        self.summary.pack(pady=(0, 8))
        self.records = []
        self.refresh()
        self.after(100, self.lift)
        self._tick()
        fade_in(self, getattr(parent, 'reduce_motion', False) is not True)

    def _on_double_click(self, event):
        region = self.tree.identify_region(event.x, event.y)
        if region == 'cell':
            self.play()

    def _show_context_menu(self, event):
        row_id = self.tree.identify_row(event.y)
        if not row_id:
            return
        self.tree.selection_set(row_id)
        self._select_recording()
        dark = ctk.get_appearance_mode() == 'Dark'
        menu = tk.Menu(
            self, tearoff=0,
            bg='#2C2C2E' if dark else '#FFFFFF',
            fg='#F5F5F7' if dark else '#1C1C1E',
            activebackground='#007AFF', activeforeground='#FFFFFF',
            font=('Segoe UI', 10),
        )
        menu.add_command(label='▶  Phát / Tạm dừng', command=self.play)
        menu.add_command(label='📝  Xem chi tiết & Ghi chú', command=self.show_details)
        menu.add_separator()
        menu.add_command(label='✨  AI Toàn diện (Bóc băng + Tóm tắt)', command=self.ai_full_analysis)
        menu.add_command(label='🎙  Bóc băng AI (Transcript)', command=self.ai_transcribe)
        menu.add_command(label='📌  Tóm tắt & Việc cần làm AI', command=self.ai_summary)
        menu.add_command(label='📄  Xuất biên bản (.doc / .md / .txt)', command=self.export_minutes_selected)
        menu.add_separator()
        menu.add_command(label='★  Đánh dấu / Bỏ quan trọng', command=self.toggle_favorite)
        menu.add_command(label='🚩  Thêm mốc thời gian tại vị trí nghe', command=self.add_bookmark)
        menu.add_command(label='✂  Cắt đoạn âm thanh', command=self.open_trim_dialog)
        menu.add_command(label='✏  Đổi tên bản ghi', command=self.rename)
        menu.add_command(label='📂  Hiện tệp trong Windows Explorer', command=self.reveal_selected_in_explorer)
        menu.add_separator()
        menu.add_command(label='🗑  Xóa bản ghi…', command=self.delete_selected)
        try:
            menu.tk_popup(event.x_root, event.y_root)
        finally:
            menu.grab_release()

    def _sort_by_column(self, col):
        mapping = {
            'name': 'Tên A–Z',
            'duration': 'Dài nhất',
            'date': 'Cũ nhất' if self.sort_menu.get() == 'Mới nhất' else 'Mới nhất',
            'status': 'Mới nhất',
        }
        chosen = mapping.get(col, 'Mới nhất')
        self.sort_menu.set(chosen)
        self.refresh(False)

    def reveal_selected_in_explorer(self):
        path = self.selected()
        if not path:
            messagebox.showinfo('Hiện tệp', 'Hãy chọn một bản ghi trước.', parent=self)
            return
        try:
            if path.exists():
                subprocess.Popen(['explorer', f'/select,{path.resolve()}'])
            else:
                self.open_folder()
        except Exception as ex:
            messagebox.showerror('Không mở được vị trí tệp', str(ex), parent=self)

    def _change_speed(self, value):
        try:
            factor = float(value.replace('x', ''))
            self.player.set_speed(factor)
        except Exception:
            pass

    def _seek_from_waveform(self, frac):
        if self.player.path and self.player.length > 0:
            target_ms = int(frac * self.player.length)
            self.player.seek(target_ms)
            self.seek_bar.set(target_ms)
            self.waveform.set_progress(frac)

    def open_trim_dialog(self):
        path = self.selected()
        if not path:
            messagebox.showinfo('Cắt đoạn âm thanh', 'Hãy chọn một bản ghi trước.', parent=self)
            return
        pos_ms = self.player.status()[1] if _same_path(self.player.path, path) else 0
        dur = (self.player.length / 1000.0
               if (_same_path(self.player.path, path) and self.player.length > 0)
               else probe_audio_duration(path))
        TrimDialog(self, path, pos_ms / 1000.0, dur, on_success=lambda out: (self.refresh(), self.select_path(out)))

    def _ensure_gemini_key(self, title='Nhập Gemini API Key') -> str:
        key = (getattr(self.owner, 'gemini_api_key', '')
               or getattr(self.owner, 'settings', {}).get('gemini_api_key', '')).strip()
        if key:
            return key
        key_dialog = ctk.CTkInputDialog(
            text='Nhập Google Gemini API Key của bạn (lấy miễn phí tại aistudio.google.com):',
            title=title,
        )
        input_key = key_dialog.get_input()
        if not input_key or not input_key.strip():
            return ''
        key = input_key.strip()
        if self.owner:
            self.owner.gemini_api_key = key
            if hasattr(self.owner, 'gemini_key_entry'):
                try:
                    self.owner.gemini_key_entry.delete(0, 'end')
                    self.owner.gemini_key_entry.insert(0, key)
                except Exception:
                    pass
            if hasattr(self.owner, 'persist'):
                self.owner.persist()
        return key

    def _set_ai_buttons_state(self, state: str):
        for btn in (self.ai_both_btn, self.ai_transcribe_btn, self.ai_summary_btn):
            try:
                btn.configure(state=state)
            except Exception:
                pass

    def _run_ai_task(self, task: str, label_prefix: str, error_title: str):
        if self._ai_busy:
            messagebox.showinfo('AI đang xử lý', 'Đang xử lý yêu cầu AI hiện tại, vui lòng đợi hoàn tất.', parent=self)
            return
        path = self.selected()
        if not path:
            messagebox.showinfo(error_title, 'Hãy chọn một bản ghi trước.', parent=self)
            return
        key = self._ensure_gemini_key(title=error_title)
        if not key:
            return
        self._ai_busy = True
        self._set_ai_buttons_state('disabled')
        started_t = time.monotonic()

        def _tick_ai_status():
            if not self._ai_busy or not self.winfo_exists():
                return
            elapsed_s = int(time.monotonic() - started_t)
            self.play_hint.configure(text=f'✨ {label_prefix} "{path.name}"... ({elapsed_s} giây)')
            self._ai_timer_job = self.after(1000, _tick_ai_status)

        _tick_ai_status()

        def run_ai():
            try:
                res = transcribe_with_gemini(key, path, model='gemini-2.5-flash', task=task)
                self._ui_queue.put(lambda: self._on_ai_done(path, task, res) if self.winfo_exists() else None)
            except Exception as ex:
                msg = str(ex)
                def _on_fail():
                    if not self.winfo_exists():
                        return
                    self._finish_ai_busy()
                    self.play_hint.configure(text='Xử lý AI gặp lỗi.')
                    messagebox.showerror(error_title, msg, parent=self)
                self._ui_queue.put(_on_fail)

        threading.Thread(target=run_ai, daemon=True).start()

    def _finish_ai_busy(self):
        self._ai_busy = False
        if self._ai_timer_job:
            try:
                self.after_cancel(self._ai_timer_job)
            except Exception:
                pass
            self._ai_timer_job = None
        self._set_ai_buttons_state('normal')

    def _on_ai_done(self, path, task, _result):
        self._finish_ai_busy()
        self.refresh(True)
        self.select_path(path)
        done_msg = {
            'both': '✓ Đã bóc băng & tóm tắt AI hoàn tất!',
            'summary': '✓ Đã tóm tắt AI thành công!',
            'transcribe': '✓ Đã bóc băng AI thành công!',
        }.get(task, '✓ Xử lý AI thành công!')
        self.play_hint.configure(text=done_msg)
        self.show_details()

    def ai_full_analysis(self):
        self._run_ai_task('both', 'Đang phân tích toàn diện (Bóc băng + Tóm tắt)', 'AI Toàn diện')

    def ai_summary(self):
        self._run_ai_task('summary', 'Đang tóm tắt & trích xuất việc cần làm', 'Tóm tắt AI')

    def ai_transcribe(self):
        self._run_ai_task('transcribe', 'Đang bóc băng hội thoại bằng Gemini AI', 'Bóc băng AI')

    def add_bookmark(self):
        path = self.selected()
        if not path:
            messagebox.showinfo('Đánh dấu mốc', 'Hãy chọn một bản ghi trước.', parent=self)
            return
        pos_ms = self.player.status()[1] if _same_path(self.player.path, path) else 0
        pos_sec = round(pos_ms / 1000.0, 1)
        dialog = ctk.CTkInputDialog(
            text=f'Ghi chú cho mốc {_fmt_mmss(pos_sec)}:',
            title='Thêm mốc thời gian',
        )
        label = dialog.get_input()
        if label is not None:
            try:
                add_timestamp_mark(path, pos_sec, label)
                play_audio_cue('mark')
                self.refresh(True)
                self.select_path(path)
                self._update_waveform_for_path(path)
                self.play_hint.configure(text=f'✓ Đã thêm mốc {_fmt_mmss(pos_sec)} — {label or "Mốc đánh dấu"}')
            except Exception as ex:
                messagebox.showerror('Lỗi', str(ex), parent=self)

    def apply_tree_theme(self):
        dark = ctk.get_appearance_mode() == 'Dark'
        bg, fg, header = ('#1C1C1E', '#F5F5F7', '#38383A') if dark else ('#FFFFFF', '#1C1C1E', '#E5E5EA')
        style = ttk.Style(self)
        style.theme_use('clam')
        style.configure('Recordings.Treeview', rowheight=38, font=('Segoe UI', -13),
                        background=bg, fieldbackground=bg, foreground=fg, bordercolor=header)
        style.configure('Recordings.Treeview.Heading', background=header, foreground=fg,
                        font=('Segoe UI', -13, 'bold'))
        style.map('Recordings.Treeview', background=[('selected', '#007AFF')],
                  foreground=[('selected', '#FFFFFF')])
        style.map('Recordings.Treeview.Heading', background=[('active', header)])

    def _set_appearance_mode(self, mode):
        super()._set_appearance_mode(mode)
        if hasattr(self, 'tree'):
            self.apply_tree_theme()
        if hasattr(self, 'waveform'):
            self.waveform.redraw()

    def clear_date_range(self):
        self.range_start.delete(0, 'end')
        self.range_end.delete(0, 'end')
        self.refresh(False)

    def export_csv(self):
        try:
            records = self.current_filtered_records()
            if not records:
                messagebox.showinfo('Xuất CSV', 'Không có bản ghi nào để xuất.', parent=self)
                return
            destination = filedialog.asksaveasfilename(
                parent=self, title='Xuất danh sách ra CSV',
                defaultextension='.csv', filetypes=[('Bảng CSV Excel', '*.csv')],
                initialfile=f'danh-sach-ban-ghi-{len(records)}.csv',
            )
            if destination:
                export_recordings_csv(records, destination)
                messagebox.showinfo('Xuất CSV', f'Đã xuất {len(records)} bản ghi ra file CSV thành công.', parent=self)
        except Exception as ex:
            messagebox.showerror('Xuất CSV gặp lỗi', str(ex), parent=self)

    def current_filtered_records(self):
        query = self.search.get()
        period = self.date_filter.get()
        call_type = self.call_type_filter.get() if hasattr(self, 'call_type_filter') else 'Tất cả'
        starred = bool(self.favorite_filter.get())
        order = self.sort_menu.get()
        records = filter_records(self._cached_records, query, period, starred, order, call_type=call_type)
        start = self.range_start.get().strip()
        end = self.range_end.get().strip()
        if start or end:
            records = filter_date_range(records, start, end)
        return records

    def _schedule_search(self, _):
        if self._search_job:
            self.after_cancel(self._search_job)
        self._search_job = self.after(180, lambda: self.refresh(False))

    def _key_action(self, func):
        func()
        return 'break'

    def _update_waveform_for_path(self, path: Path, known_dur: float | None = None):
        data = read_json(path.with_suffix(path.suffix + '.json'))
        dur = float(known_dur or data.get('duration') or track_duration(path) or 0.0)
        safe_dur = max(0.1, dur or 1.0)
        stamps = data.get('timestamps', [])
        ts_marks = [float(ts.get('time', 0)) / safe_dur for ts in stamps]
        ts_labels = [str(ts.get('label', '')) for ts in stamps]
        peaks = data.get('peaks')
        self.waveform.set_audio(dur or 1.0, ts_marks, peaks=peaks, mark_labels=ts_labels)

        key = str(path)
        if not peaks and path.is_file() and key not in self._peaks_loading:
            self._peaks_loading.add(key)

            def _bg_peaks():
                try:
                    computed = extract_audio_peaks(path)
                    if computed:
                        def _apply():
                            self._peaks_loading.discard(key)
                            if self.winfo_exists() and _same_path(self.selected() or self.player.path, path):
                                refreshed = read_json(path.with_suffix(path.suffix + '.json'))
                                d = float(known_dur or refreshed.get('duration') or dur or 1.0)
                                s_list = refreshed.get('timestamps', [])
                                m_list = [float(t.get('time', 0)) / max(0.1, d) for t in s_list]
                                l_list = [str(t.get('label', '')) for t in s_list]
                                self.waveform.set_audio(d, m_list, peaks=computed, mark_labels=l_list)
                        self._ui_queue.put(_apply)
                        return
                except Exception:
                    pass
                self._peaks_loading.discard(key)

            threading.Thread(target=_bg_peaks, daemon=True).start()

    def _select_recording(self, _=None):
        path = self.selected()
        if path:
            if not self._ai_busy:
                self.play_hint.configure(text=path.name)
            try:
                self._update_waveform_for_path(path)
            except Exception:
                pass

    def selected(self):
        selection = self.tree.selection()
        return Path(selection[0]) if selection else None

    def refresh(self, reload_files=True):
        selected_id = self.selected()
        if reload_files or not self._cached_records:
            try:
                self._cached_records = list_recordings(self.folder)
            except OSError:
                self._cached_records = []
        try:
            records = self.current_filtered_records()
        except ValueError as ex:
            messagebox.showwarning('Khoảng ngày không hợp lệ', str(ex), parent=self)
            return
        self.records = records
        self.tree.delete(*self.tree.get_children())
        for r in records:
            dur = r['duration']
            dtext = _fmt_mmss(dur) if dur is not None else '--:--'
            meta = r.get('metadata') or {}
            star = '★ ' if meta.get('favorite') else ''
            ctype = str(meta.get('call_type', '') or '').lower()
            call_badge = '👥 ' if ctype == 'group_video' else ('📹 ' if ctype == 'video' else '')
            ai_badge = '🤖 ' if (meta.get('summary') or meta.get('transcription')) else ''
            mark_badge = '🚩 ' if meta.get('timestamps') else ''
            self.tree.insert(
                '', 'end', iid=str(r['path']),
                values=(star + call_badge + ai_badge + mark_badge + r['name'], r['date'], dtext, r['status']),
            )
        if selected_id and self.tree.exists(str(selected_id)):
            self.tree.selection_set(str(selected_id))
        total_time = sum((r['duration'] or 0) for r in self._cached_records)
        total_bytes = sum((r.get('size') or 0) for r in self._cached_records)
        hours = int(total_time // 3600)
        mins = int((total_time % 3600) // 60)
        size_mb = total_bytes / (1024 * 1024)
        self.overview.configure(
            text=f'{len(self._cached_records)} bản ghi · {hours} giờ {mins} phút · {size_mb:.1f} MB'
        )
        self.summary.configure(text=f'Đang hiển thị {len(records)} / {len(self._cached_records)} bản ghi')
        self.recoveries = recovery_candidates(self.folder)
        self.recovery_tree.delete(*self.recovery_tree.get_children())
        for index, item in enumerate(self.recoveries):
            self.recovery_tree.insert('', 'end', iid=str(index), values=(item.name,))
        self.tabs.set('Bản ghi' if self.records or not self.recoveries else 'Khôi phục')

    def play(self):
        path = self.selected() or self.player.path
        if not path:
            return
        if self.owner and getattr(self.owner.recorder, 'state', 'idle') != 'idle':
            self.play_hint.configure(text='Đợi thu âm và lưu xong để nghe lại, tránh lọt tiếng phát vào bản ghi.')
            return
        try:
            if not _same_path(self.player.path, path):
                self._remember_playback()
                self.player.load(path)
                data = read_json(path.with_suffix(path.suffix + '.json'))
                try:
                    position = max(0, int(data.get('playback_position_ms', 0)))
                except (TypeError, ValueError, OverflowError):
                    position = 0
                if 0 < position < self.player.length - 1500:
                    self.player.seek(position)
                self.seek_bar.configure(to=max(1, self.player.length))
                dur_sec = max(1.0, self.player.length / 1000.0)
                if not data.get('duration') and self.player.length > 0:
                    try:
                        update_record_metadata(path, duration=round(dur_sec, 2))
                    except Exception:
                        pass
                self._update_waveform_for_path(path, known_dur=dur_sec)
            self.player.toggle()
            self._remember_playback()
            if not self._ai_busy:
                self.play_hint.configure(text=path.name)
        except Exception as ex:
            self.stop_playback()
            self.play_hint.configure(text='Không phát được: ' + str(ex))

    def show_details(self):
        path = self.selected()
        if not path:
            messagebox.showinfo('Chi tiết bản ghi', 'Hãy chọn một bản ghi trước.', parent=self)
            return
        dialog = ManagedToplevel(self)
        dialog.title('Thông tin & Biên bản phiên ghi âm')
        dialog.geometry('780x740')
        dialog.minsize(620, 560)
        dialog.transient(self)

        scroll = ctk.CTkScrollableFrame(dialog, fg_color='transparent')
        scroll.pack(fill='both', expand=True, padx=10, pady=10)

        ctk.CTkLabel(scroll, text=path.stem, font=('Segoe UI', 18, 'bold'), wraplength=680).pack(padx=14, pady=(8, 8))

        metadata = read_json(path.with_suffix(path.suffix + '.json'))

        # Timestamp bookmarks section with jump & delete buttons
        ts_section = ctk.CTkFrame(scroll, fg_color='transparent')
        ts_section.pack(fill='x', padx=14, pady=(0, 6))

        def _render_timestamps():
            for child in ts_section.winfo_children():
                child.destroy()
            cur_meta = read_json(path.with_suffix(path.suffix + '.json'))
            stamps = cur_meta.get('timestamps', [])
            if not stamps:
                return
            ctk.CTkLabel(
                ts_section, text='🚩 Mốc thời gian (bấm tên mốc để nghe ngay · bấm ✕ để xóa):',
                font=('Segoe UI', 13, 'bold'),
            ).pack(anchor='w', pady=(2, 4))
            ts_frame = ctk.CTkScrollableFrame(ts_section, height=48, orientation='horizontal', fg_color='transparent')
            ts_frame.pack(fill='x')

            def _jump_to_mark(s):
                try:
                    if not _same_path(self.player.path, path):
                        self.select_path(path)
                        self.player.load(path)
                        self.seek_bar.configure(to=max(1, self.player.length))
                    self.player.seek(int(s * 1000))
                    if self.player.status()[0] != 'playing':
                        self.play()
                except Exception:
                    pass

            def _delete_mark(idx):
                try:
                    remove_timestamp_mark(path, idx)
                    self.refresh(True)
                    self.select_path(path)
                    self._update_waveform_for_path(path)
                    _render_timestamps()
                except Exception as ex:
                    messagebox.showerror('Không xóa được mốc', str(ex), parent=dialog)

            for idx, ts in enumerate(stamps):
                sec = ts.get('time', 0)
                lbl = ts.get('label', '')
                chip = ctk.CTkFrame(ts_frame, fg_color=('#E8F2FF', '#172C46'), corner_radius=8)
                chip.pack(side='left', padx=3)
                ctk.CTkButton(
                    chip, text=f'⏱ {_fmt_mmss(sec)} · {lbl}', height=28, corner_radius=8,
                    fg_color='transparent', hover_color=('#D7E8FC', '#203C5C'),
                    text_color=('#0066CC', '#64ADFF'),
                    command=lambda s=sec: _jump_to_mark(s),
                ).pack(side='left', padx=(2, 0))
                ctk.CTkButton(
                    chip, text='✕', width=24, height=28, corner_radius=8,
                    fg_color='transparent', hover_color=('#FFE1DE', '#542A30'),
                    text_color=('#D93025', '#FF6961'),
                    command=lambda i=idx: _delete_mark(i),
                ).pack(side='left', padx=(0, 2))

        _render_timestamps()

        info_box = ctk.CTkTextbox(scroll, height=135, font=('Segoe UI', 13), wrap='word', corner_radius=12)
        info_box.pack(fill='x', padx=14, pady=(0, 8))
        info_box.insert('1.0', session_description(path))
        info_box.configure(state='disabled')

        summary = metadata.get('summary')
        if summary:
            ctk.CTkLabel(scroll, text='📌 Tóm tắt & Việc cần làm (Gemini AI):', font=('Segoe UI', 13, 'bold'), text_color='#30D158').pack(anchor='w', padx=14, pady=(4, 2))
            sum_box = ctk.CTkTextbox(scroll, height=150, wrap='word', font=('Segoe UI', 12))
            sum_box.pack(fill='x', padx=14, pady=(0, 8))
            sum_box.insert('1.0', summary)
            sum_box.configure(state='disabled')

        transcription = metadata.get('transcription')
        if transcription:
            ctk.CTkLabel(scroll, text='🎙 Toàn văn bản bóc băng (Gemini AI):', font=('Segoe UI', 13, 'bold'), text_color='#007AFF').pack(anchor='w', padx=14, pady=(4, 2))
            ai_box = ctk.CTkTextbox(scroll, height=175, wrap='word', font=('Segoe UI', 12))
            ai_box.pack(fill='x', padx=14, pady=(0, 8))
            ai_box.insert('1.0', transcription)
            ai_box.configure(state='disabled')

        action_frame = ctk.CTkFrame(scroll, fg_color='transparent')
        action_frame.pack(fill='x', padx=14, pady=(2, 10))
        if summary:
            ctk.CTkButton(
                action_frame, text='📋 Chép tóm tắt', height=32, corner_radius=8,
                fg_color='#30D158', hover_color='#28B84D', text_color='#FFFFFF',
                font=('Segoe UI', 11, 'bold'),
                command=lambda s=summary: self._copy_text(dialog, s, 'Đã sao chép nội dung tóm tắt!'),
            ).pack(side='left', padx=(0, 6))
        if transcription:
            ctk.CTkButton(
                action_frame, text='📋 Chép bóc băng', height=32, corner_radius=8,
                fg_color='#007AFF', hover_color='#0066CC', text_color='#FFFFFF',
                font=('Segoe UI', 11, 'bold'),
                command=lambda t=transcription: self._copy_text(dialog, t, 'Đã sao chép toàn văn bóc băng!'),
            ).pack(side='left', padx=(0, 6))
        ctk.CTkButton(
            action_frame, text='📋 Chép biên bản đầy đủ', height=32, corner_radius=8,
            fg_color=('#E8F2FF', '#172C46'), hover_color=('#D7E8FC', '#203C5C'),
            text_color=('#0066CC', '#64ADFF'), font=('Segoe UI', 11, 'bold'),
            command=lambda: self._copy_text(dialog, format_call_minutes(path), 'Đã sao chép toàn bộ biên bản cuộc gọi!'),
        ).pack(side='left', padx=(0, 6))
        ctk.CTkButton(
            action_frame, text='📄 Xuất file (.doc / .md / .txt)', height=32, corner_radius=8,
            fg_color=('#E8F8EE', '#163322'), hover_color=('#D1F0DC', '#1E472F'),
            text_color=('#1E7E34', '#30D158'), font=('Segoe UI', 11, 'bold'),
            command=lambda: self._export_call_minutes_dialog(dialog, path),
        ).pack(side='left')

        caller_row = ctk.CTkFrame(scroll, fg_color='transparent')
        caller_row.pack(fill='x', padx=14, pady=(4, 4))
        ctk.CTkLabel(caller_row, text='Người liên hệ:', font=('Segoe UI', 13, 'bold'), width=110, anchor='w').pack(side='left')
        caller_entry = ctk.CTkEntry(caller_row, height=32, placeholder_text='Nhập tên khách hàng / đối tác…')
        caller_entry.pack(side='left', fill='x', expand=True)
        if metadata.get('caller_name'):
            caller_entry.insert(0, str(metadata.get('caller_name')))

        ctk.CTkLabel(scroll, text='Ghi chú riêng:', font=('Segoe UI', 13, 'bold')).pack(anchor='w', padx=14, pady=(4, 2))
        note = ctk.CTkTextbox(scroll, height=80, wrap='word', font=('Segoe UI', 13))
        note.pack(fill='x', padx=14, pady=(0, 6))
        note.insert('1.0', str(metadata.get('note', '')))

        feedback = ctk.CTkLabel(scroll, text='Thông tin người liên hệ, ghi chú và mốc thời gian lưu hoàn toàn trên máy bạn.',
                                font=('Segoe UI', 11), text_color=('#636366', '#AEAEB2'))
        feedback.pack(padx=14)

        def save_note():
            try:
                value = note.get('1.0', 'end-1c').strip()
                caller_val = caller_entry.get().strip()
                if len(value) > 5000:
                    raise ValueError('Ghi chú tối đa 5.000 ký tự.')
                if len(caller_val) > 120:
                    raise ValueError('Tên người liên hệ tối đa 120 ký tự.')
                update_record_metadata(path, note=value, caller_name=caller_val)
                info_box.configure(state='normal')
                info_box.delete('1.0', 'end')
                info_box.insert('1.0', session_description(path))
                info_box.configure(state='disabled')
                self.refresh(True)
                self.select_path(path)
                feedback.configure(text='✓ Đã lưu thông tin người liên hệ & ghi chú.', text_color='#30D158')
            except Exception as ex:
                feedback.configure(text='Không lưu được: ' + str(ex), text_color='#FF6961')

        ctk.CTkButton(scroll, text='💾 Lưu thông tin & ghi chú', command=save_note, height=36).pack(pady=(6, 12))
        dialog.after(100, dialog.lift)

    def _copy_text(self, parent_dialog, text_content, success_msg='Đã sao chép vào bộ nhớ tạm!'):
        try:
            parent_dialog.clipboard_clear()
            parent_dialog.clipboard_append(text_content)
            messagebox.showinfo('Đã sao chép', f'{success_msg}\n\nBạn có thể dán (Ctrl+V) ngay vào khung chat Zalo hoặc Email.', parent=parent_dialog)
        except Exception as ex:
            messagebox.showwarning('Không sao chép được', str(ex), parent=parent_dialog)

    def _export_call_minutes_dialog(self, parent_dialog, path):
        try:
            default_name = f'Bien_Ban_{Path(path).stem}.doc'
            dest = filedialog.asksaveasfilename(
                parent=parent_dialog,
                title='Xuất biên bản tóm tắt cuộc gọi',
                initialfile=default_name,
                defaultextension='.doc',
                filetypes=[
                    ('Tài liệu Microsoft Word (*.doc)', '*.doc'),
                    ('Tài liệu Markdown (*.md)', '*.md'),
                    ('Tệp văn bản thuần (*.txt)', '*.txt'),
                    ('Tất cả tệp (*.*)', '*.*'),
                ],
            )
            if dest:
                dest_path = Path(dest)
                ext = dest_path.suffix.lower()
                if ext == '.doc':
                    dest_path.write_text(format_call_minutes_word_html(path), encoding='utf-8')
                elif ext == '.md':
                    dest_path.write_text(format_call_minutes_markdown(path), encoding='utf-8')
                else:
                    dest_path.write_text(format_call_minutes(path), encoding='utf-8-sig')
                confirm = messagebox.askyesno(
                    'Đã xuất biên bản',
                    f'Đã lưu biên bản thành công:\n{dest}\n\nBạn có muốn mở tệp vừa lưu ngay bây giờ không?',
                    parent=parent_dialog,
                )
                if confirm:
                    try:
                        os.startfile(dest)
                    except Exception:
                        pass
        except Exception as ex:
            messagebox.showerror('Lỗi xuất biên bản', str(ex), parent=parent_dialog)

    def export_minutes_selected(self):
        path = self.selected()
        if not path:
            messagebox.showinfo('Xuất biên bản', 'Hãy chọn một bản ghi trước.', parent=self)
            return
        self._export_call_minutes_dialog(self, path)

    def toggle_favorite(self):
        path = self.selected()
        if not path:
            return
        try:
            data = read_json(path.with_suffix(path.suffix + '.json'))
            new_fav = not bool(data.get('favorite'))
            update_record_metadata(path, favorite=new_fav)
            for r in self._cached_records:
                if _same_path(r.get('path'), path):
                    r.setdefault('metadata', {})['favorite'] = new_fav
            self.refresh(False)
        except Exception as ex:
            self.play_hint.configure(text='Không đánh dấu được: ' + str(ex))

    def _remember_playback(self):
        if not self.player.path or not isinstance(self.player.path, Path):
            return
        try:
            _, position = self.player.status()
            if self.player.length - position < 1500:
                position = 0
            update_record_metadata(self.player.path, playback_position_ms=position)
        except Exception as ex:
            self.play_hint.configure(text='Không lưu được vị trí nghe: ' + str(ex))

    def select_path(self, path, autoplay=False):
        key = str(Path(path))
        if self.tree.exists(key):
            self.tree.selection_set(key)
            self.tree.see(key)
            self._select_recording()
            if autoplay:
                self.play()

    def _skip(self, seconds):
        try:
            self.player.skip(seconds)
        except Exception as ex:
            self.play_hint.configure(text='Không tua được: ' + str(ex))

    def _volume(self, value):
        try:
            self.player.set_volume(value)
            self.volume_label.configure(text=f'Âm lượng {self.player.volume}%')
        except Exception as ex:
            self.play_hint.configure(text='Không đổi được âm lượng: ' + str(ex))

    def stop_playback(self):
        self._remember_playback()
        self.player.close()
        self.play_button.configure(text='▶ Phát')
        self.seek_bar.set(0)
        self.waveform.set_progress(0.0)
        self.play_time.configure(text='00:00 / 00:00')
        if not self._ai_busy:
            self.play_hint.configure(text='Đã dừng nghe. Chọn bản ghi hoặc bấm Phát để nghe lại.')

    def _seek(self, value):
        try:
            self.player.seek(value)
        except Exception as ex:
            self.play_hint.configure(text='Không tua được: ' + str(ex))

    def _tick(self):
        try:
            while True:
                cb = self._ui_queue.get_nowait()
                cb()
        except queue.Empty:
            pass
        except Exception:
            pass
        try:
            mode, position = self.player.status()
            self.play_button.configure(text='⏸ Tạm dừng' if mode == 'playing' else '▶ Phát')
            if not self._dragging_seek:
                self.seek_bar.set(position)
            if self.player.length > 0:
                self.waveform.set_progress(position / float(self.player.length))
            self.play_time.configure(text=f'{_fmt_mmss(position / 1000.0)} / {_fmt_mmss(self.player.length / 1000.0)}')
        except Exception as ex:
            self.play_hint.configure(text='Lỗi phát âm thanh: ' + str(ex))
            self.player.close()
        self._tick_id = self.after(250, self._tick)

    def destroy(self):
        self._ai_busy = False
        if self._ai_timer_job:
            try:
                self.after_cancel(self._ai_timer_job)
            except Exception:
                pass
            self._ai_timer_job = None
        if getattr(self, '_fade_job', None):
            self.after_cancel(self._fade_job)
            self._fade_job = None
        if self._tick_id:
            self.after_cancel(self._tick_id)
            self._tick_id = None
        self._remember_playback()
        try:
            self.folder.mkdir(parents=True, exist_ok=True)
            atomic_json(self.folder / '.library-preferences.json', {'volume': self.player.volume})
        except OSError:
            pass
        self.player.close()
        super().destroy()

    def delete_selected(self, _=None):
        path = self.selected()
        if not path:
            messagebox.showinfo('Xóa bản ghi', 'Hãy chọn một bản ghi cần xóa.', parent=self)
            return
        confirm = messagebox.askyesno(
            'Xác nhận xóa bản ghi',
            f'Bạn có chắc chắn muốn xóa bản ghi này không?\n\n{path.name}\n\nThao tác này sẽ xóa vĩnh viễn tệp âm thanh và toàn bộ dữ liệu kèm theo.',
            parent=self,
        )
        if not confirm:
            return
        if _same_path(self.player.path, path):
            self.stop_playback()
        try:
            delete_recording(path)
            self.play_hint.configure(text=f'Đã xóa: {path.name}')
            self.refresh()
        except Exception as ex:
            messagebox.showerror('Không thể xóa', str(ex), parent=self)

    def rename(self):
        path = self.selected()
        if not path:
            messagebox.showinfo('Đổi tên bản ghi', 'Hãy chọn một bản ghi cần đổi tên.', parent=self)
            return
        dialog = ctk.CTkInputDialog(title='Đổi tên bản ghi', text=f'Tên mới cho "{path.stem}" (không cần .mp3/.wav):')
        name = dialog.get_input()
        if name is not None:
            try:
                if _same_path(self.player.path, path):
                    self.stop_playback()
                destination = rename_recording(path, name)
                self.refresh()
                self.select_path(destination)
            except Exception as ex:
                messagebox.showerror('Không đổi được tên', str(ex), parent=self)

    def open_folder(self):
        try:
            self.folder.mkdir(parents=True, exist_ok=True)
            os.startfile(str(self.folder))
        except OSError as ex:
            messagebox.showerror('Không mở được thư mục', str(ex), parent=self)

    def recover(self):
        selection = self.recovery_tree.selection()
        if selection:
            self.on_recover(self.recoveries[int(selection[0])])
