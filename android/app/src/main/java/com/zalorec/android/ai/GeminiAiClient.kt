package com.zalorec.android.ai

import android.util.Base64
import com.zalorec.android.model.CallType
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import javax.net.ssl.SSLException

data class AiAnalysisResult(
    val summary: String,
    val transcription: String,
    val modelUsed: String
)

/**
 * Lightweight Gemini REST client with multi-model fallback and large-file upload support.
 * Zero third-party HTTP dependencies.
 */
object GeminiAiClient {

    private val FALLBACK_MODELS = listOf(
        "gemini-2.5-flash",
        "gemini-2.5-flash-lite",
        "gemini-2.0-flash",
        "gemini-1.5-flash"
    )

    private const val INLINE_LIMIT_BYTES = 14 * 1024 * 1024L

    fun testApiKey(apiKey: String): Result<String> {
        val key = apiKey.trim()
        if (key.isEmpty()) return Result.failure(IllegalArgumentException("Bạn chưa nhập API Key."))
        val body = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().apply {
                put("parts", JSONArray().put(JSONObject().put("text", "Trả lời đúng 1 chữ: OK")))
            }))
        }
        return callGenerateWithFallback(key, body).map { (_, model) ->
            "Kết nối Gemini thành công ($model)."
        }
    }

    fun analyzeRecording(
        apiKey: String,
        audioFile: File,
        callerName: String,
        callType: CallType
    ): Result<AiAnalysisResult> {
        val key = apiKey.trim()
        if (key.isEmpty()) {
            return Result.failure(IllegalArgumentException("Chưa có Gemini API Key. Hãy vào tab Cài đặt để nhập khóa."))
        }
        if (!audioFile.isFile || audioFile.length() == 0L) {
            return Result.failure(IllegalArgumentException("Không tìm thấy file ghi âm hợp lệ."))
        }

        val mime = when (audioFile.extension.lowercase()) {
            "wav" -> "audio/wav"
            "mp3" -> "audio/mpeg"
            "3gp" -> "audio/3gpp"
            else -> "audio/mp4"
        }

        val prompt = """
            Bạn là trợ lý ghi âm cuộc gọi ZaloRec dành cho người lớn tuổi tại Việt Nam.
            Thông tin cuộc gọi: Người gọi "${callerName.ifBlank { "Không rõ" }}", loại: ${callType.labelVi}.
            Hãy nghe kỹ file ghi âm đính kèm và trình bày hoàn toàn bằng tiếng Việt thật rõ ràng, dễ hiểu theo đúng 2 phần sau:

            [TÓM TẮT]
            - Nêu nội dung chính ngắn gọn (3-5 gạch đầu dòng dễ đọc).
            - Nếu có lời dặn dò, hẹn giờ, số tiền, địa chỉ hoặc việc cần làm, hãy liệt kê rõ ràng.

            [CHÉP LỜI]
            - Ghi lại đầy đủ lời thoại theo trình tự thời gian (ví dụ: Người A: ..., Người B: ...). Nếu đoạn nào nhỏ hoặc nhiễu không nghe rõ, ghi [không rõ], tuyệt đối không bịa thêm.
        """.trimIndent()

        var uploadedFileName: String? = null
        return try {
            val mediaPart = if (audioFile.length() <= INLINE_LIMIT_BYTES) {
                val b64 = Base64.encodeToString(audioFile.readBytes(), Base64.NO_WRAP)
                JSONObject().put("inlineData", JSONObject().apply {
                    put("mimeType", mime)
                    put("data", b64)
                })
            } else {
                val uploaded = uploadViaFilesApi(key, audioFile, mime)
                    ?: return Result.failure(RuntimeException("Không thể tải file ghi âm lớn lên Gemini."))
                uploadedFileName = uploaded.name
                waitUntilFileActive(key, uploaded.name)
                JSONObject().put("fileData", JSONObject().apply {
                    put("mimeType", mime)
                    put("fileUri", uploaded.uri)
                })
            }

            val payload = JSONObject().apply {
                put("contents", JSONArray().put(JSONObject().apply {
                    put("parts", JSONArray().apply {
                        put(JSONObject().put("text", prompt))
                        put(mediaPart)
                    })
                }))
            }

            callGenerateWithFallback(key, payload).map { (text, modelUsed) ->
                parseSections(text, modelUsed)
            }
        } catch (e: Exception) {
            Result.failure(RuntimeException(friendlyErrorMessage(e), e))
        } finally {
            uploadedFileName?.let { name ->
                runCatching { deleteRemoteFile(key, name) }
            }
        }
    }

    private fun parseSections(rawText: String, modelUsed: String): AiAnalysisResult {
        val text = rawText.trim()
        val markerSummary = Regex("\\[TÓM TẮT\\]", RegexOption.IGNORE_CASE).find(text)
        val markerTranscript = Regex("\\[CHÉP LỜI\\]", RegexOption.IGNORE_CASE).find(text)

        return if (markerTranscript != null) {
            val summaryStart = markerSummary?.range?.last?.plus(1) ?: 0
            val summaryPart = if (markerTranscript.range.first > summaryStart) {
                text.substring(summaryStart, markerTranscript.range.first).trim()
            } else {
                ""
            }
            val transcriptPart = text.substring(markerTranscript.range.last + 1).trim()
            AiAnalysisResult(
                summary = summaryPart.ifBlank { text },
                transcription = transcriptPart,
                modelUsed = modelUsed
            )
        } else {
            AiAnalysisResult(summary = text, transcription = "", modelUsed = modelUsed)
        }
    }

    private fun callGenerateWithFallback(apiKey: String, body: JSONObject): Result<Pair<String, String>> {
        var lastError: Exception = RuntimeException("Không thể kết nối máy chủ Gemini.")
        val encodedKey = URLEncoder.encode(apiKey, "UTF-8")

        for (model in FALLBACK_MODELS) {
            val endpoint =
                "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$encodedKey"
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 20_000
                readTimeout = 120_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }
            try {
                conn.outputStream.use { os ->
                    os.write(body.toString().toByteArray(Charsets.UTF_8))
                }
                val code = conn.responseCode
                val respText = readResponseBody(conn, code)
                if (code in 200..299) {
                    val extracted = extractCandidateText(respText)
                    if (extracted.isNotBlank()) {
                        return Result.success(extracted to model)
                    }
                    lastError = RuntimeException("Gemini ($model) trả về nội dung trống.")
                } else {
                    val errMsg = parseApiError(code, respText)
                    lastError = RuntimeException(errMsg)
                    if (code == 400 || code == 401 || code == 403) {
                        return Result.failure(lastError)
                    }
                    // On 404 / 429 / 500 / 503 try next fallback model
                }
            } catch (e: Exception) {
                lastError = RuntimeException(friendlyErrorMessage(e), e)
            } finally {
                conn.disconnect()
            }
        }
        return Result.failure(lastError)
    }

    private data class UploadedGeminiFile(val name: String, val uri: String)

    private fun uploadViaFilesApi(apiKey: String, file: File, mime: String): UploadedGeminiFile? {
        val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
        val initUrl = "https://generativelanguage.googleapis.com/upload/v1beta/files?key=$encodedKey"
        val initConn = (URL(initUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 20_000
            readTimeout = 30_000
            doOutput = true
            setRequestProperty("X-Goog-Upload-Protocol", "resumable")
            setRequestProperty("X-Goog-Upload-Command", "start")
            setRequestProperty("X-Goog-Upload-Header-Content-Length", file.length().toString())
            setRequestProperty("X-Goog-Upload-Header-Content-Type", mime)
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }
        val uploadUrl = try {
            val meta = JSONObject().put("file", JSONObject().put("display_name", file.name))
            initConn.outputStream.use { it.write(meta.toString().toByteArray(Charsets.UTF_8)) }
            if (initConn.responseCode !in 200..299) return null
            initConn.getHeaderField("X-Goog-Upload-URL") ?: return null
        } finally {
            initConn.disconnect()
        }

        val uploadConn = (URL(uploadUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 20_000
            readTimeout = 180_000
            doOutput = true
            setFixedLengthStreamingMode(file.length())
            setRequestProperty("X-Goog-Upload-Offset", "0")
            setRequestProperty("X-Goog-Upload-Command", "upload, finalize")
        }
        return try {
            uploadConn.outputStream.use { out -> copyStream(file, out) }
            val resp = readResponseBody(uploadConn, uploadConn.responseCode)
            if (uploadConn.responseCode !in 200..299) return null
            val obj = JSONObject(resp).optJSONObject("file") ?: return null
            val name = obj.optString("name")
            val uri = obj.optString("uri")
            if (name.isBlank() || uri.isBlank()) null else UploadedGeminiFile(name, uri)
        } finally {
            uploadConn.disconnect()
        }
    }

    private fun waitUntilFileActive(apiKey: String, fileName: String) {
        val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
        var lastState = ""
        repeat(15) {
            val conn = (URL("https://generativelanguage.googleapis.com/v1beta/$fileName?key=$encodedKey")
                .openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 15_000
            }
            val state = try {
                val resp = readResponseBody(conn, conn.responseCode)
                JSONObject(resp).optString("state")
            } catch (_: Exception) {
                ""
            } finally {
                conn.disconnect()
            }
            lastState = state
            if (state == "ACTIVE") return
            if (state == "FAILED") throw RuntimeException("Gemini xử lý file âm thanh thất bại.")
            Thread.sleep(1500)
        }
        if (lastState == "PROCESSING" || lastState.isNotBlank()) {
            throw RuntimeException("Gemini mất quá lâu để xử lý file ghi âm. Vui lòng thử lại.")
        }
    }

    internal fun friendlyErrorMessage(e: Throwable): String {
        return when (e) {
            is SocketTimeoutException ->
                "Quá thời gian chờ phản hồi từ Gemini. Hãy kiểm tra Wi-Fi/4G và thử lại."
            is UnknownHostException, is ConnectException ->
                "Không kết nối được tới máy chủ Gemini. Hãy kiểm tra mạng internet."
            is SSLException ->
                "Lỗi kết nối bảo mật tới Gemini. Hãy kiểm tra ngày giờ hệ thống và mạng."
            is InterruptedException ->
                "Yêu cầu phân tích AI đã bị gián đoạn."
            is IOException ->
                "Lỗi truyền dữ liệu tới máy chủ Gemini. Hãy kiểm tra kết nối mạng."
            else -> e.message?.takeIf { it.isNotBlank() } ?: "Đã xảy ra lỗi khi gọi Gemini AI."
        }
    }

    private fun deleteRemoteFile(apiKey: String, fileName: String) {
        val encodedKey = URLEncoder.encode(apiKey, "UTF-8")
        val conn = (URL("https://generativelanguage.googleapis.com/v1beta/$fileName?key=$encodedKey")
            .openConnection() as HttpURLConnection).apply {
            requestMethod = "DELETE"
            connectTimeout = 10_000
            readTimeout = 10_000
        }
        try {
            conn.responseCode
        } finally {
            conn.disconnect()
        }
    }

    private fun copyStream(file: File, out: OutputStream) {
        BufferedInputStream(file.inputStream()).use { inp ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val read = inp.read(buf)
                if (read <= 0) break
                out.write(buf, 0, read)
            }
        }
    }

    private fun readResponseBody(conn: HttpURLConnection, code: Int): String {
        val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
        return stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
    }

    private fun extractCandidateText(respJson: String): String {
        return try {
            val root = JSONObject(respJson)
            val candidates = root.optJSONArray("candidates") ?: return ""
            val parts = candidates.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts") ?: return ""
            buildString {
                for (i in 0 until parts.length()) {
                    val t = parts.optJSONObject(i)?.optString("text") ?: ""
                    if (t.isNotEmpty()) append(t)
                }
            }.trim()
        } catch (_: Exception) {
            ""
        }
    }

    private fun parseApiError(code: Int, respJson: String): String {
        val msg = runCatching {
            JSONObject(respJson).optJSONObject("error")?.optString("message").orEmpty()
        }.getOrDefault("")
        return when (code) {
            400 -> "API Key hoặc định dạng yêu cầu không hợp lệ ($msg)"
            401, 403 -> "API Key bị từ chối hoặc hết quyền ($msg)"
            404 -> "Model Gemini chưa khả dụng ($msg)"
            429 -> "Đã vượt quá giới hạn lượt gọi miễn phí, vui lòng thử lại sau."
            else -> "Lỗi Gemini HTTP $code: $msg"
        }
    }
}
