import io
import numpy as np
import soundfile as sf
from fastapi.testclient import TestClient
import app as backend
from dsp_mastering import chorus, delay, eq_3band, reverb

client = TestClient(backend.app)

def wav_bytes(sr=22050, seconds=0.25, channels=2):
    t = np.arange(int(sr*seconds))/sr
    x = 0.15*np.sin(2*np.pi*440*t)
    a = np.column_stack([x]*channels).astype(np.float32)
    buf = io.BytesIO(); sf.write(buf, a, sr, format="WAV"); return buf.getvalue()

def test_health():
    r = client.get('/health')
    assert r.status_code == 200 and r.json()['status'] == 'ok'

def test_upload_analyze_render(tmp_path, monkeypatch):
    monkeypatch.setattr(backend, 'SESSIONS', tmp_path)
    up = client.post('/upload', files={'file': ('track.wav', wav_bytes(), 'audio/wav')})
    assert up.status_code == 200, up.text
    sid = up.json()['session_id']
    analysis = client.get('/analyze', params={'session_id': sid})
    assert analysis.status_code == 200 and analysis.json()['channels'] == 2
    rendered = client.post('/render', json={'session_id': sid, 'format': 'wav', 'normalize': False, 'chorus_voices': 2})
    assert rendered.status_code == 200 and rendered.headers['content-type'].startswith('audio/wav')

def test_invalid_extension_rejected():
    r = client.post('/upload', files={'file': ('track.exe', b'bad', 'application/octet-stream')})
    assert r.status_code == 415

def test_unconfigured_isolation_is_not_claimed_success(tmp_path, monkeypatch):
    monkeypatch.setattr(backend, 'SESSIONS', tmp_path)
    monkeypatch.delenv('DEMUCS_COMMAND', raising=False)
    up = client.post('/upload', files={'file': ('track.wav', wav_bytes(), 'audio/wav')})
    r = client.post('/isolate', json={'session_id': up.json()['session_id']})
    assert r.status_code == 503 and 'غير متاح' in r.json()['detail']

def test_unconfigured_conversion_explicit(tmp_path, monkeypatch):
    monkeypatch.setattr(backend, 'SESSIONS', tmp_path)
    monkeypatch.delenv('VOICE_CONVERSION_COMMAND', raising=False)
    up = client.post('/upload', files={'file': ('track.wav', wav_bytes(), 'audio/wav')})
    sid = up.json()['session_id']
    client.post('/upload-vocals', params={'session_id': sid}, files={'file': ('vocals.wav', wav_bytes(), 'audio/wav')})
    r = client.post('/convert', params={'session_id': sid})
    assert r.status_code == 503 and 'أوزاناً' in r.json()['detail']

def test_dsp_shapes_and_parameter_validation():
    x = np.zeros((12000, 2), np.float32); x[0, :] = .2
    for out in (chorus(x, 22050, voices=4), reverb(x, 22050), eq_3band(x, 22050), delay(x, 22050)):
        assert out.ndim == 2 and np.isfinite(out).all()
    import pytest
    with pytest.raises(ValueError): chorus(x, 22050, voices=7)
