import io
import json
import os
import sys
import uuid
from pathlib import Path
import numpy as np
import pytest
import soundfile as sf
from fastapi.testclient import TestClient
import app as backend
from dsp_mastering import chorus, delay, eq_3band, reverb

client = TestClient(backend.app)

@pytest.fixture(autouse=True)
def reset_runtime_conversion_status():
    backend.conversion_runtime_verified = False
    yield
    backend.conversion_runtime_verified = False

def wav_bytes(sr=22050, seconds=0.25, channels=2):
    t = np.arange(int(sr*seconds))/sr
    x = 0.15*np.sin(2*np.pi*440*t)
    a = np.column_stack([x]*channels).astype(np.float32)
    buf = io.BytesIO(); sf.write(buf, a, sr, format="WAV"); return buf.getvalue()

def setup_storage(tmp_path, monkeypatch):
    sessions, profiles = tmp_path / "sessions", tmp_path / "profiles"
    sessions.mkdir(exist_ok=True); profiles.mkdir(exist_ok=True)
    monkeypatch.setattr(backend, "SESSIONS", sessions); monkeypatch.setattr(backend, "PROFILES", profiles)
    return sessions, profiles

def uploaded_session(tmp_path, monkeypatch):
    setup_storage(tmp_path, monkeypatch)
    r = client.post('/upload', files={'file': ('track.wav', wav_bytes(), 'audio/wav')})
    assert r.status_code == 200, r.text
    return r.json()["session_id"]

def test_health():
    r = client.get('/health'); assert r.status_code == 200 and r.json()['status'] == 'ok'
    assert r.json()['conversion_runtime_verified'] is False

def test_health_reports_rvc_configuration_without_leaking_model_paths(tmp_path, monkeypatch):
    model = tmp_path / 'permitted-checkpoint.pth'; model.write_bytes(b'checkpoint-placeholder-for-preflight-only')
    monkeypatch.setenv('VOICE_CONVERSION_ENGINE', 'rvc')
    monkeypatch.setenv('VOICE_CONVERSION_COMMAND', 'python3 /opt/rvc-adapter/infer.py --input {input} --output {output} --model {model}')
    monkeypatch.setenv('RVC_MODEL_DIR', json.dumps({'authorized-test-voice': str(model)}))
    monkeypatch.delenv('RVC_APPLIO_ROOT', raising=False)
    monkeypatch.delenv('RVC_APPLIO_PYTHON', raising=False)
    response = client.get('/health')
    assert response.status_code == 200
    info = response.json()
    assert info['conversion_configuration_valid'] is True
    assert info['conversion_engine'] == 'rvc' and info['rvc_model_count'] == 1
    assert info['conversion_runtime_verified'] is False
    assert str(tmp_path) not in response.text and 'permitted-checkpoint.pth' not in response.text

def test_health_does_not_claim_applio_ready_without_installed_engine(tmp_path, monkeypatch):
    model = tmp_path / 'authorized.pth'; model.write_bytes(b'checkpoint-placeholder-for-preflight-only')
    monkeypatch.setenv('VOICE_CONVERSION_ENGINE', 'rvc')
    monkeypatch.setenv('VOICE_CONVERSION_COMMAND', 'python3 /app/rvc_applio_adapter.py --input {input} --output {output} --model {model} --pitch {pitch}')
    monkeypatch.setenv('RVC_MODEL_DIR', json.dumps({'authorized-test-voice': str(model)}))
    monkeypatch.setenv('RVC_APPLIO_ROOT', str(tmp_path / 'Applio-not-installed'))
    monkeypatch.setenv('RVC_APPLIO_PYTHON', sys.executable)

    info = client.get('/health').json()

    assert info['rvc_applio_adapter_selected'] is True
    assert info['rvc_applio_available'] is False
    assert info['conversion_configuration_valid'] is False
    assert str(tmp_path) not in client.get('/health').text

def test_upload_analyze_render(tmp_path, monkeypatch):
    sid = uploaded_session(tmp_path, monkeypatch)
    analysis = client.get('/analyze', params={'session_id': sid})
    assert analysis.status_code == 200 and analysis.json()['channels'] == 2
    rendered = client.post('/render', json={'session_id': sid, 'format': 'wav', 'normalize': False, 'chorus_voices': 2})
    assert rendered.status_code == 200 and rendered.headers['content-type'].startswith('audio/wav')
    assert client.get(f'/files/{sid}/render.wav').status_code == 200
    assert client.get(f'/files/{sid}/../metadata.json').status_code in (400, 404)
    assert client.get(f'/files/{sid}/source.wav').status_code == 400

def test_invalid_extension_rejected():
    r = client.post('/upload', files={'file': ('track.exe', b'bad', 'application/octet-stream')}); assert r.status_code == 415

def test_unconfigured_isolation_is_not_claimed_success(tmp_path, monkeypatch):
    sid = uploaded_session(tmp_path, monkeypatch); monkeypatch.delenv('DEMUCS_COMMAND', raising=False)
    r = client.post('/isolate', json={'session_id': sid}); assert r.status_code == 503 and 'غير متاح' in r.json()['detail']

def test_profile_lifecycle_and_consent(tmp_path, monkeypatch):
    sid = uploaded_session(tmp_path, monkeypatch)
    denied = client.post('/profiles', json={'name': 'مرجع', 'session_id': sid, 'consent_confirmed': False})
    assert denied.status_code == 400
    created = client.post('/profiles', json={'name': 'مرجع', 'session_id': sid, 'consent_confirmed': True, 'model_id': 'rvc-a'})
    assert created.status_code == 201, created.text
    p = created.json(); assert uuid.UUID(p['id']) and p['consent_terms_version']
    assert (backend.PROFILES / p['id'] / p['reference_file']).is_file()
    listed = client.get('/profiles'); assert listed.status_code == 200 and listed.json()['profiles'][0]['id'] == p['id']
    assert not (backend.PROFILES / p['id'] / 'reference.wav').read_bytes() == b''
    assert client.delete('/profiles/not-a-uuid').status_code == 400
    assert client.delete(f"/profiles/{p['id']}").status_code == 200
    assert client.get('/profiles').json()['profiles'] == []

def test_profile_requires_input_and_safe_name(tmp_path, monkeypatch):
    setup_storage(tmp_path, monkeypatch)
    empty = backend.SESSIONS / 'empty'; empty.mkdir()
    assert client.post('/profiles', json={'name': '../bad', 'session_id': 'empty', 'consent_confirmed': True}).status_code == 422
    sid = uploaded_session(tmp_path, monkeypatch)
    assert client.post('/profiles', json={'name': '   ', 'session_id': sid, 'consent_confirmed': True}).status_code == 422

def test_convert_requires_consent_and_model_mapping(tmp_path, monkeypatch):
    sid = uploaded_session(tmp_path, monkeypatch)
    p = client.post('/profiles', json={'name': 'test', 'session_id': sid, 'consent_confirmed': True, 'model_id': 'not-mapped'}).json()
    monkeypatch.setenv('VOICE_CONVERSION_ENGINE', 'rvc'); monkeypatch.setenv('VOICE_CONVERSION_COMMAND', 'converter {input} {output} {model}')
    no = client.post('/convert', json={'session_id': sid, 'profile_id': p['id'], 'consent_confirmed': False})
    assert no.status_code == 400
    missing = client.post('/convert', json={'session_id': sid, 'profile_id': p['id'], 'consent_confirmed': True})
    assert missing.status_code == 503 and 'نموذج RVC' in missing.json()['detail']

def test_rvc_model_mapping_passes_checkpoint_and_matching_index(tmp_path, monkeypatch):
    sid = uploaded_session(tmp_path, monkeypatch)
    p = client.post('/profiles', json={'name': 'test', 'session_id': sid, 'consent_confirmed': True, 'model_id': 'test-voice'}).json()
    model = tmp_path / 'voice.pth'; model.write_bytes(b'checkpoint-placeholder')
    index = tmp_path / 'voice.index'; index.write_bytes(b'index-placeholder')
    monkeypatch.setenv('VOICE_CONVERSION_ENGINE', 'rvc')
    monkeypatch.setenv('RVC_MODEL_DIR', json.dumps({'test-voice': {'path': str(model), 'index': str(index)}}))
    monkeypatch.setenv('VOICE_CONVERSION_COMMAND', 'adapter --model {model} --index {index} --input {input} --output {output} --pitch {pitch}')
    calls = []
    class Result: returncode = 0
    def fake_run(args, **kwargs):
        calls.append(args)
        sf.write(args[args.index('--output') + 1], np.zeros((8000, 1), np.float32), 22050)
        return Result()
    monkeypatch.setattr(backend.subprocess, 'run', fake_run)

    response = client.post('/convert', json={'session_id': sid, 'profile_id': p['id'], 'consent_confirmed': True})

    assert response.status_code == 200
    assert calls[0][calls[0].index('--model') + 1] == str(model)
    assert calls[0][calls[0].index('--index') + 1] == str(index)

def test_convert_template_unknown_placeholder_and_mock_success(tmp_path, monkeypatch):
    sid = uploaded_session(tmp_path, monkeypatch)
    p = client.post('/profiles', json={'name': 'test', 'session_id': sid, 'consent_confirmed': True}).json()
    monkeypatch.setenv('VOICE_CONVERSION_ENGINE', 'seedvc')
    monkeypatch.setenv('VOICE_CONVERSION_COMMAND', 'converter {input} {output} {nope}')
    req = {'session_id': sid, 'profile_id': p['id'], 'consent_confirmed': True}
    bad = client.post('/convert', json=req); assert bad.status_code == 503
    monkeypatch.setenv('VOICE_CONVERSION_COMMAND', 'converter --input {input} --output {output} --reference {reference} --pitch {pitch}')
    calls = []
    class Result: returncode = 0
    def fake_run(args, **kwargs):
        calls.append((args, kwargs)); sf.write(args[args.index('--output') + 1], np.zeros((8000, 1), np.float32), 22050); return Result()
    monkeypatch.setattr(backend.subprocess, 'run', fake_run)
    ok = client.post('/convert', json=req)
    assert ok.status_code == 200 and ok.json()['session_id'] == sid and ok.json()['file'] == 'converted.wav'
    preview = client.get(f"/files/{sid}/converted.wav")
    assert preview.status_code == 200 and preview.headers['content-type'].startswith('audio/wav') and len(preview.content) > 44
    assert '--reference' in calls[0][0] and '--input' in calls[0][0]

@pytest.mark.integration
def test_real_rvc_conversion_with_installed_engine_and_checkpoint(tmp_path, monkeypatch):
    """Runs the configured RVC subprocess against a real checkpoint and authorized WAV sample."""
    if os.getenv("VOICE_CONVERSION_ENGINE", "").strip().lower() != "rvc":
        pytest.skip("Set VOICE_CONVERSION_ENGINE=rvc to run the real RVC integration test")
    command = os.getenv("VOICE_CONVERSION_COMMAND", "").strip()
    model_id = os.getenv("RVC_INTEGRATION_MODEL_ID", "").strip()
    sample_value = os.getenv("RVC_INTEGRATION_INPUT", "").strip()
    if not command or not model_id or not sample_value:
        pytest.skip("Set VOICE_CONVERSION_COMMAND, RVC_INTEGRATION_MODEL_ID, and RVC_INTEGRATION_INPUT for a real run")

    try:
        model_map = json.loads(os.getenv("RVC_MODEL_DIR", "{}"))
    except ValueError as exc:
        pytest.fail(f"RVC_MODEL_DIR is not valid JSON: {exc}")
    model_entry = model_map.get(model_id, "")
    model_value = model_entry if isinstance(model_entry, str) else model_entry.get("path", "") if isinstance(model_entry, dict) else ""
    index_value = model_entry.get("index", "") if isinstance(model_entry, dict) else ""
    model_path = Path(model_value)
    sample_path = Path(sample_value)
    assert model_path.is_file(), f"RVC checkpoint is missing for configured model id: {model_id}"
    if index_value:
        assert Path(index_value).is_file(), f"RVC index is missing for configured model id: {model_id}"
    assert sample_path.is_file(), "RVC integration WAV input does not exist"
    assert sample_path.suffix.lower() == ".wav", "RVC integration sample must be WAV"

    setup_storage(tmp_path, monkeypatch)
    headers = {"X-API-Key": os.environ["API_AUTH_TOKEN"]} if os.getenv("API_AUTH_TOKEN") else {}
    uploaded = client.post("/upload", files={"file": (sample_path.name, sample_path.read_bytes(), "audio/wav")}, headers=headers)
    assert uploaded.status_code == 200, uploaded.text
    session_id = uploaded.json()["session_id"]
    profile_response = client.post("/profiles", json={
        "name": "RVC integration test",
        "session_id": session_id,
        "consent_confirmed": True,
        "model_id": model_id,
    }, headers=headers)
    assert profile_response.status_code == 201, profile_response.text

    converted = client.post("/convert", json={
        "session_id": session_id,
        "profile_id": profile_response.json()["id"],
        "consent_confirmed": True,
        "pitch_semitones": 0,
    }, headers=headers)
    assert converted.status_code == 200, converted.text
    output = client.get(f"/files/{session_id}/converted.wav", headers=headers)
    assert output.status_code == 200 and output.headers["content-type"].startswith("audio/wav")
    assert len(output.content) > 44
    assert client.get("/health").json()["conversion_runtime_verified"] is True

def test_legacy_convert_session_vocals(tmp_path, monkeypatch):
    sid = uploaded_session(tmp_path, monkeypatch)
    client.post('/upload-vocals', params={'session_id': sid}, files={'file': ('v.wav', wav_bytes(), 'audio/wav')})
    monkeypatch.delenv('VOICE_CONVERSION_COMMAND', raising=False)
    assert client.post('/convert', params={'session_id': sid}).status_code == 503

def test_session_delete_and_traversal(tmp_path, monkeypatch):
    sid = uploaded_session(tmp_path, monkeypatch)
    assert client.get('/analyze', params={'session_id': '../profiles'}).status_code == 400
    assert client.delete('/sessions/../profiles').status_code in (400, 404, 405)
    assert client.delete(f'/sessions/{sid}').status_code == 200

def test_short_analysis_is_basic_not_500(tmp_path, monkeypatch):
    sessions, _ = setup_storage(tmp_path, monkeypatch); sid = 'short'; folder = sessions / sid; folder.mkdir()
    sf.write(folder / 'source.wav', np.zeros((100, 1), np.float32), 22050)
    r = client.get('/analyze', params={'session_id': sid}); assert r.status_code == 200 and r.json()['analysis_backend'] == 'basic'

def test_render_validation_and_cors_delete(tmp_path, monkeypatch):
    sid = uploaded_session(tmp_path, monkeypatch)
    assert client.post('/render', content='{"session_id":"' + sid + '","delay":"NaN"}', headers={'content-type': 'application/json'}).status_code == 422
    response = client.options('/profiles/x', headers={'Origin': 'http://localhost:7860', 'Access-Control-Request-Method': 'DELETE'})
    assert 'DELETE' in response.headers.get('access-control-allow-methods', '')

def test_dsp_shapes_and_parameter_validation():
    x = np.zeros((12000, 2), np.float32); x[0, :] = .2
    for out in (chorus(x, 22050, voices=4), reverb(x, 22050), eq_3band(x, 22050), delay(x, 22050)):
        assert out.ndim == 2 and np.isfinite(out).all()
    import pytest
    with pytest.raises(ValueError): chorus(x, 22050, voices=7)

def test_profile_requires_explicit_consent_and_can_be_deleted(tmp_path, monkeypatch):
    sessions = tmp_path / "sessions"
    profiles = tmp_path / "profiles"
    sessions.mkdir(); profiles.mkdir()
    monkeypatch.setattr(backend, "SESSIONS", sessions)
    monkeypatch.setattr(backend, "PROFILES", profiles)
    upload = client.post('/upload', files={'file': ('reference.wav', wav_bytes(), 'audio/wav')})
    sid = upload.json()['session_id']
    denied = client.post('/profiles', json={'session_id': sid, 'name': 'صوت تجريبي', 'consent_confirmed': False})
    assert denied.status_code == 400
    created = client.post('/profiles', json={'session_id': sid, 'name': 'صوت تجريبي', 'consent_confirmed': True})
    assert created.status_code == 201, created.text
    profile_id = created.json()['id']
    assert client.get('/profiles').json()['profiles'][0]['name'] == 'صوت تجريبي'
    assert client.delete(f'/profiles/{profile_id}').status_code == 200
    assert client.get('/profiles').json()['profiles'] == []

def test_api_authentication_is_enforced_when_configured(monkeypatch):
    monkeypatch.setenv('API_AUTH_TOKEN', 'test-secret')
    assert client.get('/health').status_code == 200
    assert client.get('/profiles').status_code == 401
    assert client.get('/profiles', headers={'X-API-Key': 'test-secret'}).status_code == 200

def test_model_listing_never_exposes_server_paths(tmp_path, monkeypatch):
    model = tmp_path / 'voice.pth'; model.write_bytes(b'test')
    monkeypatch.setenv('RVC_MODEL_DIR', __import__('json').dumps({'voice-a': str(model)}))
    response = client.get('/models')
    assert response.status_code == 200
    assert response.json()['rvc_models'] == ['voice-a']
    assert str(tmp_path) not in response.text

def test_render_can_mix_uploaded_instrumental(tmp_path, monkeypatch):
    monkeypatch.setattr(backend, 'SESSIONS', tmp_path)
    up = client.post('/upload', files={'file': ('track.wav', wav_bytes(), 'audio/wav')})
    sid = up.json()['session_id']
    added = client.post('/upload-instrumental', params={'session_id': sid}, files={'file': ('beat.wav', wav_bytes(), 'audio/wav')})
    assert added.status_code == 200
    rendered = client.post('/render', json={'session_id': sid, 'input_file': 'source', 'format': 'wav', 'normalize': False, 'instrumental_enabled': True, 'music_gain': .25})
    assert rendered.status_code == 200 and rendered.headers['content-type'].startswith('audio/wav')
