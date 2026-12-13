from __future__ import annotations
import os, uuid, shutil, subprocess, shlex, tempfile
from pathlib import Path
from typing import Optional
import numpy as np
import soundfile as sf
from fastapi import FastAPI, UploadFile, File, HTTPException, Query
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse
from pydantic import BaseModel, Field

ROOT = Path(os.getenv("AUDIO_DATA_DIR", "/tmp/audio-backend"))
SESSIONS = ROOT / "sessions"
SESSIONS.mkdir(parents=True, exist_ok=True)
MAX_UPLOAD = int(os.getenv("MAX_UPLOAD_BYTES", str(100 * 1024 * 1024)))
ALLOWED = {".wav", ".flac", ".mp3", ".ogg", ".m4a"}
app = FastAPI(title="خدمة معالجة الصوت", version="1.0.0", description="واجهة تجريبية لمعالجة ملفات صوت يملك المستخدم حق استخدامها")
origins = [x.strip() for x in os.getenv("CORS_ORIGINS", "http://localhost:7860").split(",") if x.strip()]
app.add_middleware(CORSMiddleware, allow_origins=origins, allow_credentials=False, allow_methods=["GET", "POST"], allow_headers=["*"])


def session_dir(sid: str) -> Path:
    if not sid or len(sid) > 64 or any(c not in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_" for c in sid):
        raise HTTPException(400, "معرّف الجلسة غير صالح")
    p = SESSIONS / sid
    if not p.is_dir():
        raise HTTPException(404, "الجلسة غير موجودة؛ ارفع ملف المصدر أولاً")
    return p

async def save_upload(upload: UploadFile, dest: Path) -> None:
    ext = Path(upload.filename or "").suffix.lower()
    if ext not in ALLOWED:
        raise HTTPException(415, "صيغة الملف غير مدعومة؛ الصيغ المقبولة WAV/FLAC/MP3/OGG/M4A")
    total = 0
    try:
        with dest.open("wb") as out:
            while chunk := await upload.read(1024 * 1024):
                total += len(chunk)
                if total > MAX_UPLOAD:
                    raise HTTPException(413, f"حجم الملف يتجاوز الحد ({MAX_UPLOAD} بايت)")
                out.write(chunk)
        if total == 0:
            raise HTTPException(400, "الملف فارغ")
    except Exception:
        dest.unlink(missing_ok=True)
        raise


def load_audio(path: Path):
    try:
        audio, sr = sf.read(path, dtype="float32", always_2d=True)
        if not len(audio) or sr < 8000 or sr > 192000 or not np.isfinite(audio).all():
            raise ValueError("invalid audio")
        if len(audio) > sr * 60 * 30:
            raise ValueError("duration limit")
        return audio, sr
    except Exception as exc:
        # Decode compressed inputs through ffmpeg where installed.
        if path.suffix.lower() not in {".wav", ".flac"} and shutil.which("ffmpeg"):
            proc = subprocess.run(["ffmpeg", "-v", "error", "-i", str(path), "-f", "wav", "-acodec", "pcm_f32le", "-"], capture_output=True, timeout=180)
            if proc.returncode == 0:
                import io
                a, sr = sf.read(io.BytesIO(proc.stdout), dtype="float32", always_2d=True)
                if len(a) and np.isfinite(a).all() and 8000 <= sr <= 192000 and len(a) <= sr*1800:
                    return a, sr
        raise HTTPException(422, "تعذّر فك ترميز الصوت؛ تحقق من الملف أو ثبّت ffmpeg") from exc

@app.get("/health")
def health():
    return {"status": "ok", "message": "الخدمة تعمل", "demucs_configured": bool(os.getenv("DEMUCS_COMMAND")), "conversion_configured": bool(os.getenv("VOICE_CONVERSION_COMMAND"))}

@app.post("/upload")
async def upload_source(file: UploadFile = File(...)):
    sid = uuid.uuid4().hex
    folder = SESSIONS / sid
    folder.mkdir(mode=0o700)
    path = folder / ("source" + Path(file.filename or "audio.wav").suffix.lower())
    try:
        await save_upload(file, path)
        load_audio(path)
    except Exception:
        shutil.rmtree(folder, ignore_errors=True)
        raise
    return {"session_id": sid, "filename": path.name, "message": "تم رفع الملف والتحقق من صيغته"}

class IsolateRequest(BaseModel):
    session_id: str
    fallback_instrumental: bool = False

@app.post("/isolate")
def isolate(req: IsolateRequest):
    folder = session_dir(req.session_id)
    source = next(iter(folder.glob("source.*")), None)
    if not source: raise HTTPException(404, "ملف المصدر غير موجود")
    template = os.getenv("DEMUCS_COMMAND", "").strip()
    if template:
        # Explicit administrator-provided command, with placeholders; shell=False, no user-supplied command.
        output = folder / "demucs-output"
        args = [p.format(input=str(source), output=str(output)) for p in shlex.split(template)]
        try:
            run = subprocess.run(args, capture_output=True, text=True, timeout=int(os.getenv("DEMUCS_TIMEOUT", "1800")))
        except (OSError, subprocess.TimeoutExpired) as e:
            raise HTTPException(503, f"تعذر تشغيل تكامل Demucs: {e}")
        if run.returncode != 0: raise HTTPException(502, "فشل Demucs؛ لم يتم إنشاء stems")
        stems = list(output.rglob("vocals.*"))
        if not stems: raise HTTPException(502, "انتهى Demucs دون العثور على ملف vocals")
        target = folder / "vocals.wav"; shutil.copyfile(stems[0], target)
        return {"status": "separated", "message": "أُنتج stem صوتي بواسطة تكامل Demucs المهيأ", "vocals_file": target.name}
    if not req.fallback_instrumental:
        raise HTTPException(503, "عزل المصادر غير متاح: لم يُهيّأ Demucs. التقدير البديل اختياري وليس فصلاً للمصادر.")
    audio, sr = load_audio(source)
    if audio.shape[1] < 2: raise HTTPException(422, "تقدير الإشارة الوسطية يتطلب ملفاً ستيريو")
    # Center-channel cancellation is a rough instrumental estimate, NOT source separation.
    mono = ((audio[:, 0] - audio[:, 1]) * 0.5).astype(np.float32)
    target = folder / "instrumental_estimate.wav"; sf.write(target, mono, sr)
    return {"status": "estimate_only", "message": "تقدير instrumental بسيط بإلغاء الوسط؛ ليس فصلاً للمصادر وقد يزيل أو يشوه عناصر أخرى", "file": target.name}

@app.post("/upload-vocals")
async def upload_vocals(session_id: str = Query(...), file: UploadFile = File(...)):
    folder = session_dir(session_id); target = folder / "vocals.wav"
    await save_upload(file, target); load_audio(target)
    return {"message": "تم رفع المسار الصوتي", "file": target.name}

@app.post("/convert")
def convert(session_id: str = Query(...), pitch_semitones: float = Query(0, ge=-12, le=12)):
    folder = session_dir(session_id); vocals = folder / "vocals.wav"
    if not vocals.exists(): raise HTTPException(404, "ارفع ملف vocals أولاً")
    template = os.getenv("VOICE_CONVERSION_COMMAND", "").strip()
    if not template:
        raise HTTPException(503, "تحويل الصوت غير مهيأ: أضف أوزاناً مرخصة ومحوّل Seed-VC/RVC عبر VOICE_CONVERSION_COMMAND؛ لن ندّعي استنساخ الصوت من دون ذلك")
    output = folder / "converted.wav"
    args = [p.format(input=str(vocals), output=str(output), pitch=str(pitch_semitones)) for p in shlex.split(template)]
    try: run = subprocess.run(args, capture_output=True, text=True, timeout=int(os.getenv("CONVERSION_TIMEOUT", "1800")))
    except (OSError, subprocess.TimeoutExpired) as e: raise HTTPException(503, f"تعذر تشغيل محول الصوت: {e}")
    if run.returncode != 0 or not output.exists(): raise HTTPException(502, "فشل محول الصوت؛ لا يوجد ناتج صالح")
    load_audio(output)
    return {"message": "اكتمل التحويل بواسطة المحول الخارجي المهيأ؛ الجودة والهوية غير مضمونة", "file": output.name}

@app.get("/analyze")
def analyze(session_id: str = Query(...)):
    folder = session_dir(session_id); source = next(iter(folder.glob("source.*")), None)
    if not source: raise HTTPException(404, "ملف المصدر غير موجود")
    audio, sr = load_audio(source); mono = audio.mean(axis=1)
    result = {"sample_rate": sr, "channels": int(audio.shape[1]), "duration_seconds": round(len(audio)/sr, 3), "peak_dbfs": round(float(20*np.log10(max(np.max(np.abs(audio)), 1e-9))), 2), "rms_dbfs": round(float(20*np.log10(max(np.sqrt(np.mean(audio**2)), 1e-9))), 2), "message": "تحليل أساسي؛ تقديرات الطبقة والمفتاح والطابع الصوتي تقريبية"}
    try:
        import librosa
        y = mono
        f0, voiced, _ = librosa.pyin(y, fmin=librosa.note_to_hz("C2"), fmax=librosa.note_to_hz("C7"), sr=sr)
        pitches = f0[voiced & np.isfinite(f0)]
        result["pitch_median_hz"] = round(float(np.median(pitches)), 2) if len(pitches) else None
        tempo, _ = librosa.beat.beat_track(y=y, sr=sr)
        result["bpm_estimate"] = round(float(np.asarray(tempo).flat[0]), 1)
        chroma = librosa.feature.chroma_stft(y=y, sr=sr).mean(axis=1)
        keys = ["C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"]
        result["key_estimate"] = keys[int(np.argmax(chroma))] + " (تقريبي؛ دون تحديد موثوق للمقام الكبير/الصغير)"
        centroid = librosa.feature.spectral_centroid(y=y, sr=sr).mean()
        result["timbre_spectral_centroid_hz"] = round(float(centroid), 1)
        result["analysis_backend"] = "librosa"
    except ImportError:
        result.update({"analysis_backend": "basic", "note": "ثبت librosa لإضافة تقديرات الطبقة/BPM/المفتاح والطابع الطيفي"})
    return result

class RenderRequest(BaseModel):
    session_id: str
    input_file: str = Field("source", pattern="^(source|vocals|converted)$")
    pitch_semitones: float = Field(0, ge=-12, le=12)
    reverb: float = Field(0, ge=0, le=1)
    delay: float = Field(0, ge=0, le=1)
    chorus_voices: int = Field(0, ge=0, le=6)
    low_db: float = Field(0, ge=-12, le=12); mid_db: float = Field(0, ge=-12, le=12); high_db: float = Field(0, ge=-12, le=12)
    normalize: bool = True
    format: str = Field("wav", pattern="^(wav|mp3)$")

@app.post("/render")
def render(req: RenderRequest):
    folder = session_dir(req.session_id); source = folder / (req.input_file + ".wav")
    if req.input_file == "source": source = next(iter(folder.glob("source.*")), None)
    if source is None or not source.exists(): raise HTTPException(404, "ملف الإدخال غير موجود")
    audio, sr = load_audio(source)
    from dsp_mastering import master
    try: out = master(audio, sr, semitones=req.pitch_semitones, reverb_amount=req.reverb, delay_amount=req.delay, chorus_voices=req.chorus_voices, low_db=req.low_db, mid_db=req.mid_db, high_db=req.high_db, normalize=req.normalize)
    except (ValueError, RuntimeError) as e: raise HTTPException(422, str(e))
    wav = folder / "render.wav"; sf.write(wav, out, sr, subtype="PCM_16")
    if req.format == "wav": return FileResponse(wav, media_type="audio/wav", filename="render.wav")
    if not shutil.which("ffmpeg"): raise HTTPException(503, "تصدير MP3 يتطلب ffmpeg؛ ملف WAV محفوظ في الجلسة")
    mp3 = folder / "render.mp3"
    run = subprocess.run(["ffmpeg", "-y", "-v", "error", "-i", str(wav), "-codec:a", "libmp3lame", "-q:a", "2", str(mp3)], capture_output=True, timeout=180)
    if run.returncode: raise HTTPException(502, "فشل تصدير MP3")
    return FileResponse(mp3, media_type="audio/mpeg", filename="render.mp3")
