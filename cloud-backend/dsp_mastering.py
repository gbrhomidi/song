"""CPU-friendly audio DSP utilities. Audio arrays use (frames, channels), float32 in [-1, 1]."""
from __future__ import annotations

import numpy as np
from scipy import signal


def _audio(x: np.ndarray) -> np.ndarray:
    a = np.asarray(x, dtype=np.float32)
    if a.ndim == 1:
        a = a[:, None]
    if a.ndim != 2 or not a.size:
        raise ValueError("الصوت يجب أن يكون مصفوفة غير فارغة (إطارات، قنوات)")
    return np.clip(a, -1.0, 1.0)


def pitch_shift(audio: np.ndarray, sr: int, semitones: float) -> np.ndarray:
    """Pitch shift while preserving duration; requires optional librosa."""
    if abs(semitones) < 1e-8:
        return _audio(audio).copy()
    try:
        import librosa
    except ImportError as exc:
        raise RuntimeError("ميزة تغيير الطبقة تتطلب تثبيت librosa") from exc
    a = _audio(audio)
    shifted = [librosa.effects.pitch_shift(y=a[:, i], sr=sr, n_steps=float(semitones)) for i in range(a.shape[1])]
    return np.stack(shifted, axis=1).astype(np.float32)


def delay(audio: np.ndarray, sr: int, seconds: float = 0.24, feedback: float = 0.28, repeats: int = 4) -> np.ndarray:
    a = _audio(audio)
    if seconds <= 0 or not 0 <= feedback < 0.9 or not 1 <= repeats <= 12:
        raise ValueError("إعدادات التأخير غير صالحة")
    n = int(seconds * sr)
    out = np.zeros((len(a) + n * repeats, a.shape[1]), dtype=np.float32)
    out[:len(a)] += a
    for k in range(1, repeats + 1):
        out[k*n:k*n+len(a)] += a * (feedback ** k)
    return np.tanh(out).astype(np.float32)


def reverb(audio: np.ndarray, sr: int, room: float = 0.35) -> np.ndarray:
    a = _audio(audio)
    if not 0 <= room <= 0.95:
        raise ValueError("room يجب أن يكون بين 0 و0.95")
    taps = [0.029, 0.037, 0.043, 0.053]
    out = a.copy()
    for i, sec in enumerate(taps):
        d = max(1, int(sec * sr))
        gain = room * (0.58 ** i) / (i + 1)
        wet = np.pad(a, ((d, 0), (0, 0)))[:len(out)]
        out += wet * gain
    return np.tanh(out).astype(np.float32)


def chorus(audio: np.ndarray, sr: int, voices: int = 5, depth_ms: float = 9.0, rate_hz: float = 0.32) -> np.ndarray:
    """Simple modulated-delay thickener (2–6 virtual voices)."""
    if not 2 <= voices <= 6 or not 1 <= depth_ms <= 25 or not 0.05 <= rate_hz <= 3:
        raise ValueError("إعدادات الكورس خارج النطاق المسموح")
    a = _audio(audio)
    n = len(a)
    t = np.arange(n, dtype=np.float64) / sr
    out = a.copy()
    for v in range(voices):
        phase = 2 * np.pi * v / voices
        lag = (0.012 + (depth_ms / 1000) * (0.5 + 0.5*np.sin(2*np.pi*rate_hz*t + phase))) * sr
        idx = np.maximum(0, np.arange(n) - lag).astype(np.int64)
        frac = np.maximum(0, np.arange(n) - lag) - idx
        j = np.maximum(idx - 1, 0)
        wet = a[idx] * (1-frac[:, None]) + a[j] * frac[:, None]
        out += wet * (0.22 / voices)
    return np.tanh(out).astype(np.float32)


def eq_3band(audio: np.ndarray, sr: int, low_db: float = 0, mid_db: float = 0, high_db: float = 0) -> np.ndarray:
    if any(not -12 <= x <= 12 for x in (low_db, mid_db, high_db)):
        raise ValueError("قيم EQ يجب أن تكون بين -12 و+12 dB")
    a = _audio(audio)
    nyq = sr / 2
    if nyq <= 1600:
        raise ValueError("معدل العينة منخفض جداً للمعادل ثلاثي النطاقات")
    low = signal.butter(2, min(250, nyq*.4), fs=sr, output="sos", btype="lowpass")
    high = signal.butter(2, min(2500, nyq*.8), fs=sr, output="sos", btype="highpass")
    lo = signal.sosfiltfilt(low, a, axis=0) if len(a) > 16 else signal.sosfilt(low, a, axis=0)
    hi = signal.sosfiltfilt(high, a, axis=0) if len(a) > 16 else signal.sosfilt(high, a, axis=0)
    mid = a - lo - hi
    out = lo * 10**(low_db/20) + mid * 10**(mid_db/20) + hi * 10**(high_db/20)
    return np.tanh(out).astype(np.float32)


def loudness_normalize(audio: np.ndarray, sr: int, target_lufs: float = -14.0) -> np.ndarray:
    a = _audio(audio)
    if not -24 <= target_lufs <= -9:
        raise ValueError("هدف LUFS يجب أن يكون بين -24 و-9")
    try:
        import pyloudnorm as pyln
        meter = pyln.Meter(sr)
        loudness = meter.integrated_loudness(a)
        out = pyln.normalize.loudness(a, loudness, target_lufs)
    except ImportError:
        # RMS fallback is deliberately not represented as LUFS metering.
        rms = float(np.sqrt(np.mean(a*a)))
        if rms < 1e-8:
            return a.copy()
        out = a * min(10**((target_lufs + 14)/20) / rms, 8.0)
    return np.clip(out, -1, 1).astype(np.float32)


def master(audio: np.ndarray, sr: int, *, semitones: float = 0, reverb_amount: float = 0,
           delay_amount: float = 0, chorus_voices: int = 0, low_db: float = 0,
           mid_db: float = 0, high_db: float = 0, normalize: bool = True) -> np.ndarray:
    a = _audio(audio)
    if not -12 <= semitones <= 12:
        raise ValueError("تغيير الطبقة المسموح من -12 إلى +12 نصف نغمة")
    if semitones:
        a = pitch_shift(a, sr, semitones)
    if any(not 0 <= x <= 1 for x in (reverb_amount, delay_amount)):
        raise ValueError("مقادير التأثيرات يجب أن تكون بين صفر وواحد")
    if reverb_amount:
        a = reverb(a, sr, reverb_amount)
    if delay_amount:
        a = delay(a, sr, feedback=0.1 + 0.5*delay_amount)
    if chorus_voices:
        a = chorus(a, sr, chorus_voices)
    a = eq_3band(a, sr, low_db, mid_db, high_db)
    return loudness_normalize(a, sr) if normalize else np.clip(a, -1, 1).astype(np.float32)
