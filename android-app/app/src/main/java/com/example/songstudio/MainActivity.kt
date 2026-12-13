package com.example.songstudio

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

// ================= البيانات =================
data class Profile(val id: String, val name: String, val kind: String)

data class UiState(
    val endpoint: String = "",
    val apiKey: String = "",
    val modelId: String = "",
    val reference: Uri? = null,
    val vocals: Uri? = null,
    val beat: Uri? = null,
    val recording: Boolean = false,
    val takeReady: Boolean = false,
    val busy: Boolean = false,
    val status: String = "جاهز",
    val session: String = "",
    val converted: String = "",
    val profiles: List<Profile> = emptyList(),
    val rvcModels: List<String> = emptyList(),
    val selected: String = "",
    val name: String = "",
    val consent: Boolean = false,
    val vocalsReady: Boolean = false,
    val lyrics: String = "",
    val preset: String = "استوديو دافئ",
    val useBeat: Boolean = false,
    val balance: Float = 0.5f,
    val pitch: Float = 0f,
    val chorus: Float = 0f,
    val reverb: Float = 0.3f,
    val delay: Float = 0.1f,
    val low: Float = 0f,
    val mid: Float = 0f,
    val high: Float = 0f,
    val normalize: Boolean = true,
    val previewPlaying: Boolean = false,
    val previewLoading: Boolean = false,
    val previewIsConverted: Boolean = false,
    val previewPosition: Int = 0,
    val previewDuration: Int = 0,
    val convertedPreviewReady: Boolean = false,
    val lastConversionError: String = ""
)

// ================= ViewModel =================
class StudioViewModel : ViewModel() {
    var state by mutableStateOf(UiState())
        private set

    private var appContext: Context? = null
    private var recorder: AudioRecord? = null
    private var echo: AcousticEchoCanceler? = null
    private var backingPlayer: MediaPlayer? = null
    private var recordingFile: File? = null
    private var convertedPreviewFile: File? = null
    private var previewPlayer: MediaPlayer? = null
    private var previewProgressJob: Job? = null
    private var audioThread: Thread? = null
    @Volatile private var shouldRecord = false

    fun initialize(ctx: Context) { appContext = ctx.applicationContext }
    fun endpoint(v: String) { state = state.copy(endpoint = v) }
    fun apiKey(v: String) { state = state.copy(apiKey = v) }
    fun reference(u: Uri) { state = state.copy(reference = u) }
    fun vocals(u: Uri) { state = state.copy(vocals = u) }
    fun beat(u: Uri) { state = state.copy(beat = u) }
    fun lyrics(v: String) { state = state.copy(lyrics = v) }
    fun name(v: String) { state = state.copy(name = v) }
    fun consent(v: Boolean) { state = state.copy(consent = v) }
    fun modelId(v: String) { state = state.copy(modelId = v) }
    fun selectProfile(id: String) { state = state.copy(selected = id) }
    fun toggleBeat(v: Boolean) { state = state.copy(useBeat = v) }
    fun normalize(v: Boolean) { state = state.copy(normalize = v) }

    fun preset(name: String) {
        state = when (name) {
            "صدى الأعراس" -> state.copy(preset = name, reverb = 0.7f, delay = 0.25f, chorus = 2f)
            "استوديو دافئ" -> state.copy(preset = name, reverb = 0.3f, delay = 0.1f, chorus = 0f, low = 1f)
            "صوت خام" -> state.copy(preset = name, reverb = 0f, delay = 0f, chorus = 0f, low = 0f, mid = 0f, high = 0f)
            else -> state.copy(preset = name)
        }
    }

    fun mix(balance: Float? = null, pitch: Float? = null, chorus: Float? = null, reverb: Float? = null, delay: Float? = null, low: Float? = null, mid: Float? = null, high: Float? = null) {
        state = state.copy(
            balance = balance ?: state.balance,
            pitch = pitch ?: state.pitch,
            chorus = chorus ?: state.chorus,
            reverb = reverb ?: state.reverb,
            delay = delay ?: state.delay,
            low = low ?: state.low,
            mid = mid ?: state.mid,
            high = high ?: state.high
        )
    }

    private fun base(): String {
        val raw = state.endpoint.trim().trimEnd('/')
        require(raw.isNotBlank()) { "أدخل عنوان API الأساسي أولاً." }
        val parsed = URL(raw)
        val secure = parsed.protocol.equals("https", ignoreCase = true)
        val local = parsed.protocol.equals("http", ignoreCase = true) && (parsed.host == "localhost" || parsed.host == "127.0.0.1" || parsed.host == "::1")
        require(secure || local) { "استخدم HTTPS للخادم البعيد؛ HTTP مسموح فقط على الجهاز المحلي." }
        return raw
    }

    private fun request(path: String, method: String = "GET", body: JSONObject? = null): HttpURLConnection {
        val c = (URL(base() + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method; connectTimeout = 20000; readTimeout = 120000
            setRequestProperty("Accept", "application/json")
            if (state.apiKey.isNotBlank()) setRequestProperty("X-API-Key", state.apiKey.trim())
        }
        if (body != null) {
            c.doOutput = true; c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        }
        if (c.responseCode !in 200..299) {
            val code = c.responseCode
            val detail = try { c.errorStream?.bufferedReader()?.use { it.readText() } } catch (_: Exception) { null }
            c.disconnect(); error("الخادم أعاد HTTP $code${detail?.take(300)?.let { ": $it" } ?: ""}")
        }
        return c
    }

    private fun json(path: String, method: String = "GET", body: JSONObject? = null) =
        request(path, method, body).let { c -> try { JSONObject(c.inputStream.bufferedReader().use { it.readText() }) } finally { c.disconnect() } }

    private fun download(path: String, destination: File) {
        val conn = (URL(base() + path).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"; connectTimeout = 20000; readTimeout = 180000
            setRequestProperty("Accept", "audio/wav")
            if (state.apiKey.isNotBlank()) setRequestProperty("X-API-Key", state.apiKey.trim())
        }
        try {
            if (conn.responseCode !in 200..299) {
                val code = conn.responseCode
                val detail = try { conn.errorStream?.bufferedReader()?.use { it.readText() } } catch (_: Exception) { null }
                error("تعذر تنزيل معاينة التحويل HTTP $code${detail?.take(300)?.let { ": $it" } ?: ""}")
            }
            conn.inputStream.use { input -> destination.outputStream().use { output -> input.copyTo(output) } }
            require(destination.length() > 44L) { "ملف المعاينة المحمّل فارغ أو غير صالح." }
        } catch (e: Exception) {
            destination.delete()
            throw e
        } finally { conn.disconnect() }
    }

    private fun upload(uri: Uri, path: String): JSONObject {
        val ctx = appContext ?: error("تعذر الوصول إلى التطبيق")
        val boundary = "----SongStudio${System.currentTimeMillis()}"
        val displayName = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        } ?: uri.lastPathSegment?.substringAfterLast('/') ?: "audio.wav"
        val extension = displayName.substringAfterLast('.', "wav").lowercase(Locale.ROOT).takeIf { it in setOf("wav", "flac", "mp3", "ogg", "m4a", "aac", "opus") }
            ?: error("صيغة الملف الصوتي غير مدعومة؛ اختر WAV أو FLAC أو MP3 أو M4A أو OGG أو AAC أو OPUS.")
        val contentType = ctx.contentResolver.getType(uri) ?: when (extension) {
            "wav" -> "audio/wav"; "flac" -> "audio/flac"; "mp3" -> "audio/mpeg"; "m4a" -> "audio/mp4"; else -> "audio/$extension"
        }
        val conn = (URL(base() + path).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; connectTimeout = 20000; readTimeout = 180000; doOutput = true
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            setRequestProperty("Accept", "application/json")
            if (state.apiKey.isNotBlank()) setRequestProperty("X-API-Key", state.apiKey.trim())
        }
        val input = ctx.contentResolver.openInputStream(uri) ?: error("تعذر فتح الملف")
        val bytes = input.readBytes(); input.close()
        conn.outputStream.use { out ->
            out.write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"upload.$extension\"\r\nContent-Type: $contentType\r\n\r\n".toByteArray())
            out.write(bytes); out.write("\r\n--$boundary--\r\n".toByteArray())
        }
        if (conn.responseCode !in 200..299) {
            val code = conn.responseCode
            val detail = try { conn.errorStream?.bufferedReader()?.use { it.readText() } } catch (_: Exception) { null }
            conn.disconnect()
            error("فشل الرفع HTTP $code${detail?.take(300)?.let { ": $it" } ?: ""}")
        }
        val text = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()
        return JSONObject(text)
    }

    private fun runTask(message: String, work: suspend () -> Unit) {
        if (state.busy) return
        state = state.copy(busy = true, status = message)
        viewModelScope.launch {
            try { work() } catch (e: Exception) { state = state.copy(status = "تعذر إكمال العملية: ${e.message ?: "خطأ غير معروف"}") }
            finally { state = state.copy(busy = false) }
        }
    }

    fun playPreview(useConverted: Boolean) {
        val file = if (useConverted) convertedPreviewFile else recordingFile
        if (file == null || !file.isFile || file.length() <= 44L) {
            return fail(if (useConverted) "معاينة الصوت المحوّل غير متاحة؛ تحقق من اكتمال التحويل وتنزيل الناتج." else "سجّل مقطعًا أولًا للمعاينة.")
        }
        stopPreview()
        state = state.copy(previewIsConverted = useConverted, previewLoading = true, previewPosition = 0, previewDuration = 0)
        try {
            val player = MediaPlayer()
            previewPlayer = player
            player.setAudioAttributes(AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            player.setDataSource(file.absolutePath)
            player.setOnPreparedListener { prepared ->
                if (previewPlayer !== prepared) return@setOnPreparedListener
                prepared.start()
                state = state.copy(previewPlaying = true, previewLoading = false, previewDuration = prepared.duration, previewPosition = 0,
                    status = if (useConverted) "تُشغّل معاينة الصوت بعد التحويل." else "تُشغّل معاينة التسجيل الخام.")
                trackPreviewProgress(prepared)
            }
            player.setOnCompletionListener { completed ->
                if (previewPlayer === completed) {
                    previewProgressJob?.cancel()
                    state = state.copy(previewPlaying = false, previewLoading = false, previewPosition = 0)
                }
            }
            player.setOnErrorListener { failed, _, _ ->
                if (previewPlayer === failed) {
                    stopPreview()
                    fail("تعذر تشغيل ملف المعاينة.")
                }
                true
            }
            player.prepareAsync()
        } catch (e: Exception) {
            stopPreview()
            fail("تعذر تشغيل المعاينة: ${e.message ?: "خطأ غير معروف"}")
        }
    }

    fun pausePreview() {
        try {
            previewPlayer?.let { player ->
                if (player.isPlaying) player.pause()
                state = state.copy(previewPlaying = false, previewPosition = player.currentPosition)
                previewProgressJob?.cancel()
            }
        } catch (_: Exception) { stopPreview() }
    }

    fun resumePreview() {
        try {
            previewPlayer?.let { player ->
                if (state.previewDuration > 0 && state.previewPosition >= state.previewDuration) player.seekTo(0)
                if (!player.isPlaying) player.start()
                state = state.copy(previewPlaying = true, previewPosition = player.currentPosition)
                trackPreviewProgress(player)
            } ?: playPreview(state.previewIsConverted)
        } catch (e: Exception) { fail("تعذر استئناف المعاينة: ${e.message ?: "خطأ غير معروف"}") }
    }

    fun stopPreview() {
        previewProgressJob?.cancel()
        previewProgressJob = null
        try { previewPlayer?.stop() } catch (_: Exception) {}
        try { previewPlayer?.release() } catch (_: Exception) {}
        previewPlayer = null
        state = state.copy(previewPlaying = false, previewLoading = false, previewPosition = 0, previewDuration = 0)
    }

    fun seekPreview(positionMs: Int) {
        try {
            val player = previewPlayer ?: return
            val target = positionMs.coerceIn(0, state.previewDuration)
            player.seekTo(target)
            state = state.copy(previewPosition = target)
        } catch (_: Exception) {}
    }

    private fun trackPreviewProgress(player: MediaPlayer) {
        previewProgressJob?.cancel()
        previewProgressJob = viewModelScope.launch {
            while (previewPlayer === player && player.isPlaying) {
                state = state.copy(previewPosition = player.currentPosition)
                delay(200)
            }
        }
    }

    private fun fail(text: String) { state = state.copy(status = text) }
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    fun refreshProfiles() {
        runTask("جارٍ تحديث الملفات...") {
            try {
                val list = withContext(Dispatchers.IO) { json("/profiles").optJSONArray("profiles") ?: JSONArray() }
                val models = withContext(Dispatchers.IO) { json("/models").optJSONArray("rvc_models") ?: JSONArray() }
                val ps = (0 until list.length()).mapNotNull { i ->
                    list.optJSONObject(i)?.let { Profile(it.optString("profile_id", it.optString("id")), it.optString("name"), it.optString("kind", it.optString("model_id"))) }
                        ?.takeIf { it.id.isNotBlank() }
                }
                val ms = (0 until models.length()).mapNotNull { models.optString(it).takeIf(String::isNotBlank) }
                val selected = state.selected.takeIf { id -> ps.any { it.id == id } } ?: ps.singleOrNull()?.id.orEmpty()
                state = state.copy(profiles = ps, rvcModels = ms, selected = selected, status = if (selected.isNotBlank()) "تم تحديث الملفات؛ الصوت المحدد: ${ps.first { it.id == selected }.name}." else "تم تحديث الملفات؛ اختر الصوت المطلوب من القائمة.")
            } catch (e: Exception) { state = state.copy(status = "تعذر تحميل الملفات الشخصية أو النماذج: ${e.message}") }
        }
    }

    fun uploadReference() {
        val uri = state.reference ?: return fail("اختر ملفًا مرجعيًا أولًا.")
        runTask("جارٍ رفع المرجع وإنشاء جلسة...") {
            val result = withContext(Dispatchers.IO) { upload(uri, "/upload") }
            val id = result.optString("session_id"); require(id.isNotBlank()) { "لم يُرجع الخادم session_id." }
            state = state.copy(session = id, status = "اكتمل رفع المرجع. جارٍ عزل الغناء...")
            try {
                withContext(Dispatchers.IO) { json("/isolate", "POST", JSONObject().put("session_id", id)) }
                state = state.copy(vocalsReady = true, status = "تم عزل الغناء. أضف اسمًا وموافقة لإنشاء ملفك.")
                runCatching { withContext(Dispatchers.IO) { json("/analyze?session_id=${enc(id)}") } }.onSuccess { a ->
                    state = state.copy(status = "عُزل الغناء. تقدير BPM: ${a.optString("bpm_estimate", "غير متاح")}؛ الطبقة الأساسية: ${a.optString("pitch_median_hz", "غير متاحة")} Hz.")
                }
            } catch (e: Exception) { state = state.copy(status = "تعذر العزل (${e.message}). يمكنك استيراد ملف غناء منفصل أدناه، ثم إنشاء الملف الشخصي.") }
        }
    }

    fun uploadVocals() {
        val uri = state.vocals ?: return fail("اختر ملف الغناء أولًا.")
        val id = state.session.ifBlank { return fail("ارفع الملف المرجعي لإنشاء جلسة أولًا.") }
        runTask("جارٍ رفع ملف الغناء البديل...") {
            withContext(Dispatchers.IO) { upload(uri, "/upload-vocals?session_id=${enc(id)}") }
            state = state.copy(vocalsReady = true, status = "تم رفع ملف الغناء البديل.")
        }
    }

    fun createProfile() {
        val s = state
        if (s.session.isBlank()) return fail("ارفع المرجع وأنشئ جلسة أولًا.")
        if (!s.vocalsReady) return fail("يجب نجاح عزل الغناء أو رفع ملف غناء بديل أولًا.")
        if (s.name.trim().isBlank()) return fail("أدخل اسم عرض عربيًا.")
        if (!s.consent) return fail("يلزم تأكيد الموافقة قبل إنشاء الملف الشخصي.")
        runTask("جارٍ إنشاء الملف الشخصي عبر الخادم...") {
            val payload = JSONObject().put("session_id", s.session).put("name", s.name.trim()).put("consent_confirmed", true)
            if (s.modelId.isNotBlank()) payload.put("model_id", s.modelId.trim())
            val j = withContext(Dispatchers.IO) { json("/profiles", "POST", payload) }
            val id = j.optString("profile_id", j.optString("id")); require(id.isNotBlank()) { "لم يُرجع الخادم profile_id أو id." }
            val profile = Profile(id, j.optString("name", s.name), j.optString("kind", ""))
            selectProfile(id); state = state.copy(profiles = (state.profiles.filterNot { it.id == id } + profile), status = "تم إنشاء الملف الشخصي على الخادم: ${profile.name} (${profile.kind}).")
        }
    }

    fun deleteProfile(id: String) {
        runTask("جارٍ حذف الملف الشخصي...") {
            withContext(Dispatchers.IO) { val c = request("/profiles/${enc(id)}", "DELETE"); c.disconnect() }
            state = state.copy(profiles = state.profiles.filterNot { it.id == id }, selected = if (state.selected == id) "" else state.selected, status = "تم حذف الملف الشخصي.")
        }
    }

    fun startRecording(context: Context, granted: Boolean) {
        if (!granted) return fail("يلزم السماح باستخدام الميكروفون.")
        if (state.recording) return
        try {
            stopPreview()
            convertedPreviewFile?.delete()
            convertedPreviewFile = null
            state = state.copy(converted = "", convertedPreviewReady = false, lastConversionError = "", takeReady = false, previewIsConverted = false)
            val rate = 48000
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            require(min > 0) { "تعذر تهيئة جهاز الصوت" }
            val f = File(context.cacheDir, "take_${System.currentTimeMillis()}.wav")
            val ar = AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 8192))
            recorder = ar
            echo = if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(ar.audioSessionId)?.apply { enabled = true } else null
            recordingFile = f; shouldRecord = true; ar.startRecording()
            if (state.useBeat) state.beat?.let { startBackingTrack(context, it) }
            audioThread = Thread { writeWav(ar, f, rate) }.also { it.start() }
            state = state.copy(recording = true, status = if (state.useBeat) "جارٍ التسجيل 48 kHz مع تشغيل المسار المحدد؛ استخدم سماعات لتجنب التسرب." else "جارٍ التسجيل بصيغة WAV أحادي 48 kHz.")
        } catch (e: Exception) { release(); fail("تعذر بدء التسجيل: ${e.message}") }
    }

    private fun startBackingTrack(context: Context, uri: Uri) {
        try { backingPlayer = MediaPlayer().apply { setDataSource(context, uri); setAudioAttributes(AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()); prepare(); start() } } catch (_: Exception) {}
    }

    private fun writeWav(ar: AudioRecord, f: File, rate: Int) {
        val pcm = File(f.parent, f.name + ".pcm")
        pcm.outputStream().use { out ->
            val buf = ByteArray(8192)
            while (shouldRecord) { val r = ar.read(buf, 0, buf.size); if (r > 0) out.write(buf, 0, r) }
        }
        val pcmBytes = pcm.readBytes(); pcm.delete()
        FileOutputStream(f).use { out ->
            val dataLen = pcmBytes.size; val total = 36 + dataLen
            fun wInt(v: Int) { out.write(v and 0xFF); out.write(v shr 8 and 0xFF); out.write(v shr 16 and 0xFF); out.write(v shr 24 and 0xFF) }
            fun wShort(v: Int) { out.write(v and 0xFF); out.write(v shr 8 and 0xFF) }
            out.write("RIFF".toByteArray()); wInt(total); out.write("WAVE".toByteArray()); out.write("fmt ".toByteArray()); wInt(16); wShort(1); wShort(1); wInt(rate); wInt(rate * 2); wShort(2); wShort(16); out.write("data".toByteArray()); wInt(dataLen); out.write(pcmBytes)
        }
    }

    fun stopRecording() {
        if (!state.recording) return
        shouldRecord = false
        try { audioThread?.join(2000) } catch (_: Exception) {}
        release(); state = state.copy(recording = false, takeReady = true, status = "اكتمل التسجيل. جارٍ رفعه ثم طلب التحويل...")
        uploadAndConvert()
    }

    private fun release() {
        try { echo?.release() } catch (_: Exception) {}
        try { recorder?.release() } catch (_: Exception) {}
        try { backingPlayer?.stop() } catch (_: Exception) {}
        try { backingPlayer?.release() } catch (_: Exception) {}
        backingPlayer = null; echo = null; recorder = null
    }

    private fun uploadAndConvert() {
        val f = recordingFile ?: return fail("ملف التسجيل غير موجود.")
        val profile = state.profiles.firstOrNull { it.id == state.selected }?.id
            ?: state.profiles.singleOrNull()?.id
        if (profile.isNullOrBlank()) {
            val reason = if (state.profiles.isEmpty()) "لم تُحمّل ملفات الأصوات من الخادم؛ اضغط «تحديث» ثم أعد المحاولة." else "اختر صوت الفنان المطلوب من قائمة ملفات الخادم ثم أعد المحاولة."
            state = state.copy(lastConversionError = reason, status = reason)
            return
        }
        if (state.selected != profile) state = state.copy(selected = profile)
        runTask("جارٍ رفع التسجيل وطلب التحويل...") {
            try {
                val s = state
                val sess = withContext(Dispatchers.IO) { upload(Uri.fromFile(f), "/upload") }.optString("session_id")
                require(sess.isNotBlank()) { "لم يُرجع الخادم session_id للتسجيل." }
                if (s.useBeat) s.beat?.let { withContext(Dispatchers.IO) { upload(it, "/upload-instrumental?session_id=${enc(sess)}") } }
                // يطبق ضبط الطبقة مرة واحدة في مرحلة المازج، لا مرتين في التحويل والرندر.
                val result = withContext(Dispatchers.IO) { json("/convert", "POST", JSONObject().put("session_id", sess).put("profile_id", profile).put("pitch_semitones", 0).put("consent_confirmed", true)) }
                val file = result.optString("file")
                require(file.isNotBlank()) { "استجابة التحويل لا تحتوي اسم ملف صالحًا للتنزيل." }
                val convertedPath = "/files/${enc(sess)}/${enc(file)}"
                val cacheFile = File(appContext?.cacheDir ?: f.parentFile!!, "converted_${sess}.wav")
                val previewReady = try {
                    withContext(Dispatchers.IO) { download(convertedPath, cacheFile) }
                    convertedPreviewFile = cacheFile
                    true
                } catch (_: Exception) {
                    cacheFile.delete()
                    convertedPreviewFile = null
                    false
                }
                state = state.copy(session = sess, converted = convertedPath, convertedPreviewReady = previewReady, lastConversionError = "",
                    status = if (previewReady) "اكتمل تحويل التسجيل باستخدام الملف المحدد. يمكنك معاينة الخام والمحوّل قبل تطبيق المازج." else "اكتمل التحويل السحابي، لكن تعذر تنزيل ملف المعاينة؛ ما زال بإمكانك تصدير المزيج من الخادم.")
            } catch (e: Exception) {
                val reason = e.message ?: "خطأ غير معروف"
                state = state.copy(converted = "", convertedPreviewReady = false, lastConversionError = reason,
                    status = "تعذر التحويل السحابي: $reason. يمكنك معاينة التسجيل الخام وتصديره جافًا فقط؛ لم تُطبق عليه مؤثرات أو بيانات الملف الصوتي.")
            }
        }
    }

    fun retryConversion() {
        if (!state.takeReady || state.recording) return fail("سجّل مقطعًا وأوقف التسجيل أولًا لإعادة التحويل.")
        uploadAndConvert()
    }

    fun render(context: Context) {
        val converted = state.converted
        if (converted.isBlank()) return fail("لا يوجد ناتج تحويل صالح لتطبيق المازج؛ أعد محاولة التحويل أو اختر حفظ التسجيل الخام فقط.")
        runTask("جارٍ تطبيق المازج السحابي...") {
            val s = state
            val voices = s.chorus.toInt().let { if (it < 2) 0 else it.coerceAtMost(6) }
            val body = JSONObject().put("session_id", s.session).put("input_file", "converted").put("pitch_semitones", s.pitch.toInt()).put("reverb", s.reverb).put("delay", s.delay).put("chorus_voices", voices).put("low_db", s.low).put("mid_db", s.mid).put("high_db", s.high).put("normalize", s.normalize).put("instrumental_enabled", s.useBeat).put("music_gain", s.balance).put("format", "wav")
            val bytes = withContext(Dispatchers.IO) { val c = request("/render", "POST", body); try { c.inputStream.use { it.readBytes() } } finally { c.disconnect() } }
            require(bytes.size > 44) { "استجابة الرندر فارغة أو غير صالحة." }
            val saved = withContext(Dispatchers.IO) { save(context, bytes, "songstudio_${System.currentTimeMillis()}.wav", "audio/wav") }
            state = state.copy(status = "تم حفظ المزيج المحوّل والمؤثرات في مجلد الموسيقى باسم: $saved")
        }
    }

    fun exportRaw(context: Context) = localExport(context)

    private fun localExport(context: Context) {
        val file = recordingFile ?: return fail("سجّل مقطعًا أولًا.")
        runTask("جارٍ حفظ التسجيل الخام محليًا دون تحويل...") {
            val bytes = withContext(Dispatchers.IO) { file.readBytes() }
            val saved = withContext(Dispatchers.IO) { save(context, bytes, "songstudio_dry_${System.currentTimeMillis()}.wav", "audio/wav") }
            val reason = state.lastConversionError.takeIf(String::isNotBlank)?.let { "سبب تعذر التحويل: $it. " }.orEmpty()
            state = state.copy(status = "${reason}حُفظ التسجيل الخام فقط في مجلد الموسيقى، داخل مجلد استوديو الأغاني، باسم «$saved». لم يُطبق تحويل الملف الصوتي أو أي مؤثرات.")
        }
    }

    private fun save(ctx: Context, bytes: ByteArray, name: String, mime: String): String {
        val relativePath = Environment.DIRECTORY_MUSIC + "/SongStudio"
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, name)
            put(MediaStore.Audio.Media.MIME_TYPE, mime)
            put(MediaStore.Audio.Media.RELATIVE_PATH, relativePath)
        }
        val uri = ctx.contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values) ?: error("تعذر إنشاء ملف في MediaStore")
        try { ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: error("تعذرت كتابة الملف"); return name }
        catch (e: Exception) { ctx.contentResolver.delete(uri, null, null); throw e }
    }

    override fun onCleared() { shouldRecord = false; release(); stopPreview(); super.onCleared() }
}
 // ================= الألوان =================
private val StudioDark = Color(0xFF0B0714)
private val StudioCard = Color(0xFF1A102E)
private val StudioPurple = Color(0xFF7C3AED)
private val StudioPink = Color(0xFFEC4899)
private val StudioGold = Color(0xFFD4AF6A)
private val StudioRed = Color(0xFFEF4444)

// ================= النشاط =================
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.layoutDirection = android.view.View.LAYOUT_DIRECTION_RTL
        setContent { MaterialTheme { Surface(Modifier.fillMaxSize()) { Screen() } } }
    }
}

// ================= الواجهة الاحترافية =================
@Composable
private fun Screen(vm: StudioViewModel = viewModel()) {
    val ctx = LocalContext.current
    val ui = vm.state
    LaunchedEffect(Unit) { vm.initialize(ctx) }
    val ref = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let { u -> runCatching { ctx.contentResolver.takePersistableUriPermission(u, 1) }; vm.reference(u) } }
    val vocal = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::vocals) }
    val beat = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::beat) }
    val mic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { vm.startRecording(ctx, it) }

    val step = when { ui.takeReady -> 4; ui.recording -> 3; ui.profiles.isNotEmpty() -> 2; else -> 1 }

    Column(Modifier.fillMaxSize().background(StudioDark).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        StudioHeader(step = step)

        StudioSection(title = "الخادم والملف الصوتي", icon = "☁️") {
            StudioTextField(ui.endpoint, vm::endpoint, "عنوان API الأساسي", "https://example.com")
            StudioTextField(ui.apiKey, vm::apiKey, "مفتاح API", "••••••••", isPassword = true)
            Text("يُرسل المفتاح في ترويسة آمنة ولا يُحفظ بعد الجلسة. استخدم HTTPS.", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
            FilePickerRow(label = ui.reference?.lastPathSegment ?: "لم يتم اختيار ملف مرجعي", buttonText = "اختيار المرجع", onClick = { ref.launch(arrayOf("audio/*")) })
            Button(onClick = vm::uploadReference, enabled = !ui.busy && ui.reference != null, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = StudioPurple)) { Text("رفع المرجع وعزل الغناء") }
            Text("أو استورد ملف الغناء منفصلاً:", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
            FilePickerRow(label = ui.vocals?.lastPathSegment ?: "لا يوجد ملف غناء", buttonText = "استيراد غناء", onClick = { vocal.launch(arrayOf("audio/*")) })
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("ملفات الخادم", Modifier.weight(1f), fontWeight = FontWeight.Bold, color = Color.White)
                TextButton(onClick = vm::refreshProfiles) { Text("تحديث", color = StudioPink) }
            }
            if (ui.profiles.isEmpty()) Text("لا توجد ملفات محملة؛ حدّث القائمة عند اتصال الخادم.", color = Color.Gray, style = MaterialTheme.typography.bodySmall)
            else Text(if (ui.selected.isNotBlank()) "الصوت المحدد للتحويل: ${ui.profiles.firstOrNull { it.id == ui.selected }?.name ?: "غير معروف"}" else "اضغط على اسم الفنان لاختياره للتحويل.", color = StudioGold, style = MaterialTheme.typography.bodySmall)
            ui.profiles.forEach { p ->
                Row(Modifier.fillMaxWidth().clickable { vm.selectProfile(p.id) }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(ui.selected == p.id, { vm.selectProfile(p.id) }, colors = RadioButtonDefaults.colors(selectedColor = StudioPink))
                    Column(Modifier.weight(1f)) { Text(p.name, color = Color.White); Text("${p.kind} · ${p.id}", style = MaterialTheme.typography.bodySmall, color = Color.Gray) }
                    TextButton(onClick = { vm.deleteProfile(p.id) }) { Text("حذف", color = Color.Red) }
                }
            }
        }

        StudioSection(title = "إنشاء الملف الشخصي", icon = "👤") {
            StudioTextField(ui.name, vm::name, "اسم الملف", "مثال: صوتي")
            if (ui.rvcModels.isNotEmpty()) {
                Text("نموذج الصوت:", fontWeight = FontWeight.Bold, color = Color.White)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ui.rvcModels.forEach { m ->
                        FilterChip(
                            selected = ui.modelId == m,
                            onClick = { vm.modelId(m) },
                            label = { Text(m) },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = StudioPurple,
                                selectedLabelColor = Color.White
                            )
                        )
                    }
                }
            } else Text("لا يوجد نموذج RVC (.pth) مهيأ على الخادم؛ التسجيل المرجعي هنا لا ينشئ نموذج التحويل وحده.", style = MaterialTheme.typography.bodySmall, color = StudioGold)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(ui.consent, vm::consent, colors = CheckboxDefaults.colors(checkedColor = StudioPink))
                Spacer(Modifier.width(8.dp))
                Text("أوافق على استخدام صوتي لإنشاء الملف", color = Color.White)
            }
            Button(
                onClick = vm::uploadVocals,
                enabled = !ui.busy && ui.vocals != null && ui.session.isNotBlank(),
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = StudioPurple)
            ) { Text("رفع ملف الغناء البديل") }
            Button(
                onClick = vm::createProfile,
                enabled = !ui.busy && ui.vocalsReady && ui.name.isNotBlank() && ui.consent,
                modifier = Modifier.fillMaxWidth().height(56.dp),
                colors = ButtonDefaults.buttonColors(containerColor = StudioGold, contentColor = Color.Black)
            ) { Text("إنشاء الملف الشخصي", fontWeight = FontWeight.Bold) }
            Text(
                "بعد العزل أو رفع الغناء البديل، أدخل الاسم ووافق ثم أنشئ الملف ليظهر في القائمة بالأعلى.",
                style = MaterialTheme.typography.bodySmall, color = Color.Gray
            )
        }

        StudioSection(title = "التسجيل", icon = "🎙️") {
            RecordingWaveform(isRecording = ui.recording)
            OutlinedTextField(ui.lyrics, vm::lyrics, label = { Text("ملقّن الكلمات المشكّلة") }, placeholder = { Text("اكتب أبياتك هنا لقراءتها أثناء الأداء") }, modifier = Modifier.fillMaxWidth(), minLines = 3, colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = StudioPink, unfocusedBorderColor = Color.Gray, focusedLabelColor = Color.White, unfocusedLabelColor = Color.Gray, focusedTextColor = Color.White, unfocusedTextColor = Color.White))
            if (ui.recording) {
                Button(onClick = vm::stopRecording, modifier = Modifier.fillMaxWidth().height(56.dp), colors = ButtonDefaults.buttonColors(containerColor = StudioRed)) { Text("⏹ إيقاف التسجيل والرفع", fontWeight = FontWeight.Bold) }
            } else {
                Button(onClick = { if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) vm.startRecording(ctx, true) else mic.launch(Manifest.permission.RECORD_AUDIO) }, enabled = !ui.busy, modifier = Modifier.fillMaxWidth().height(56.dp), colors = ButtonDefaults.buttonColors(containerColor = StudioRed)) { Text("● بدء التسجيل  •  WAV 48kHz", fontWeight = FontWeight.Bold) }
            }
            Text("تسجيل أحادي WAV بمعدل 48 kHz؛ عند الإيقاف يبدأ الرفع ثم التحويل تلقائياً.", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
            if (ui.takeReady && ui.converted.isBlank()) {
                Button(
                    onClick = vm::retryConversion,
                    enabled = !ui.busy && !ui.recording && ui.selected.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = StudioPurple)
                ) { Text("إعادة تحويل التسجيل الحالي بالصوت المحدد") }
            }
        }

        StudioSection(title = "المعاينة قبل التصدير", icon = "🎧") {
            Text("استمع إلى التسجيل الخام ثم إلى ناتج التحويل السحابي قبل حفظ المزيج.", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                FilterChip(
                    selected = !ui.previewIsConverted,
                    onClick = { vm.playPreview(false) },
                    enabled = ui.takeReady && !ui.recording && !ui.busy,
                    label = { Text("🎙️ التسجيل الخام") },
                    colors = FilterChipDefaults.filterChipColors(selectedContainerColor = StudioGold, selectedLabelColor = Color.Black),
                    modifier = Modifier.weight(1f)
                )
                FilterChip(
                    selected = ui.previewIsConverted,
                    onClick = { vm.playPreview(true) },
                    enabled = ui.takeReady && ui.convertedPreviewReady && !ui.recording && !ui.busy,
                    label = { Text("✨ الصوت المحوّل") },
                    colors = FilterChipDefaults.filterChipColors(selectedContainerColor = StudioPurple, selectedLabelColor = Color.White),
                    modifier = Modifier.weight(1f)
                )
            }
            PreviewPlayerCard(
                isPlaying = ui.previewPlaying,
                isLoading = ui.previewLoading,
                isConverted = ui.previewIsConverted,
                position = ui.previewPosition,
                duration = ui.previewDuration,
                canPreview = ui.takeReady && !ui.recording && !ui.busy && (!ui.previewIsConverted || ui.convertedPreviewReady),
                onPlayPause = {
                    if (ui.previewPlaying) vm.pausePreview()
                    else if (ui.previewDuration > 0) vm.resumePreview()
                    else vm.playPreview(ui.previewIsConverted)
                },
                onStop = vm::stopPreview,
                onSeek = vm::seekPreview
            )
            Text(
                if (ui.convertedPreviewReady) "المعاينة المحوّلة هي ناتج التحويل الصوتي؛ تُطبّق إعدادات المازج عند الحفظ." else "ستتاح معاينة الصوت المحوّل بعد نجاح التحويل وتنزيل الناتج. إذا تعذر التحويل، يظل الخام قابلًا للاستماع والتصدير فقط.",
                style = MaterialTheme.typography.bodySmall, color = Color.LightGray
            )
        }

        StudioSection(title = "المازج والتصدير", icon = "🎛️") {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("صدى الأعراس", "استوديو دافئ", "صوت خام").forEach { name ->
                    FilterChip(selected = ui.preset == name, onClick = { vm.preset(name) }, label = { Text(name) }, colors = FilterChipDefaults.filterChipColors(selectedContainerColor = StudioPurple, selectedLabelColor = Color.White))
                }
            }
            FilePickerRow(label = "المسار الخلفي: ${ui.beat?.lastPathSegment ?: "لا يوجد"}", buttonText = "اختيار موسيقى", onClick = { beat.launch(arrayOf("audio/*")) })
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(ui.useBeat, vm::toggleBeat, colors = SwitchDefaults.colors(checkedThumbColor = StudioPink))
                Spacer(Modifier.width(8.dp)); Text("استخدام الموسيقى المختارة", color = Color.White)
            }
            Text("معادل الصوت EQ", fontWeight = FontWeight.Bold, color = Color.White)
            MixSliderPro("منخفض", ui.low, -12f, 12f, "dB") { vm.mix(low = it) }
            MixSliderPro("متوسط", ui.mid, -12f, 12f, "dB") { vm.mix(mid = it) }
            MixSliderPro("عالٍ", ui.high, -12f, 12f, "dB") { vm.mix(high = it) }
            Text("المؤثرات", fontWeight = FontWeight.Bold, color = Color.White)
            MixSliderPro("موازنة الصوت / الموسيقى", ui.balance) { vm.mix(balance = it) }
            MixSliderPro("درجة الصوت (نصف نغمة)", ui.pitch, -12f, 12f) { vm.mix(pitch = it) }
            MixSliderPro("الجوقة (0 لإيقافها)", ui.chorus, 0f, 6f) { vm.mix(chorus = it) }
            MixSliderPro("الصدى", ui.reverb, 0f, 1f) { vm.mix(reverb = it) }
            MixSliderPro("تأخير", ui.delay, 0f, 1f) { vm.mix(delay = it) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(ui.normalize, vm::normalize, colors = CheckboxDefaults.colors(checkedColor = StudioPink))
                Text("تطبيع مستوى الصوت", color = Color.White)
            }
            Text("إذا لم يتوفر النموذج أو فشل التحويل، يُوضح التطبيق ذلك ويتيح تصديراً جافاً للتسجيل فقط.", style = MaterialTheme.typography.bodySmall, color = Color.Gray)
            if (ui.converted.isNotBlank()) {
                Button(onClick = { vm.render(ctx) }, enabled = !ui.busy && !ui.recording && ui.takeReady, modifier = Modifier.fillMaxWidth().height(60.dp), colors = ButtonDefaults.buttonColors(containerColor = StudioGold, contentColor = Color.Black)) { Text("⬇ تطبيق المازج على الصوت المحوّل وحفظ WAV", fontWeight = FontWeight.ExtraBold, fontSize = 16.sp) }
            } else if (ui.takeReady) {
                Button(onClick = { vm.exportRaw(ctx) }, enabled = !ui.busy && !ui.recording, modifier = Modifier.fillMaxWidth().height(60.dp), colors = ButtonDefaults.buttonColors(containerColor = StudioGold, contentColor = Color.Black)) { Text("حفظ التسجيل الخام فقط دون تحويل أو مؤثرات", fontWeight = FontWeight.Bold) }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = StudioCard), shape = RoundedCornerShape(16.dp)) {
            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (ui.busy) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = StudioPink)
                Text(ui.status, color = Color.White)
            }
        }
    }
}

@Composable
private fun StudioHeader(step: Int) {
    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Brush.horizontalGradient(listOf(StudioPurple, StudioPink))).padding(20.dp)) {
        Column {
            Text("استوديو الصوت", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.ExtraBold, color = Color.White)
            Text("معالجة الأغاني والموسيقى", style = MaterialTheme.typography.bodyMedium, color = Color.White.copy(0.85f))
            Spacer(Modifier.height(14.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                listOf("الخادم", "الملف", "التسجيل", "المازج").forEachIndexed { i, label ->
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(Modifier.size(32.dp).clip(CircleShape).background(if (i + 1 <= step) Color.White else Color.White.copy(0.25f)), contentAlignment = Alignment.Center) {
                            Text("${i + 1}", color = if (i + 1 <= step) StudioPurple else Color.White, fontWeight = FontWeight.Bold)
                        }
                        Text(label, color = Color.White, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun StudioSection(title: String, icon: String, content: @Composable ColumnScope.() -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = StudioCard), shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("$icon  $title", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = Color.White)
            content()
        }
    }
}

@Composable
private fun StudioTextField(value: String, onChange: (String) -> Unit, label: String, placeholder: String, isPassword: Boolean = false) {
    OutlinedTextField(
        value = value, onValueChange = onChange,
        label = { Text(label) }, placeholder = { Text(placeholder) },
        singleLine = true, modifier = Modifier.fillMaxWidth(),
        visualTransformation = if (isPassword) PasswordVisualTransformation() else VisualTransformation.None,
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = StudioPink, unfocusedBorderColor = Color.Gray,
            focusedLabelColor = Color.White, unfocusedLabelColor = Color.Gray,
            focusedTextColor = Color.White, unfocusedTextColor = Color.White,
            focusedPlaceholderColor = Color.Gray, unfocusedPlaceholderColor = Color.Gray
        )
    )
}

@Composable
private fun FilePickerRow(label: String, buttonText: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            label,
            Modifier.weight(1f),
            maxLines = 1,
            color = Color.LightGray,
            style = MaterialTheme.typography.bodySmall
        )
        OutlinedButton(onClick = onClick) { Text(buttonText, color = StudioPink) }
    }
}

@Composable
private fun PreviewPlayerCard(
    isPlaying: Boolean,
    isLoading: Boolean,
    isConverted: Boolean,
    position: Int,
    duration: Int,
    canPreview: Boolean,
    onPlayPause: () -> Unit,
    onStop: () -> Unit,
    onSeek: (Int) -> Unit
) {
    Card(colors = CardDefaults.cardColors(containerColor = Color.Black.copy(alpha = 0.35f)), shape = RoundedCornerShape(18.dp)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(if (isConverted) "✨ ناتج التحويل" else "🎙️ التسجيل الخام", color = Color.White, fontWeight = FontWeight.Bold)
                Text(when { isLoading -> "جارٍ التحضير"; isPlaying -> "يعمل الآن"; else -> "متوقف" }, color = if (isPlaying) StudioPink else Color.Gray, style = MaterialTheme.typography.bodySmall)
            }
            val fraction = if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
            Slider(
                value = fraction,
                onValueChange = { onSeek((it * duration).toInt()) },
                enabled = duration > 0 && !isLoading,
                colors = SliderDefaults.colors(thumbColor = StudioPink, activeTrackColor = StudioPurple)
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(formatTime(position), color = Color.Gray, style = MaterialTheme.typography.bodySmall)
                Text(formatTime(duration), color = Color.Gray, style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = onPlayPause,
                    enabled = canPreview && !isLoading,
                    modifier = Modifier.weight(1f).height(52.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = if (isPlaying) StudioGold else StudioRed)
                ) {
                    Text(if (isPlaying) "⏸ إيقاف مؤقت" else "▶ تشغيل", fontWeight = FontWeight.Bold, color = Color.Black)
                }
                OutlinedButton(onClick = onStop, enabled = isPlaying || isLoading || position > 0 || duration > 0, modifier = Modifier.weight(1f).height(52.dp)) {
                    Text("⏹ إيقاف", color = Color.White)
                }
            }
        }
    }
}

private fun formatTime(ms: Int): String {
    val totalSeconds = ms.coerceAtLeast(0) / 1000
    return String.format(Locale.getDefault(), "%02d:%02d", totalSeconds / 60, totalSeconds % 60)
}

@Composable
private fun RecordingWaveform(isRecording: Boolean) {
    Box(
        Modifier.fillMaxWidth().height(90.dp).clip(RoundedCornerShape(16.dp))
            .background(Color.Black.copy(0.5f)),
        contentAlignment = Alignment.Center
    ) {
        Text(
            if (isRecording) "● جارٍ التسجيل...  •  00:00" else "جاهز للتسجيل",
            color = if (isRecording) StudioRed else Color.Gray,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun MixSliderPro(
    label: String,
    value: Float,
    min: Float = 0f,
    max: Float = 1f,
    unit: String = "",
    onChange: (Float) -> Unit
) {
    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, color = Color.White, style = MaterialTheme.typography.bodyMedium)
            Text(
                String.format(Locale.getDefault(), "%.1f%s", value, unit),
                color = StudioPink,
                fontWeight = FontWeight.Bold
            )
        }
        Slider(
            value.coerceIn(min, max),
            onValueChange = onChange,
            valueRange = min..max,
            colors = SliderDefaults.colors(
                thumbColor = StudioPink,
                activeTrackColor = StudioPurple
            )
        )
    }
}
