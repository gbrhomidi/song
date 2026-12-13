package com.example.songstudio

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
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
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.max

data class Profile(val id: String, val name: String, val kind: String)
data class UiState(
    val endpoint: String = "", val apiKey: String = "", val modelId: String = "", val reference: Uri? = null, val vocals: Uri? = null, val beat: Uri? = null,
    val recording: Boolean = false, val busy: Boolean = false, val status: String = "أدخل عنوان الخادم واختر ملفًا مرجعيًا.",
    val session: String = "", val name: String = "", val consent: Boolean = false, val vocalsReady: Boolean = false,
    val profiles: List<Profile> = emptyList(), val rvcModels: List<String> = emptyList(), val selected: String = "", val takeReady: Boolean = false,
    val chorus: Float = 0f, val reverb: Float = .2f, val delay: Float = .15f, val low: Float = 0f,
    val mid: Float = 0f, val high: Float = 0f, val normalize: Boolean = true, val pitch: Float = 0f,
    val balance: Float = .5f, val useBeat: Boolean = false, val converted: String = "", val lyrics: String = "", val preset: String = "متوازن"
)

class StudioViewModel : ViewModel() {
    var state by mutableStateOf(UiState())
        private set
    private var recorder: AudioRecord? = null
    private var backingPlayer: MediaPlayer? = null
    private var echo: AcousticEchoCanceler? = null
    private var audioThread: Thread? = null
    private var recordingFile: File? = null
    @Volatile private var shouldRecord = false
    private var appContext: Context? = null

    fun initialize(context: Context) {
        appContext = context.applicationContext
        val p = context.getSharedPreferences("studio", Context.MODE_PRIVATE)
        state = state.copy(endpoint = p.getString("endpoint", "") ?: "", selected = p.getString("profile_id", "") ?: "")
        if (state.endpoint.isNotBlank()) refreshProfiles()
    }
    fun endpoint(v: String) { state = state.copy(endpoint = v); appContext?.getSharedPreferences("studio", 0)?.edit()?.putString("endpoint", v)?.apply() }
    fun apiKey(v: String) { state = state.copy(apiKey = v) }
    fun modelId(v: String) { state = state.copy(modelId = v) }
    fun name(v: String) { state = state.copy(name = v) }
    fun consent(v: Boolean) { state = state.copy(consent = v) }
    fun reference(v: Uri) { state = state.copy(reference = v, session = "", status = "تم اختيار المرجع؛ أنشئ جلسة وارفعه.") }
    fun vocals(v: Uri) { state = state.copy(vocals = v, status = "تم اختيار ملف الغناء البديل.") }
    fun beat(v: Uri) { state = state.copy(beat=v) }
    fun lyrics(v: String) { state = state.copy(lyrics=v) }
    fun preset(v: String) { state = when(v) { "صدى الأعراس" -> state.copy(preset=v,reverb=.65f,delay=.6f,chorus=4f); "استوديو دافئ" -> state.copy(preset=v,reverb=.3f,delay=.12f,chorus=2f); else -> state.copy(preset="صوت خام",reverb=0f,delay=0f,chorus=0f) } }
    fun mix(chorus: Float = state.chorus, reverb: Float = state.reverb, delay: Float = state.delay, low: Float = state.low, mid: Float = state.mid, high: Float = state.high, pitch: Float = state.pitch, balance: Float = state.balance) {
        state = state.copy(chorus=chorus, reverb=reverb, delay=delay, low=low, mid=mid, high=high, pitch=pitch, balance=balance)
    }
    fun toggleBeat(v: Boolean) { state = state.copy(useBeat=v) }
    fun normalize(v: Boolean) { state = state.copy(normalize=v) }
    fun selectProfile(id: String) { state = state.copy(selected=id); appContext?.getSharedPreferences("studio", 0)?.edit()?.putString("profile_id", id)?.apply() }
    private fun base(): String = state.endpoint.trim().trimEnd('/').also { value -> val parsed=Uri.parse(value); val secure=parsed.scheme=="https"; val local=parsed.scheme=="http" && (parsed.host=="localhost" || parsed.host=="127.0.0.1" || parsed.host=="::1"); require(secure||local) { "استخدم HTTPS للخادم البعيد؛ HTTP مسموح فقط على الجهاز المحلي." } }
    private fun request(path: String, method: String="GET", body: JSONObject?=null): HttpURLConnection {
        val c = (URL(base()+path).openConnection() as HttpURLConnection).apply { requestMethod=method; connectTimeout=20000; readTimeout=120000; setRequestProperty("Accept", "application/json"); if(state.apiKey.isNotBlank()) setRequestProperty("X-API-Key",state.apiKey.trim()) }
        if (body != null) { c.doOutput=true; c.setRequestProperty("Content-Type","application/json; charset=utf-8"); c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) } }
        if (c.responseCode !in 200..299) { val code=c.responseCode; val detail=try { c.errorStream?.bufferedReader()?.use { it.readText() } } catch (_:Exception) { null }; c.disconnect(); error("الخادم أعاد HTTP $code${detail?.take(300)?.let { ": $it" } ?: ""}") }
        return c
    }
    private fun json(path: String, method: String="GET", body: JSONObject?=null) = request(path,method,body).let { c -> try { JSONObject(c.inputStream.bufferedReader().use { it.readText() }) } finally { c.disconnect() } }
    private fun upload(uri: Uri, path: String, field: String="file"): JSONObject {
        val ctx=appContext ?: error("تعذر الوصول إلى التطبيق")
        val boundary="----SongStudio${System.currentTimeMillis()}"
        val conn=(URL(base()+path).openConnection() as HttpURLConnection).apply { requestMethod="POST"; connectTimeout=20000; readTimeout=180000; doOutput=true; setRequestProperty("Content-Type","multipart/form-data; boundary=$boundary"); setRequestProperty("Accept","application/json"); if(state.apiKey.isNotBlank()) setRequestProperty("X-API-Key",state.apiKey.trim()) }
        try {
            conn.outputStream.use { out ->
                val mime=ctx.contentResolver.getType(uri) ?: "audio/wav"
                val display=ctx.contentResolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use { cursor -> if(cursor.moveToFirst()) cursor.getString(0) else null }
                val safeDisplay=(display ?: "audio.${MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "wav"}").substringAfterLast('/').replace("\"","_").replace("\r","_").replace("\n","_")
                val extension=safeDisplay.substringAfterLast('.',"").lowercase(Locale.ROOT)
                val allowed=setOf("wav","flac","mp3","ogg","m4a","aac","opus")
                val filename=if(extension in allowed) safeDisplay else "audio.${MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.lowercase(Locale.ROOT) ?: "wav"}"
                out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$field\"; filename=\"$filename\"\r\nContent-Type: $mime\r\n\r\n".toByteArray())
                ctx.contentResolver.openInputStream(uri)?.use { it.copyTo(out) } ?: error("تعذرت قراءة الملف المحدد")
                out.write("\r\n--$boundary--\r\n".toByteArray())
            }
            if(conn.responseCode !in 200..299) error("تعذر الرفع: HTTP ${conn.responseCode}")
            return JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } finally { conn.disconnect() }
    }
    fun refreshProfiles() { viewModelScope.launch { try { val pair=withContext(Dispatchers.IO) { val list=json("/profiles").optJSONArray("profiles") ?: JSONArray(); val models=json("/models").optJSONArray("rvc_models") ?: JSONArray(); Pair(list,models) }; val ps=(0 until pair.first.length()).mapNotNull { i -> pair.first.optJSONObject(i)?.let { Profile(it.optString("profile_id",it.optString("id")),it.optString("name"),it.optString("kind",it.optString("model_id"))) } }; val ms=(0 until pair.second.length()).mapNotNull { pair.second.optString(it).takeIf(String::isNotBlank) }; state=state.copy(profiles=ps,rvcModels=ms,status="تم تحديث الملفات والنماذج المتاحة.") } catch(e:Exception) { state=state.copy(status="تعذر تحميل الملفات الشخصية أو النماذج: ${e.message}") } } }
    fun uploadReference() {
        val uri=state.reference ?: return fail("اختر ملفًا مرجعيًا أولًا.")
        runTask("جارٍ رفع المرجع وإنشاء جلسة…") {
            val result=withContext(Dispatchers.IO) { upload(uri,"/upload") }; val id=result.optString("session_id"); require(id.isNotBlank()) { "لم يُرجع الخادم session_id." }
            state=state.copy(session=id,status="اكتمل رفع المرجع. جارٍ عزل الغناء…")
            try { withContext(Dispatchers.IO) { json("/isolate","POST",JSONObject().put("session_id",id)) }; state=state.copy(vocalsReady=true,status="تم عزل الغناء. أضف اسمًا وموافقة لإنشاء ملفك."); runCatching { withContext(Dispatchers.IO) { json("/analyze?session_id=${enc(id)}") } }.onSuccess { a -> state=state.copy(status="عُزل الغناء. تقدير BPM: ${a.optString("bpm_estimate","غير متاح")}؛ الطبقة الأساسية: ${a.optString("pitch_median_hz","غير متاحة")} Hz. راجع أن القيم تقريبية.") } }
            catch(e:Exception) { state=state.copy(status="تعذر العزل (${e.message}). يمكنك استيراد ملف غناء منفصل أدناه، ثم إنشاء الملف الشخصي.") }
        }
    }
    fun uploadVocals() { val uri=state.vocals ?: return fail("اختر ملف الغناء أولًا."); val id=state.session.ifBlank { return fail("ارفع الملف المرجعي لإنشاء جلسة أولًا.") }; runTask("جارٍ رفع ملف الغناء البديل…") { withContext(Dispatchers.IO) { upload(uri,"/upload-vocals?session_id=${enc(id)}") }; state=state.copy(vocalsReady=true,status="تم رفع ملف الغناء البديل.") } }
    fun createProfile() {
        val s=state; if(s.session.isBlank()) return fail("ارفع المرجع وأنشئ جلسة أولًا.")
        if(!s.vocalsReady) return fail("يجب نجاح عزل الغناء أو رفع ملف غناء بديل أولًا.")
        if(s.name.trim().isBlank()) return fail("أدخل اسم عرض عربيًا.")
        if(!s.consent) return fail("يلزم تأكيد الموافقة قبل إنشاء الملف الشخصي.")
        runTask("جارٍ إنشاء الملف الشخصي عبر الخادم…") {
            val payload=JSONObject().put("session_id",s.session).put("name",s.name.trim()).put("consent_confirmed",true); if(s.modelId.isNotBlank()) payload.put("model_id",s.modelId.trim())
            val j=withContext(Dispatchers.IO) { json("/profiles","POST",payload) }
            val id=j.optString("profile_id", j.optString("id")); require(id.isNotBlank()) { "لم يُرجع الخادم profile_id أو id." }
            val profile=Profile(id,j.optString("name",s.name),j.optString("kind","")); selectProfile(id); state=state.copy(profiles=(state.profiles.filterNot { it.id==id }+profile),status="تم إنشاء الملف الشخصي على الخادم: ${profile.name} (${profile.kind}).")
        }
    }
    fun deleteProfile(id: String) { runTask("جارٍ حذف الملف الشخصي…") { withContext(Dispatchers.IO) { val c=request("/profiles/${enc(id)}","DELETE"); c.disconnect() }; state=state.copy(profiles=state.profiles.filterNot { it.id==id },selected=if(state.selected==id) "" else state.selected,status="تم حذف الملف الشخصي.") } }
    private fun enc(s:String)=URLEncoder.encode(s,"UTF-8")
    fun startRecording(context: Context, granted: Boolean) {
        if (!granted) return fail("يلزم السماح باستخدام الميكروفون.")
        if(state.recording) return
        try { val rate=48000; val min=AudioRecord.getMinBufferSize(rate,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT); require(min>0) { "تعذر تهيئة جهاز الصوت" }; val f=File(context.cacheDir,"take_${System.currentTimeMillis()}.wav"); val ar=AudioRecord(MediaRecorder.AudioSource.MIC,rate,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,max(min,8192)); recorder=ar; echo=if(AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(ar.audioSessionId)?.apply { enabled=true } else null; recordingFile=f; shouldRecord=true; ar.startRecording(); if(state.useBeat) state.beat?.let { startBackingTrack(context,it) }; audioThread=Thread { writeWav(ar,f,rate) }.also { it.start() }; state=state.copy(recording=true,status=if(state.useBeat) "جارٍ التسجيل 48 kHz مع تشغيل المسار المحدد؛ استخدم سماعات لتجنب التسرب." else "جارٍ التسجيل بصيغة WAV أحادي 48 kHz.") } catch(e:Exception) { release(); fail("تعذر بدء التسجيل: ${e.message}") }
    }
    private fun startBackingTrack(context:Context,uri:Uri) { try { backingPlayer=MediaPlayer().apply { setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()); setDataSource(context,uri); isLooping=true; setOnPreparedListener { it.start() }; setOnErrorListener { _,_,_ -> state=state.copy(status="تعذر تشغيل المسار الخلفي على هذا الجهاز."); true }; prepareAsync() } } catch(e:Exception) { state=state.copy(status="تعذر تجهيز المسار الخلفي: ${e.message}") } }
    private fun writeWav(ar:AudioRecord,file:File,rate:Int) { try { DataOutputStream(BufferedOutputStream(FileOutputStream(file))).use { o -> o.writeBytes("RIFF"); le(o,0); o.writeBytes("WAVEfmt "); le(o,16); sh(o,1); sh(o,1); le(o,rate); le(o,rate*2); sh(o,2); sh(o,16); o.writeBytes("data"); le(o,0); val b=ShortArray(4096); var bytes=0; while(shouldRecord) { val n=ar.read(b,0,b.size); if(n>0) for(i in 0 until n) { sh(o,b[i].toInt()); bytes+=2 } }; o.flush(); RandomAccessFile(file,"rw").use { it.seek(4); it.write(byteArrayOf((36+bytes).toByte(),((36+bytes) shr 8).toByte(),((36+bytes) shr 16).toByte(),((36+bytes) shr 24).toByte())); it.seek(40); it.write(byteArrayOf(bytes.toByte(),(bytes shr 8).toByte(),(bytes shr 16).toByte(),(bytes shr 24).toByte())) } } } catch(_:Exception){} }
    private fun le(o:DataOutput,v:Int){ repeat(4){o.writeByte(v shr (8*it))} }; private fun sh(o:DataOutput,v:Int){o.writeByte(v);o.writeByte(v shr 8)}
    fun stopRecording() { if(!state.recording)return; shouldRecord=false; try{recorder?.stop()}catch(_:Exception){}; audioThread?.join(2000); release(); state=state.copy(recording=false,takeReady=true,status="اكتمل التسجيل. جارٍ رفعه ثم طلب التحويل…"); uploadAndConvert() }
    private fun release(){try{echo?.release()}catch(_:Exception){};try{recorder?.release()}catch(_:Exception){};try{backingPlayer?.stop()}catch(_:Exception){};try{backingPlayer?.release()}catch(_:Exception){};backingPlayer=null;echo=null;recorder=null}
    private fun uploadAndConvert() {
        val f=recordingFile ?: return fail("ملف التسجيل غير موجود."); val profile=state.selected
        runTask("جارٍ رفع التسجيل وطلب التحويل…") {
            require(profile.isNotBlank()) { "اختر ملفًا شخصيًا صالحًا من الخادم قبل التحويل." }
            val sess=withContext(Dispatchers.IO) { upload(Uri.fromFile(f),"/upload") }.optString("session_id"); require(sess.isNotBlank()) { "لم يُرجع الخادم session_id للتسجيل." }
            if(state.useBeat) state.beat?.let { withContext(Dispatchers.IO) { upload(it,"/upload-instrumental?session_id=${enc(sess)}") } }
            val result=withContext(Dispatchers.IO) { json("/convert","POST",JSONObject().put("session_id",sess).put("profile_id",profile).put("pitch_semitones",state.pitch.toInt()).put("consent_confirmed",true)) }
            val file=result.optString("file"); val download=result.optString("download_url"); require(file.isNotBlank() || download.isNotBlank()) { "استجابة التحويل لا تحتوي ملفًا للتنزيل." }
            state=state.copy(session=sess,converted=download.ifBlank { "/files/${enc(sess)}/${enc(file)}" },status="اكتمل التحويل السحابي. يمكنك تطبيق إعدادات المازج والتصدير.")
        }
    }
    fun render(context: Context) { val converted=state.converted; if(converted.isBlank()) return localExport(context); runTask("جارٍ تطبيق المازج السحابي…") { val s=state; val voices=s.chorus.toInt().let { if(it < 2) 0 else it.coerceAtMost(6) }; val body=JSONObject().put("session_id",s.session).put("input_file","converted").put("pitch_semitones",s.pitch.toInt()).put("reverb",s.reverb).put("delay",s.delay).put("chorus_voices",voices).put("low_db",s.low).put("mid_db",s.mid).put("high_db",s.high).put("normalize",s.normalize).put("instrumental_enabled",s.useBeat).put("music_gain",s.balance).put("format","wav"); val bytes=withContext(Dispatchers.IO) { val c=request("/render","POST",body); try { c.inputStream.use { it.readBytes() } } finally { c.disconnect() } }; require(bytes.size>44) { "استجابة الرندر فارغة أو غير صالحة." }; val saved=withContext(Dispatchers.IO) { save(context,bytes,"songstudio_${System.currentTimeMillis()}.wav","audio/wav") }; state=state.copy(status="تم حفظ المزيج الناتج في الموسيقى: $saved") } }
    private fun localExport(context:Context) { val file=recordingFile ?: return fail("سجّل مقطعًا أولًا."); runTask("التحويل السحابي غير جاهز؛ جارٍ تصدير التسجيل الجاف محليًا…") { val bytes=withContext(Dispatchers.IO) { file.readBytes() }; val saved=withContext(Dispatchers.IO) { save(context,bytes,"songstudio_dry_${System.currentTimeMillis()}.wav","audio/wav") }; state=state.copy(status="لم يكتمل التحويل السحابي (${state.status}). حُفظ بديل محلي جاف دون تحويل ملف شخصي أو مؤثرات: $saved") } }
    private fun save(ctx:Context,bytes:ByteArray,name:String,mime:String):String { val values=ContentValues().apply { put(MediaStore.Audio.Media.DISPLAY_NAME,name); put(MediaStore.Audio.Media.MIME_TYPE,mime); put(MediaStore.Audio.Media.RELATIVE_PATH,Environment.DIRECTORY_MUSIC+"/SongStudio") }; val uri=ctx.contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,values) ?: error("تعذر إنشاء ملف في MediaStore"); try { ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: error("تعذرت كتابة الملف"); return uri.toString() } catch(e:Exception) { ctx.contentResolver.delete(uri,null,null); throw e } }
    private fun runTask(message:String,work:suspend ()->Unit) { if(state.busy)return; state=state.copy(busy=true,status=message); viewModelScope.launch { try { work() } catch(e:Exception) { state=state.copy(status="تعذر إكمال العملية: ${e.message ?: "خطأ غير معروف"}") } finally { state=state.copy(busy=false) } } }
    private fun fail(text:String){state=state.copy(status=text)}
    override fun onCleared(){shouldRecord=false;release();super.onCleared()}
}

class MainActivity:ComponentActivity(){ override fun onCreate(savedInstanceState:Bundle?){super.onCreate(savedInstanceState); window.decorView.layoutDirection=android.view.View.LAYOUT_DIRECTION_RTL; setContent { MaterialTheme { Surface(Modifier.fillMaxSize()){ Screen() } } } } }
@Composable private fun Screen(vm:StudioViewModel=viewModel()) {
    val ctx= LocalContext.current; val ui=vm.state; LaunchedEffect(Unit){vm.initialize(ctx)}
    val ref=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){it?.let { u->runCatching{ctx.contentResolver.takePersistableUriPermission(u,1)};vm.reference(u)}}
    val vocal=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){it?.let(vm::vocals)}
    val beat=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()){it?.let(vm::beat)}
    val mic=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()){vm.startRecording(ctx,it)}
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
        Text("استوديو الصوت",style=MaterialTheme.typography.headlineMedium,fontWeight=FontWeight.Bold)
        Card { Column(Modifier.padding(14.dp), verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("الخادم والملف المرجعي",style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.Bold)
            OutlinedTextField(ui.endpoint,vm::endpoint,label={Text("عنوان API الأساسي")},placeholder={Text("https://example.com")},singleLine=true,modifier=Modifier.fillMaxWidth())
            OutlinedTextField(ui.apiKey,vm::apiKey,label={Text("مفتاح API (إذا طلبه الخادم)")},singleLine=true,modifier=Modifier.fillMaxWidth())
            Text("يُرسل المفتاح في ترويسة آمنة، ولا يُحفظ بعد إغلاق الجلسة. استخدم HTTPS.",style=MaterialTheme.typography.bodySmall)
            Text(ui.reference?.lastPathSegment ?: "لم يتم اختيار ملف مرجعي")
            OutlinedButton(onClick={ref.launch(arrayOf("audio/*"))},modifier=Modifier.fillMaxWidth()){Text("اختيار المرجع")}
            Button(onClick=vm::uploadReference,enabled=!ui.busy&&ui.reference!=null,modifier=Modifier.fillMaxWidth()){Text("رفع المرجع ومحاولة عزل الغناء")}
            Text("إذا لم تتوفر خدمة العزل، استورد ملف الغناء منفصلًا:")
            OutlinedButton(onClick={vocal.launch(arrayOf("audio/*"))},modifier=Modifier.fillMaxWidth()){Text("استيراد ملف غناء منفصل")}
            Text(ui.vocals?.lastPathSegment ?: "لم يُختر ملف غناء")
            OutlinedButton(onClick=vm::uploadVocals,enabled=!ui.busy&&ui.vocals!=null&&ui.session.isNotBlank(),modifier=Modifier.fillMaxWidth()){Text("رفع ملف الغناء للجلسة")}
        } }
        Card { Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("إنشاء ملف شخصي",style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.Bold)
            OutlinedTextField(ui.name,vm::name,label={Text("اسم العرض (يفضل بالعربية)")},modifier=Modifier.fillMaxWidth(),singleLine=true)
            OutlinedTextField(ui.modelId,vm::modelId,label={Text("معرف نموذج RVC (اختياري)")},placeholder={Text("اتركه فارغًا لاستخدام مرجع Seed-VC")},modifier=Modifier.fillMaxWidth(),singleLine=true)
            if(ui.rvcModels.isNotEmpty()) { Text("النماذج المهيأة على الخادم:"); ui.rvcModels.forEach { id -> FilterChip(selected=ui.modelId==id,onClick={vm.modelId(id)},label={Text(id)}) } }
            Row(verticalAlignment=Alignment.CenterVertically){Checkbox(ui.consent,vm::consent); Text("أقر أنني أملك هذا الصوت أو أملك تصريحًا باستخدامه، وأتعهد بعدم انتحال شخصية أي شخص.")}
            Button(onClick=vm::createProfile,enabled=!ui.busy&&ui.session.isNotBlank(),modifier=Modifier.fillMaxWidth()){Text("إنشاء ملف بموافقة صريحة")}
            Row(verticalAlignment=Alignment.CenterVertically){Text("ملفات الخادم",Modifier.weight(1f));TextButton(onClick=vm::refreshProfiles){Text("تحديث")}}
            if(ui.profiles.isEmpty()) Text("لا توجد ملفات محملة؛ حدّث القائمة عند اتصال الخادم.")
            ui.profiles.forEach { p -> Row(verticalAlignment=Alignment.CenterVertically) { RadioButton(ui.selected==p.id,{vm.selectProfile(p.id)}); Column(Modifier.weight(1f)){Text(p.name);Text("${p.kind} · ${p.id}",style=MaterialTheme.typography.bodySmall)}; TextButton(onClick={vm.deleteProfile(p.id)}){Text("حذف")} } }
        } }
        Card { Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("التسجيل",style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.Bold)
            Text("تسجيل أحادي WAV بمعدل 48 kHz؛ عند الإيقاف يبدأ الرفع ثم التحويل تلقائيًا.")
            OutlinedTextField(ui.lyrics,vm::lyrics,label={Text("ملقّن الكلمات المشكّلة")},placeholder={Text("اكتب أبياتك هنا لقراءتها أثناء الأداء")},modifier=Modifier.fillMaxWidth(),minLines=3)
            if(ui.recording) Button(onClick=vm::stopRecording,modifier=Modifier.fillMaxWidth()){Text("إيقاف التسجيل والرفع")}
            else Button(onClick={if(ContextCompat.checkSelfPermission(ctx,Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED)vm.startRecording(ctx,true) else mic.launch(Manifest.permission.RECORD_AUDIO)},enabled=!ui.busy,modifier=Modifier.fillMaxWidth()){Text("بدء التسجيل")}
        } }
        Card { Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(7.dp)) {
            Text("المازج والتصدير",style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.Bold)
            Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){listOf("صدى الأعراس","استوديو دافئ","صوت خام").forEach { name -> FilterChip(selected=ui.preset==name,onClick={vm.preset(name)},label={Text(name)}) }}
            Text("المسار الخلفي: ${ui.beat?.lastPathSegment ?: "لا يوجد"}")
            OutlinedButton(onClick={beat.launch(arrayOf("audio/*"))},modifier=Modifier.fillMaxWidth()){Text("اختيار موسيقى / إيقاع")}
            Row(verticalAlignment=Alignment.CenterVertically){Switch(ui.useBeat,vm::toggleBeat);Text("استخدام الموسيقى المختارة")}
            MixSlider("موازنة الصوت/الموسيقى",ui.balance){vm.mix(balance=it)}
            MixSlider("درجة الصوت (نصف نغمة)",ui.pitch,-12f,12f){vm.mix(pitch=it)}
            MixSlider("الجوقة (عدد الأصوات، صفر لإيقافها)",ui.chorus,0f,6f){vm.mix(chorus=it)}
            MixSlider("الصدى",ui.reverb,0f,1f){vm.mix(reverb=it)}
            MixSlider("تأخير",ui.delay,0f,1f){vm.mix(delay=it)}
            MixSlider("منخفض dB",ui.low,-12f,12f){vm.mix(low=it)}; MixSlider("متوسط dB",ui.mid,-12f,12f){vm.mix(mid=it)}; MixSlider("عالٍ dB",ui.high,-12f,12f){vm.mix(high=it)}
            Row(verticalAlignment=Alignment.CenterVertically){Checkbox(ui.normalize,vm::normalize);Text("تطبيع مستوى الصوت")}
            Text("إذا لم يتوفر النموذج أو فشل التحويل، يُوضح التطبيق ذلك ويتيح تصديرًا جافًا للتسجيل فقط.",style=MaterialTheme.typography.bodySmall)
            Button(onClick={vm.render(ctx)},enabled=!ui.busy&&!ui.recording&&ui.takeReady,modifier=Modifier.fillMaxWidth()){Text("تطبيق المازج وحفظ WAV")}
        } }
        Card { Row(Modifier.padding(14.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)){if(ui.busy)CircularProgressIndicator(Modifier.size(22.dp),strokeWidth=2.dp);Text(ui.status)} }
    }
}
@Composable private fun MixSlider(label:String,value:Float,min:Float=0f,max:Float=1f,onChange:(Float)->Unit){Column { Text("$label: ${String.format(Locale.getDefault(),"%.1f",value)}"); Slider(value.coerceIn(min,max),onValueChange=onChange,valueRange=min..max) }}
