package com.example.songstudio

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.*
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.*

private data class UiState(
    val reference: Uri? = null, val beat: Uri? = null, val recording: Boolean = false,
    val status: String = "اختر ملفًا صوتيًا للبدء.", val busy: Boolean = false,
    val endpoint: String = "", val lyric: String = "", val preset: String = "متوازن",
    val chorus: Float = 0.15f, val reverb: Float = 0.12f, val eq: Float = 0f, val pitch: Float = 0f,
    val profile: String = ""
)

class StudioViewModel : ViewModel() {
    var state by mutableStateOf(UiState())
        private set
    private var recorder: AudioRecord? = null
    private var echo: AcousticEchoCanceler? = null
    private var audioThread: Thread? = null
    private var recordingFile: File? = null
    @Volatile private var shouldRecord = false

    fun updateEndpoint(value: String) { state = state.copy(endpoint = value) }
    fun updateLyric(value: String) { state = state.copy(lyric = value) }
    fun setReference(uri: Uri) { state = state.copy(reference = uri, status = "تم اختيار الملف المرجعي.") }
    fun setBeat(uri: Uri) { state = state.copy(beat = uri, status = "تم اختيار الإيقاع.") }
    fun setPreset(value: String) { state = state.copy(preset = value) }
    fun setMix(chorus: Float = state.chorus, reverb: Float = state.reverb, eq: Float = state.eq, pitch: Float = state.pitch) {
        state = state.copy(chorus = chorus, reverb = reverb, eq = eq, pitch = pitch)
    }

    fun analyze(context: Context, uri: Uri) {
        state = state.copy(busy = true, status = "جارٍ رفع الصوت وتحليله…")
        kotlinx.coroutines.MainScope().launch {
            try {
                val endpoint = state.endpoint.trim()
                val result = withContext(Dispatchers.IO) {
                    val digest = MessageDigest.getInstance("SHA-256")
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        val buf = ByteArray(8192); var n: Int
                        while (input.read(buf).also { n = it } > 0) digest.update(buf, 0, n)
                    } ?: error("تعذرت قراءة الملف")
                    val fp = digest.digest().joinToString("") { "%02x".format(it) }
                    context.getSharedPreferences("studio", Context.MODE_PRIVATE).edit().putString("profile", fp).apply()
                    if (endpoint.isNotBlank()) upload(context, uri, endpoint)
                    fp
                }
                state = state.copy(profile = result.take(16), busy = false,
                    status = if (endpoint.isBlank()) "حُفظت البصمة محليًا. لم يُنفذ تحليل سحابي: لم يُضبط endpoint." else "اكتمل رفع الملف؛ حُفظت بصمته محليًا. أضف خدمة تحليل متوافقة للحصول على نتائج نموذج.")
            } catch (e: Exception) { state = state.copy(busy = false, status = "تعذر الإكمال: ${e.message ?: "خطأ غير معروف"}") }
        }
    }

    private fun upload(context: Context, uri: Uri, endpoint: String) {
        val boundary = "SongStudio-${System.currentTimeMillis()}"
        val contentType = context.contentResolver.getType(uri) ?: "application/octet-stream"
        val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(contentType)?.lowercase(Locale.ROOT) ?: "wav"
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; connectTimeout = 20000; readTimeout = 60000; doOutput = true
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            setRequestProperty("Accept", "application/json")
        }
        try {
            conn.outputStream.use { output ->
                output.write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"audio.$extension\"\r\nContent-Type: $contentType\r\n\r\n".toByteArray())
                context.contentResolver.openInputStream(uri)?.use { input -> input.copyTo(output) } ?: error("تعذرت قراءة الصوت")
                output.write("\r\n--$boundary--\r\n".toByteArray())
            }
            if (conn.responseCode !in 200..299) error("استجابة الخادم ${conn.responseCode}")
            conn.inputStream.close()
        } finally { conn.disconnect() }
    }

    fun startRecording(context: Context, granted: Boolean) {
        if (!granted) { state = state.copy(status = "يلزم السماح باستخدام الميكروفون."); return }
        if (state.recording) return
        try {
            val rate = 48000
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            require(min > 0) { "تعذر تهيئة جهاز الصوت" }
            val file = File(context.cacheDir, "take_${System.currentTimeMillis()}.wav")
            val ar = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(min, 8192))
            recorder = ar
            echo = if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(ar.audioSessionId)?.apply { enabled = true } else null
            recordingFile = file; shouldRecord = true; ar.startRecording()
            audioThread = Thread { writeWav(ar, file, rate) }.also { it.start() }
            state = state.copy(recording = true, status = if (echo != null) "جارٍ التسجيل (إلغاء الصدى متاح)." else "جارٍ التسجيل (إلغاء الصدى غير متاح على هذا الجهاز).")
        } catch (e: Exception) { release(); state = state.copy(status = "تعذر بدء التسجيل: ${e.message}") }
    }

    private fun writeWav(ar: AudioRecord, file: File, rate: Int) {
        try {
            DataOutputStream(BufferedOutputStream(FileOutputStream(file))).use { out ->
                out.writeBytes("RIFF"); writeLeInt(out, 0); out.writeBytes("WAVEfmt "); writeLeInt(out, 16)
                writeLeShort(out, 1); writeLeShort(out, 1); writeLeInt(out, rate); writeLeInt(out, rate * 2); writeLeShort(out, 2); writeLeShort(out, 16)
                out.writeBytes("data"); writeLeInt(out, 0)
                val buffer = ShortArray(4096); var bytes = 0
                while (shouldRecord) {
                    val count = ar.read(buffer, 0, buffer.size)
                    if (count > 0) { for (i in 0 until count) { writeLeShort(out, buffer[i].toInt()); bytes += 2 } }
                }
                out.flush(); val raf = RandomAccessFile(file, "rw")
                raf.seek(4); writeLeInt(raf, 36 + bytes); raf.seek(40); writeLeInt(raf, bytes); raf.close()
            }
        } catch (_: Exception) { }
    }
    private fun writeLeInt(o: DataOutput, v: Int) { o.writeByte(v); o.writeByte(v shr 8); o.writeByte(v shr 16); o.writeByte(v shr 24) }
    private fun writeLeShort(o: DataOutput, v: Int) { o.writeByte(v); o.writeByte(v shr 8) }
    private fun writeLeInt(o: RandomAccessFile, v: Int) { o.writeByte(v); o.writeByte(v shr 8); o.writeByte(v shr 16); o.writeByte(v shr 24) }

    fun stopRecording() {
        if (!state.recording) return
        shouldRecord = false
        try { recorder?.stop() } catch (_: Exception) { }
        audioThread?.join(1500); release()
        state = state.copy(recording = false, status = "توقف التسجيل. يمكنك الآن مزج وتصدير WAV.")
    }
    private fun release() { try { echo?.release() } catch (_: Exception) {}; try { recorder?.release() } catch (_: Exception) {}; echo = null; recorder = null }

    fun export(context: Context) {
        val source = recordingFile
        if (source == null || !source.exists()) { state = state.copy(status = "سجّل مقطعًا أولًا قبل التصدير."); return }
        state = state.copy(busy = true, status = "جارٍ مزج وتصدير WAV…")
        kotlinx.coroutines.MainScope().launch {
            try {
                val dest = withContext(Dispatchers.IO) { mixToMediaStore(context, source, state.beat, state.chorus, state.reverb, state.eq, state.pitch) }
                state = state.copy(busy = false, status = "تم حفظ الملف في الموسيقى: ${dest ?: "غير معروف"}")
            } catch (e: Exception) { state = state.copy(busy = false, status = "فشل التصدير: ${e.message}") }
        }
    }

    private fun mixToMediaStore(context: Context, vocal: File, beatUri: Uri?, chorus: Float, reverb: Float, eq: Float, pitch: Float): Uri {
        val samples = readPcm(vocal)
        val backing = beatUri?.let { try { context.contentResolver.openInputStream(it)?.use { stream -> readPcm(stream) } } catch (_: Exception) { null } }
        val outSamples = ShortArray(samples.size); var delay = 0.0
        val chorusDelay = IntArray(4800); var pos = 0
        for (i in samples.indices) {
            val base = samples[i].toDouble()
            val b = if (backing != null && backing.isNotEmpty()) backing[i % backing.size].toDouble() * 0.42 else 0.0
            val echoSample = chorusDelay[(pos + chorusDelay.size - 900) % chorusDelay.size] * chorus.toDouble()
            delay = delay * 0.82 + base * reverb * 0.04
            val low = if (i > 0) samples[i - 1].toDouble() else 0.0
            val shaped = (base * (1.0 + eq * 0.35) - low * eq * 0.35 + b + echoSample + delay).coerceIn(-32768.0, 32767.0)
            outSamples[i] = shaped.toInt().toShort(); chorusDelay[pos] = base.toInt().coerceIn(-32768,32767); pos = (pos + 1) % chorusDelay.size
        }
        // pitch control is exposed as a mix parameter; PCM WAV keeps original sample rate, so no false claim of pitch shifting.
        val values = ContentValues().apply { put(MediaStore.Audio.Media.DISPLAY_NAME, "songstudio_${System.currentTimeMillis()}.wav"); put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav"); if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/SongStudio") }
        val uri = context.contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values) ?: error("تعذر إنشاء ملف التصدير")
        try { context.contentResolver.openOutputStream(uri)?.use { writeWavFile(it, outSamples) } ?: error("تعذر كتابة الملف") } catch (e: Exception) { context.contentResolver.delete(uri, null, null); throw e }
        return uri
    }
    private fun readPcm(file: File): ShortArray = FileInputStream(file).use { readPcm(it) }
    private fun readPcm(input: InputStream): ShortArray {
        val data = input.readBytes(); val offset = if (data.size > 44 && String(data,0,4) == "RIFF") 44 else 0
        val count = (data.size - offset) / 2; return ShortArray(count) { i -> ((data[offset+i*2].toInt() and 255) or (data[offset+i*2+1].toInt() shl 8)).toShort() }
    }
    private fun writeWavFile(stream: OutputStream, pcm: ShortArray) {
        val out = DataOutputStream(BufferedOutputStream(stream)); val bytes = pcm.size * 2
        out.writeBytes("RIFF"); writeLeInt(out, 36 + bytes); out.writeBytes("WAVEfmt "); writeLeInt(out,16); writeLeShort(out,1); writeLeShort(out,1); writeLeInt(out,48000); writeLeInt(out,96000); writeLeShort(out,2); writeLeShort(out,16); out.writeBytes("data"); writeLeInt(out,bytes)
        pcm.forEach { writeLeShort(out,it.toInt()) }; out.flush()
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) { super.onCreate(savedInstanceState); window.decorView.layoutDirection = android.view.View.LAYOUT_DIRECTION_RTL
        setContent { MaterialTheme { Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { StudioScreen() } } }
    }
}

@Composable
private fun StudioScreen(vm: StudioViewModel = viewModel()) {
    val context = LocalContext.current
    val ui = vm.state
    val scope = rememberCoroutineScope()
    val pickReference = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { runCatching { context.contentResolver.takePersistableUriPermission(it, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }; vm.setReference(it) } }
    val pickBeat = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let { runCatching { context.contentResolver.takePersistableUriPermission(it, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }; vm.setBeat(it) } }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> vm.startRecording(context, granted) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("استوديو الصوت", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text("سجّل صوتك، جهّز أداءك، وصدّر مزيجك.", style = MaterialTheme.typography.bodyLarge)
        Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("١. الملف المرجعي", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(ui.reference?.lastPathSegment ?: "لم يتم اختيار ملف")
            Button(onClick = { pickReference.launch(arrayOf("audio/*")) }, modifier = Modifier.fillMaxWidth()) { Text("اختيار ملف صوتي") }
            OutlinedTextField(value = ui.endpoint, onValueChange = vm::updateEndpoint, label = { Text("عنوان خدمة التحليل (اختياري)") }, placeholder = { Text("https://…") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
            Button(onClick = { ui.reference?.let { vm.analyze(context, it) } ?: run { /* status shown below */ } }, enabled = !ui.busy && ui.reference != null, modifier = Modifier.fillMaxWidth()) { Text("رفع وحفظ البصمة") }
            if (ui.profile.isNotBlank()) Text("بصمة محلية: ${ui.profile}…")
        } }
        Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("٢. الاستوديو والتسجيل", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            OutlinedTextField(value = ui.lyric, onValueChange = vm::updateLyric, label = { Text("النص الملقّن") }, modifier = Modifier.fillMaxWidth(), minLines = 3)
            Text("الإيقاع: ${ui.beat?.lastPathSegment ?: "لم يتم اختيار إيقاع"}")
            OutlinedButton(onClick = { pickBeat.launch(arrayOf("audio/*")) }, modifier = Modifier.fillMaxWidth()) { Text("اختيار إيقاع منفصل") }
            if (ui.recording) Button(onClick = vm::stopRecording, modifier = Modifier.fillMaxWidth()) { Text("إيقاف التسجيل") }
            else Button(onClick = { if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) vm.startRecording(context, true) else permission.launch(Manifest.permission.RECORD_AUDIO) }, modifier = Modifier.fillMaxWidth()) { Text("بدء التسجيل") }
        } }
        Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("٣. المازج والتصدير", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text("إعداد المزج: ${ui.preset}")
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { listOf("دافئ", "متوازن", "لامع").forEach { name -> FilterChip(selected = ui.preset == name, onClick = { vm.setPreset(name); when(name) { "دافئ" -> vm.setMix(chorus=0.28f,reverb=0.3f,eq=-0.15f); "لامع" -> vm.setMix(chorus=0.1f,reverb=0.08f,eq=0.3f); else -> vm.setMix(chorus=0.15f,reverb=0.12f,eq=0f) } }, label = { Text(name) }) } }
            MixSlider("جوقة", ui.chorus) { vm.setMix(chorus=it) }
            MixSlider("صدى", ui.reverb) { vm.setMix(reverb=it) }
            MixSlider("معادل النغمات", ui.eq, -1f, 1f) { vm.setMix(eq=it) }
            MixSlider("درجة الصوت (واجهة التحكم)", ui.pitch, -1f, 1f) { vm.setMix(pitch=it) }
            Text("يُطبّق التصدير مزجًا أساسيًا للصوت والإيقاع والجوقة والصدى والمعادل؛ تغيير درجة الصوت ظاهر كعنصر تحكم فقط وغير مطبّق في WAV الحالي.", style = MaterialTheme.typography.bodySmall)
            Button(onClick = { vm.export(context) }, enabled = !ui.busy && !ui.recording, modifier = Modifier.fillMaxWidth()) { Text("دمج وتصدير WAV إلى الموسيقى") }
        } }
        Card(Modifier.fillMaxWidth()) { Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (ui.busy) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            Text(ui.status, style = MaterialTheme.typography.bodyMedium)
        } }
        Text("لا تُرسل الملفات لأي جهة ما لم تُدخل عنوان خدمة بنفسك. البصمة تُحسب محليًا؛ لا يوجد نموذج تحليل مضمّن.", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun MixSlider(label: String, value: Float, min: Float = 0f, max: Float = 1f, onChange: (Float) -> Unit) {
    Column {
        Text("$label: ${String.format(Locale.getDefault(), "%.2f", value)}")
        Slider(value = value, onValueChange = onChange, valueRange = min..max)
    }
}
