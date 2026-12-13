# 🎙️ ZaloRec - AI-Powered Call Recorder for Zalo PC

<p align="center">
  <img src="assets/companion.ico" width="80" height="80" alt="ZaloRec Logo">
</p>

<p align="center">
  <b>Smart, automated call audio recorder and AI meeting transcriber for Zalo on Windows.</b><br>
  Dual-channel crystal-clear recording (Mic & Speaker) with integrated Gemini AI call transcription & summaries.
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Platform-Windows%2010%20%2F%2011-blue?style=flat-square&logo=windows" alt="Platform">
  <img src="https://img.shields.io/badge/Python-3.10%2B-blue?style=flat-square&logo=python" alt="Python Version">
  <img src="https://img.shields.io/badge/AI-Gemini%203.1%20Flash--Lite-orange?style=flat-square&logo=google" alt="AI Engine">
  <img src="https://img.shields.io/badge/Audio-Dual--Channel%20WASAPI-emerald?style=flat-square" alt="Audio">
  <img src="https://img.shields.io/badge/Privacy-100%25%20Local-purple?style=flat-square" alt="Privacy">
</p>

---

## 🇻🇳 Giới thiệu tiếng Việt

**ZaloRec** (trước đây là Ghi Âm Zalo PC) là giải pháp ghi âm cuộc gọi và trợ lý ghi nhớ thông minh dành cho người dùng **Zalo PC trên Windows 10/11**:
- 🎧 **Thu âm 2 kênh độc lập & Chống đứt khi đổi tai nghe:** Giọng của bạn (Mic) và đối phương (Loa/Tai nghe Bluetooth/USB) được thu riêng biệt qua WASAPI, tự động chuyển theo thiết bị mặc định Windows và **tự nối lại âm thanh liền mạch giữa cuộc gọi** (kể cả khi tai nghe Bluetooth chuyển A2DP ↔ HFP).
- 📹 **Bắt trọn cuộc gọi Video 1-1 & Họp Video nhóm (Dual-Layer):** Kết hợp nhận diện cửa sổ gọi (`ZaloCall.exe` / `ZaviMeet.exe`) với trạng thái Camera & Micro của Windows OS — không bao giờ bị ngắt khi thu nhỏ Picture-in-Picture (PiP), mở toàn màn hình, chia sẻ màn hình (`Chia sẻ màn hình`) hay chuyển từ gọi Thoại sang Video.
- ✨ **AI Toàn diện 1-Click (Google Gemini):** Bóc băng toàn văn phân vai người nói (tối ưu ngữ cảnh họp Video nhóm) **và** tóm tắt biên bản + việc cần làm (Action Items) chỉ trong 1 lần gửi duy nhất (tiết kiệm 50% thời gian & hạn mức API), tự động chia đoạn cho cuộc họp kéo dài nhiều giờ.
- ⚡ **Phân loại & Lọc thông minh:** Tự gắn nhãn `📹 Video` / `👥 Họp nhóm` / `📞 Thoại`, lọc riêng bản ghi Video trong Thư viện, tự cập nhật tên người liên hệ và tự bỏ qua cuộc gọi nhỡ (< 5 giây) mà không can thiệp vào mạng hay tin nhắn cá nhân.
- 🗂️ **Xuất biên bản chuẩn văn phòng:** Xuất file Microsoft Word (`.doc` định dạng bảng biểu chuyên nghiệp kèm loại cuộc gọi), Markdown (`.md`), `.txt` hoặc CSV chỉ với 1 click.
- 🔐 **Bảo mật tuyệt đối trên máy (DPAPI):** Toàn bộ bản ghi lưu cục bộ 100%, Gemini API Key được mã hóa bằng **Windows DPAPI** gắn với tài khoản Windows của bạn.
- 🪄 **Sóng âm thực tế, Widget nổi & Phím tắt:** Hiển thị biên độ giọng nói thực tế có xem trước mốc thời gian khi rê chuột, đánh dấu mốc trực tiếp lúc đang gọi (`Ctrl+B`), menu chuột phải tiện lợi và phím tắt toàn cầu `Ctrl+Shift+R`.

---

## ✨ Key Features

### 🎙️ Dual-Channel Studio & Video Call Audio Recording
- **Voice, 1-1 Video & Group Video Calls:** Dual-layer detection (Window + Windows OS Camera/Microphone CapabilityAccessManager) seamlessly covers Zalo Voice Calls, Video Calls, Group Video / ZaviMeet, Picture-in-Picture (PiP), Screen Sharing, and live Voice-to-Video upgrades.
- **Independent Channels & Mid-Call Device Reconnect:** Microphone recorded on Channel 1, Speaker on Channel 2 via WASAPI loopback, with automatic Bluetooth/headset reconnect & lossless FFmpeg segment stitching.
- **Dynamic Noise Reduction & Leveling:** Balances soft and loud speakers automatically for maximum intelligibility.

### 🤖 Gemini AI Speech-to-Text & Summaries
- **Video-Meeting-Aware Prompts:** Adapts speaker attribution and action-item extraction for 1-1 video calls and multi-participant group video meetings.
- **Infinite Length Audio Support:** Intelligent audio chunking handles 1-minute calls to multi-hour conferences seamlessly.
- **Automated Minutes of Meeting:** Extracts key takeaways, decisions, and deadlines directly into Word (`.doc`), Markdown (`.md`), or `.txt`.
- **Full-Text Keyword Search & Video Filter:** Filter by Video vs Voice calls and search through months of conversations by typing any phrase mentioned during calls.

### 🛡️ Non-Intrusive & Privacy-First
- **Zero Network Tampering:** Does not modify Zalo binaries, proxy connections, or inspect private chats.
- **100% Local Storage:** All audio WAV/MP3 files stay strictly on your local disk (`C:\...`).
- **Encrypted API Keys (Windows DPAPI):** Gemini API keys are encrypted at rest via Windows Data Protection API tied to your OS user account.

### ⌨️ Global Controls & Workflow
- **Global Hotkey & Tray Actions:** `Ctrl + Shift + R` to toggle recording anywhere, `Ctrl + B` to drop live call bookmarks, and full System Tray quick controls.
- **Stealth Tray Companion:** Runs silently in the system tray, popping up only when a call starts.
- **Real Voice Waveform & Editor:** True amplitude waveform with hover time/bookmark preview, flexible `MM:SS` audio trimmer, context menu, and 0.75x–2.0x speed control.

---

## 🚀 Quick Start

### Requirements
- Windows 10 or Windows 11 (64-bit)
- Python 3.10+ (Tested on Python 3.14)
- Zalo PC (Official desktop app)

### Running from Source
```bash
# 1. Clone repository
git clone https://github.com/tiudaiza95/zalorec.git
cd zalorec

# 2. Install dependencies
py -3 -m pip install -r requirements.txt

# 3. Launch ZaloRec
py -3 main.py
```

Or run `CHAY_BANG_PYTHON.bat` or the **ZaloRec** shortcut on your Desktop!

---

## 🧪 Testing

Run the full automated test suite (130+ unit tests):
```bash
py -3 -m unittest discover -s tests
```

---

## 📄 Disclaimer

ZaloRec is an independent tool designed to enhance user productivity and record personal/business calls on Windows. It is not affiliated with or endorsed by VNG Corporation or Zalo. Please inform all call participants and comply with applicable local consent and privacy laws before recording.

## 📄 License
MIT License.
