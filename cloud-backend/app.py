from __future__ import annotations
import json, os, uuid, shutil, subprocess, shlex, math, logging, time
import hmac
from pathlib import Path
from typing import Optional
import numpy as np
import soundfile as sf
from fastapi import FastAPI, UploadFile, File, HTTPException, Query, Request
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, JSONResponse
from pydantic import BaseModel, Field, ConfigDict

ROOT = Path(os.getenv("AUDIO_DATA_DIR", "/tmp/audio-backend")).resolve()
SESSIONS = ROOT / "sessions"
PROFILES = ROOT / "profiles"
SESSIONS.mkdir(parents=True, exist_ok=True); PROFILES.mkdir(parents=True, exist_ok=True)
MAX_UPLOAD = int(os.getenv("MAX_UPLOAD_BYTES", str(100 * 1024 * 1024)))
ALLOWED = {".wav", ".flac", ".mp3", ".ogg", ".m4a", ".aac", ".opus"}
PROFILE_TERMS_VERSION = os.getenv("PROFILE_TERMS_VERSION", "2026-12-01")
app = FastAPI(title="خدمة معالجة الصوت", version="1.1.0", description="واجهة لمعالجة ملفات صوت يملك المستخدم حق استخدامها")
logger = logging.getLogger("uvicorn.error")
conversion_runtime_verified = False
origins = [x.strip() for x in os.getenv("CORS_ORIGINS", "http://localhost:7860").split(",") if x.strip()]
app.add_middleware(CORSMiddleware, allow_origins=origins, allow_credentials=False, allow_methods=["GET", "POST", "DELETE"], allow_headers=["*"])


def session_dir(sid: str) -> Path:
    if not sid or len(sid) > 64 or any(c not in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_" for c in sid):
        raise HTTPException(400, "معرّف الجلسة غير صالح")
    p = (SESSIONS / sid).resolve()
    if p.parent != SESSIONS.resolve() or not p.is_dir(): raise HTTPException(404, "الجلسة غير موجودة؛ ارفع ملف المصدر أولاً")
    return p

def profile_path(pid: str) -> Path:
    try: canonical = str(uuid.UUID(pid))
    except (ValueError, TypeError, AttributeError): raise HTTPException(400, "معرّف الملف الصوتي غير صالح")
    p = (PROFILES / canonical).resolve()
    if p.parent != PROFILES.resolve(): raise HTTPException(400, "مسار غير صالح")
    return p

async def save_upload(upload: UploadFile, dest: Path) -> None:
    ext = Path(upload.filename or "").suffix.lower()
    if ext not in ALLOWED: raise HTTPException(415, "صيغة الملف غير مدعومة؛ الصيغ المقبولة WAV/FLAC/MP3/OGG/M4A/AAC/OPUS")
    total = 0
    try:
        with dest.open("wb") as out:
            while chunk := await upload.read(1024 * 1024):
                total += len(chunk)
                if total > MAX_UPLOAD: raise HTTPException(413, f"حجم الملف يتجاوز الحد ({MAX_UPLOAD} بايت)")
                out.write(chunk)
        if total == 0: raise HTTPException(400, "الملف فارغ")
    except Exception:
        dest.unlink(missing_ok=True); raise

def load_audio(path: Path):
    try:
        audio, sr = sf.read(path, dtype="float32", always_2d=True)
        if not len(audio) or sr < 8000 or sr > 192000 or not np.isfinite(audio).all(): raise ValueError("invalid audio")
        if len(audio) > sr * 60 * 30: raise ValueError("duration limit")
        return audio, sr
    except Exception as exc:
        if path.suffix.lower() not in {".wav", ".flac"} and shutil.which("ffmpeg"):
            proc = subprocess.run(["ffmpeg", "-v", "error", "-i", str(path), "-f", "wav", "-acodec", "pcm_f32le", "-"], capture_output=True, timeout=180)
            if proc.returncode == 0:
                import io
                a, sr = sf.read(io.BytesIO(proc.stdout), dtype="float32", always_2d=True)
                if len(a) and np.isfinite(a).all() and 8000 <= sr <= 192000 and len(a) <= sr*1800: return a, sr
        raise HTTPException(422, "تعذّر فك ترميز الصوت؛ تحقق من الملف أو ثبّت ffmpeg") from exc

def source_file(folder: Path) -> Optional[Path]: return next(iter(folder.glob("source.*")), None)
def metadata(pid: str) -> dict:
    p = profile_path(pid)
    if not p.is_dir(): raise HTTPException(404, "الملف الصوتي المرجعي غير موجود")
    try: return json.loads((p / "metadata.json").read_text(encoding="utf-8"))
    except (OSError, ValueError): raise HTTPException(500, "تعذرت قراءة بيانات الملف الصوتي")

def rvc_model_paths(entry) -> tuple[str, str]:
    if isinstance(entry, str): return entry, ""
    if isinstance(entry, dict):
        model_path, index_path = entry.get("path", ""), entry.get("index", "")
        if isinstance(model_path, str) and isinstance(index_path, str): return model_path, index_path
    return "", ""

def conversion_diagnostics() -> dict:
    engine = os.getenv("VOICE_CONVERSION_ENGINE", "").strip().lower()
    template = os.getenv("VOICE_CONVERSION_COMMAND", "").strip()
    template_args = []
    command_executable = False
    try:
        template_args = shlex.split(template)
        if template_args:
            executable = template_args[0]
            command_executable = (Path(executable).is_file() and os.access(executable, os.X_OK)) if os.path.sep in executable else shutil.which(executable) is not None
    except ValueError:
        pass
    try:
        mapping = json.loads(os.getenv("RVC_MODEL_DIR", "{}"))
        if not isinstance(mapping, dict): mapping = {}
    except (TypeError, ValueError):
        mapping = {}
    model_ids = sorted(
        k for k, v in mapping.items()
        if isinstance(k, str)
        and Path(rvc_model_paths(v)[0]).is_file()
        and (not rvc_model_paths(v)[1] or Path(rvc_model_paths(v)[1]).is_file())
    )
    applio_selected = any("rvc_applio_adapter.py" in arg for arg in template_args)
    applio_root_value = os.getenv("RVC_APPLIO_ROOT", "").strip()
    applio_python_value = os.getenv("RVC_APPLIO_PYTHON", "").strip()
    applio_root = Path(applio_root_value).expanduser() if applio_root_value else None
    applio_python = (Path(applio_python_value).expanduser() if os.path.sep in applio_python_value else None) if applio_python_value else (applio_root / ".venv" / "bin" / "python" if applio_root else None)
    applio_python_ok = (applio_python.is_file() and os.access(applio_python, os.X_OK)) if applio_python else False
    if applio_python_value and os.path.sep not in applio_python_value:
        applio_python_ok = shutil.which(applio_python_value) is not None
    applio_available = bool(applio_root and (applio_root / "core.py").is_file() and applio_python_ok)
    engine_valid = engine in {"rvc", "seedvc"}
    configuration_valid = engine_valid and command_executable and (engine != "rvc" or (bool(model_ids) and (not applio_selected or applio_available)))
    return {"engine": engine, "command_configured": bool(template), "command_executable": command_executable,
            "model_ids": model_ids, "configuration_valid": configuration_valid,
            "applio_adapter_selected": applio_selected, "applio_available": applio_available}

@app.get("/health")
def health():
    diagnostics = conversion_diagnostics()
    logger.info("Conversion preflight: engine=%s command_configured=%s executable_available=%s rvc_models=%d configuration_valid=%s runtime_verified=%s",
                diagnostics["engine"] or "unset", diagnostics["command_configured"], diagnostics["command_executable"], len(diagnostics["model_ids"]), diagnostics["configuration_valid"], conversion_runtime_verified)
    return {"status": "ok", "message": "الخدمة تعمل", "demucs_configured": bool(os.getenv("DEMUCS_COMMAND")),
            "conversion_configured": diagnostics["command_configured"], "conversion_engine": diagnostics["engine"] or None,
            "conversion_command_available": diagnostics["command_executable"], "rvc_model_count": len(diagnostics["model_ids"]),
            "conversion_configuration_valid": diagnostics["configuration_valid"], "conversion_runtime_verified": conversion_runtime_verified,
            "rvc_applio_adapter_selected": diagnostics["applio_adapter_selected"], "rvc_applio_available": diagnostics["applio_available"],
            "api_key_required": bool(os.getenv("API_AUTH_TOKEN"))}

@app.middleware("http")
async def require_api_key(request: Request, call_next):
    expected = os.getenv("API_AUTH_TOKEN", "")
    if expected and request.url.path != "/health":
        supplied = request.headers.get("X-API-Key", "")
        if not hmac.compare_digest(supplied.encode("utf-8"), expected.encode("utf-8")):
            return JSONResponse(status_code=401, content={"detail": "مفتاح API غير صالح أو غير موجود"})
    return await call_next(request)

@app.get("/models")
def configured_models():
    diagnostics = conversion_diagnostics()
    return {"rvc_models": diagnostics["model_ids"], "seedvc_reference_mode": diagnostics["engine"] == "seedvc" and diagnostics["command_configured"],
            "conversion_engine": diagnostics["engine"] or None, "conversion_configuration_valid": diagnostics["configuration_valid"],
            "message": "تُعرض المعرفات المهيأة على الخادم فقط؛ لا تُحمّل أوزان من التطبيق"}

@app.post("/upload")
async def upload_source(file: UploadFile = File(...)):
    sid = uuid.uuid4().hex; folder = SESSIONS / sid; folder.mkdir(mode=0o700)
    path = folder / ("source" + Path(file.filename or "audio.wav").suffix.lower())
    try: await save_upload(file, path); load_audio(path)
    except Exception: shutil.rmtree(folder, ignore_errors=True); raise
    return {"session_id": sid, "filename": path.name, "message": "تم رفع الملف والتحقق من صيغته"}

class ProfileRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    name: str = Field(min_length=1, max_length=80)
    session_id: str = Field(min_length=1, max_length=64)
    consent_confirmed: bool
    model_id: Optional[str] = Field(default=None, min_length=1, max_length=80, pattern=r"^[A-Za-z0-9_.-]+$")

@app.post("/profiles", status_code=201)
def create_profile(req: ProfileRequest):
    if req.consent_confirmed is not True: raise HTTPException(400, "الموافقة الصريحة مطلوبة")
    name = req.name.strip()
    if not name or any(ord(c) < 32 for c in name): raise HTTPException(422, "اسم الملف الصوتي غير صالح")
    folder = session_dir(req.session_id)
    reference = folder / "vocals.wav"
    if not reference.is_file(): reference = source_file(folder)
    if reference is None or not reference.is_file(): raise HTTPException(422, "يجب رفع vocals.wav أو ملف source أولاً")
    load_audio(reference)
    pid = str(uuid.uuid4()); target = PROFILES / pid; target.mkdir(mode=0o700)
    suffix = reference.suffix.lower() if reference.suffix.lower() in ALLOWED else ".wav"
    try:
        shutil.copyfile(reference, target / ("reference" + suffix))
        data = {"id": pid, "name": name, "session_id": req.session_id, "reference_file": "reference" + suffix,
                "model_id": req.model_id, "consent_confirmed": True, "consent_terms_version": PROFILE_TERMS_VERSION}
        (target / "metadata.json").write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")
    except Exception:
        shutil.rmtree(target, ignore_errors=True); raise
    return data

@app.get("/profiles")
def list_profiles():
    result = []
    for p in PROFILES.iterdir():
        if p.is_dir():
            try: result.append(json.loads((p / "metadata.json").read_text(encoding="utf-8")))
            except (OSError, ValueError): continue
    return {"profiles": result}

@app.delete("/profiles/{profile_id}")
def delete_profile(profile_id: str):
    p = profile_path(profile_id)
    if not p.exists(): raise HTTPException(404, "الملف الصوتي المرجعي غير موجود")
    shutil.rmtree(p); return {"deleted": profile_id}

@app.post("/isolate")
def isolate(req: dict):
    sid = req.get("session_id", ""); folder = session_dir(sid)
    source = source_file(folder)
    if not source: raise HTTPException(404, "ملف المصدر غير موجود")
    template = os.getenv("DEMUCS_COMMAND", "").strip()
    if template:
        output = folder / "demucs-output"
        args = [p.format(input=str(source), output=str(output)) for p in shlex.split(template)]
        try: run = subprocess.run(args, capture_output=True, text=True, timeout=int(os.getenv("DEMUCS_TIMEOUT", "1800")))
        except (OSError, subprocess.TimeoutExpired) as e: raise HTTPException(503, f"تعذر تشغيل تكامل Demucs: {e}")
        if run.returncode != 0: raise HTTPException(502, "فشل Demucs؛ لم يتم إنشاء stems")
        stems = list(output.rglob("vocals.*"))
        if not stems: raise HTTPException(502, "انتهى Demucs دون العثور على ملف vocals")
        target = folder / "vocals.wav"; shutil.copyfile(stems[0], target)
        instrumental_stems = [p for p in output.rglob("*") if p.is_file() and p.name.lower().startswith(("no_vocals", "instrumental"))]
        instrumental_file = None
        if instrumental_stems:
            instrumental_target = folder / "instrumental.wav"
            shutil.copyfile(instrumental_stems[0], instrumental_target)
            instrumental_file = instrumental_target.name
        return {"status": "separated", "message": "أُنتج stem صوتي بواسطة تكامل Demucs المهيأ", "vocals_file": target.name, "instrumental_file": instrumental_file}
    if not req.get("fallback_instrumental", False): raise HTTPException(503, "عزل المصادر غير متاح: لم يُهيّأ Demucs. التقدير البديل اختياري وليس فصلاً للمصادر.")
    audio, sr = load_audio(source)
    if audio.shape[1] < 2: raise HTTPException(422, "تقدير الإشارة الوسطية يتطلب ملفاً ستيريو")
    mono = ((audio[:, 0] - audio[:, 1]) * 0.5).astype(np.float32); target = folder / "instrumental_estimate.wav"; sf.write(target, mono, sr)
    return {"status": "estimate_only", "message": "تقدير instrumental بسيط بإلغاء الوسط؛ ليس فصلاً للمصادر وقد يزيل أو يشوه عناصر أخرى", "file": target.name}

@app.post("/upload-vocals")
async def upload_vocals(session_id: str = Query(...), file: UploadFile = File(...)):
    folder = session_dir(session_id); target = folder / "vocals.wav"; await save_upload(file, target); load_audio(target)
    return {"message": "تم رفع المسار الصوتي", "file": target.name}

@app.post("/upload-instrumental")
async def upload_instrumental(session_id: str = Query(...), file: UploadFile = File(...)):
    folder = session_dir(session_id)
    ext = Path(file.filename or "").suffix.lower()
    target = folder / ("instrumental" + ext)
    await save_upload(file, target)
    load_audio(target)
    return {"message": "تم رفع الإيقاع/الموسيقى والتحقق من الملف", "file": target.name}

class ConvertRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    session_id: str
    profile_id: str
    consent_confirmed: bool
    pitch_semitones: float = Field(0, ge=-12, le=12)


def conversion_template(template: str, values: dict) -> list[str]:
    allowed = {"input", "output", "pitch", "reference", "model", "index"}
    try:
        args = shlex.split(template)
        import string
        for arg in args:
            for _, field, _, _ in string.Formatter().parse(arg):
                if field and field not in allowed: raise ValueError("unknown placeholder")
        return [arg.format_map(values) for arg in args]
    except (ValueError, KeyError) as exc: raise HTTPException(503, "قالب التحويل غير صالح أو يحوي placeholder غير معروف") from exc

@app.post("/convert")
def convert(req: Optional[ConvertRequest] = None, session_id: Optional[str] = Query(None), pitch_semitones: float = Query(0, ge=-12, le=12)):
    global conversion_runtime_verified
    # Legacy query form remains accepted only for the historical session+vocals workflow.
    if req is None:
        if not session_id: raise HTTPException(422, "session_id مطلوب")
        folder = session_dir(session_id); vocals = folder / "vocals.wav"
        if not vocals.is_file(): raise HTTPException(404, "ارفع ملف vocals أولاً")
        profile_id = None; pitch = pitch_semitones; reference = vocals; profile_data = None
    else:
        if req.consent_confirmed is not True: raise HTTPException(400, "الموافقة الصريحة مطلوبة")
        folder = session_dir(req.session_id); pitch = req.pitch_semitones
        input_path = folder / "vocals.wav"
        if not input_path.is_file(): input_path = source_file(folder)
        if input_path is None or not input_path.is_file(): raise HTTPException(404, "ارفع التسجيل الصوتي أولاً")
        profile_data = metadata(req.profile_id); profile_id = req.profile_id
        if not profile_data.get("consent_confirmed"): raise HTTPException(403, "الملف المرجعي غير حاصل على موافقة مسجلة")
        reference = profile_path(profile_id) / profile_data["reference_file"]
        if not any(folder.glob("instrumental.*")):
            reference_session = session_dir(profile_data["session_id"])
            stems = list(reference_session.glob("instrumental.*"))
            if stems:
                shutil.copyfile(stems[0], folder / ("instrumental" + stems[0].suffix.lower()))
    template = os.getenv("VOICE_CONVERSION_COMMAND", "").strip()
    if not template: raise HTTPException(503, "تحويل الصوت غير مهيأ: اضبط قالباً إدارياً ومحولاً وأوزاناً مرخصة")
    engine = os.getenv("VOICE_CONVERSION_ENGINE", "").strip().lower()
    if engine not in {"rvc", "seedvc"}: raise HTTPException(503, "VOICE_CONVERSION_ENGINE يجب أن يكون rvc أو seedvc")
    model_path = ""
    if engine == "rvc":
        if profile_data is None or not profile_data.get("model_id"): raise HTTPException(503, "يتطلب RVC ملفاً model_id مُهيأً من الخادم")
        try: mapping = json.loads(os.getenv("RVC_MODEL_DIR", "{}"))
        except ValueError: raise HTTPException(503, "RVC_MODEL_DIR يجب أن يكون JSON لخريطة معرفات النماذج")
        model_path, index_path = rvc_model_paths(mapping.get(profile_data["model_id"], ""))
        if not model_path or not Path(model_path).is_file(): raise HTTPException(503, "نموذج RVC المحدد غير مهيأ على الخادم")
        if index_path and not Path(index_path).is_file(): raise HTTPException(503, "ملف فهرس RVC المحدد غير مهيأ على الخادم")
    elif not reference.is_file(): raise HTTPException(503, "مرجع Seed-VC غير موجود")
    else: index_path = ""
    output = folder / "converted.wav"
    output.unlink(missing_ok=True)
    vals = {"input": str(input_path if req else vocals), "output": str(output), "pitch": str(pitch), "reference": str(reference), "model": model_path, "index": index_path}
    args = conversion_template(template, vals)
    timeout = int(os.getenv("CONVERSION_TIMEOUT", "1800"))
    started = time.monotonic()
    logger.info("Starting voice conversion: engine=%s", engine)
    try: run = subprocess.run(args, capture_output=True, text=True, timeout=timeout)
    except (OSError, subprocess.TimeoutExpired) as e:
        logger.warning("Voice conversion process did not complete: engine=%s error_type=%s", engine, type(e).__name__)
        output.unlink(missing_ok=True)
        raise HTTPException(503, f"تعذر تشغيل محول الصوت: {e}")
    if run.returncode != 0 or not output.is_file():
        logger.error("Voice conversion returned no valid output: engine=%s returncode=%d output_exists=%s", engine, run.returncode, output.is_file())
        output.unlink(missing_ok=True)
        raise HTTPException(502, "فشل محول الصوت؛ لا يوجد ناتج صالح")
    try: load_audio(output)
    except HTTPException:
        logger.error("Voice conversion output failed audio validation: engine=%s", engine)
        output.unlink(missing_ok=True)
        raise
    logger.info("Voice conversion completed: engine=%s elapsed_seconds=%.2f", engine, time.monotonic() - started)
    conversion_runtime_verified = True
    return {"session_id": folder.name, "message": "اكتمل التحويل عبر المحول المهيأ؛ لا يوجد ضمان لمطابقة الهوية أو الأمانة الصوتية", "file": output.name}

@app.get("/files/{session_id}/{filename}")
def get_file(session_id: str, filename: str):
    if filename not in {"vocals.wav", "converted.wav", "instrumental_estimate.wav", "render.wav", "render.mp3"}: raise HTTPException(400, "اسم الملف غير مسموح")
    path = session_dir(session_id) / filename
    if not path.is_file(): raise HTTPException(404, "الملف غير موجود")
    media = "audio/mpeg" if filename.endswith(".mp3") else "audio/wav"
    return FileResponse(path, media_type=media, filename=filename)

@app.delete("/sessions/{session_id}")
def delete_session(session_id: str):
    p = session_dir(session_id); shutil.rmtree(p); return {"deleted": session_id}

@app.get("/analyze")
def analyze(session_id: str = Query(...)):
    folder = session_dir(session_id); source = source_file(folder)
    if not source: raise HTTPException(404, "ملف المصدر غير موجود")
    audio, sr = load_audio(source); mono = audio.mean(axis=1)
    result = {"sample_rate": sr, "channels": int(audio.shape[1]), "duration_seconds": round(len(audio)/sr, 3), "peak_dbfs": round(float(20*np.log10(max(np.max(np.abs(audio)), 1e-9))), 2), "rms_dbfs": round(float(20*np.log10(max(np.sqrt(np.mean(audio**2)), 1e-9))), 2), "message": "تحليل أساسي؛ تقديرات الطبقة والمفتاح والطابع الصوتي تقريبية"}
    try:
        import librosa
        if len(mono) < max(2048, int(sr * 0.1)): raise ValueError("audio too short")
        y = mono
        f0, voiced, _ = librosa.pyin(y, fmin=librosa.note_to_hz("C2"), fmax=librosa.note_to_hz("C7"), sr=sr)
        pitches = f0[voiced & np.isfinite(f0)]; result["pitch_median_hz"] = round(float(np.median(pitches)), 2) if len(pitches) else None
        tempo, _ = librosa.beat.beat_track(y=y, sr=sr); result["bpm_estimate"] = round(float(np.asarray(tempo).flat[0]), 1)
        chroma = librosa.feature.chroma_stft(y=y, sr=sr).mean(axis=1); keys = ["C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"]
        result["key_estimate"] = keys[int(np.argmax(chroma))] + " (تقريبي؛ دون تحديد موثوق للمقام الكبير/الصغير)"
        result["timbre_spectral_centroid_hz"] = round(float(librosa.feature.spectral_centroid(y=y, sr=sr).mean()), 1); result["analysis_backend"] = "librosa"
    except ImportError: result.update({"analysis_backend": "basic", "note": "ثبت librosa لإضافة تقديرات الطبقة/BPM/المفتاح والطابع الطيفي"})
    except Exception: result.update({"analysis_backend": "basic", "note": "التسجيل قصير أو تعذر تقدير الخصائص الصوتية؛ عُرض التحليل الأساسي فقط"})
    return result

class RenderRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")
    session_id: str
    input_file: str = Field("source", pattern="^(source|vocals|converted)$")
    pitch_semitones: float = Field(0, ge=-12, le=12, allow_inf_nan=False)
    reverb: float = Field(0, ge=0, le=1, allow_inf_nan=False)
    delay: float = Field(0, ge=0, le=1, allow_inf_nan=False)
    chorus_voices: int = Field(0, ge=0, le=6)
    low_db: float = Field(0, ge=-12, le=12, allow_inf_nan=False); mid_db: float = Field(0, ge=-12, le=12, allow_inf_nan=False); high_db: float = Field(0, ge=-12, le=12, allow_inf_nan=False)
    normalize: bool = True
    instrumental_enabled: bool = False
    music_gain: float = Field(0.35, ge=0, le=1, allow_inf_nan=False)
    format: str = Field("wav", pattern="^(wav|mp3)$")

@app.post("/render")
def render(req: RenderRequest):
    folder = session_dir(req.session_id); source = folder / (req.input_file + ".wav")
    if req.input_file == "source": source = source_file(folder)
    if source is None or not source.exists(): raise HTTPException(404, "ملف الإدخال غير موجود")
    audio, sr = load_audio(source)
    from dsp_mastering import master
    try: out = master(audio, sr, semitones=req.pitch_semitones, reverb_amount=req.reverb, delay_amount=req.delay, chorus_voices=req.chorus_voices, low_db=req.low_db, mid_db=req.mid_db, high_db=req.high_db, normalize=req.normalize)
    except (ValueError, RuntimeError) as e: raise HTTPException(422, str(e))
    if req.instrumental_enabled:
        instrumental = next(iter(folder.glob("instrumental.*")), None)
        if instrumental is None: raise HTTPException(422, "دمج الموسيقى مطلوب لكن لم يُرفع أو يُفصل instrumental لهذه الجلسة")
        backing, backing_sr = load_audio(instrumental)
        if backing_sr != sr:
            from scipy.signal import resample_poly
            from math import gcd
            divisor = gcd(sr, backing_sr)
            backing = resample_poly(backing, sr // divisor, backing_sr // divisor, axis=0).astype(np.float32)
        if backing.shape[1] == 1 and out.shape[1] > 1: backing = np.repeat(backing, out.shape[1], axis=1)
        if out.shape[1] == 1 and backing.shape[1] > 1: backing = backing.mean(axis=1, keepdims=True)
        if backing.shape[1] != out.shape[1]: raise HTTPException(422, "عدد قنوات instrumental غير متوافق مع التسجيل")
        if len(backing) < len(out): backing = np.tile(backing, (math.ceil(len(out) / max(1, len(backing))), 1))
        backing = backing[:len(out)]
        out = np.clip(out * (1.0 - req.music_gain * 0.5) + backing * req.music_gain * 0.5, -1.0, 1.0).astype(np.float32)
    wav = folder / "render.wav"; sf.write(wav, out, sr, subtype="PCM_16")
    if req.format == "wav": return FileResponse(wav, media_type="audio/wav", filename="render.wav")
    if not shutil.which("ffmpeg"): raise HTTPException(503, "تصدير MP3 يتطلب ffmpeg؛ ملف WAV محفوظ في الجلسة")
    mp3 = folder / "render.mp3"
    run = subprocess.run(["ffmpeg", "-y", "-v", "error", "-i", str(wav), "-codec:a", "libmp3lame", "-q:a", "2", str(mp3)], capture_output=True, timeout=180)
    if run.returncode: raise HTTPException(502, "فشل تصدير MP3")
    return FileResponse(mp3, media_type="audio/mpeg", filename="render.mp3")
