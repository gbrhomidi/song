import sys
from pathlib import Path
from types import SimpleNamespace

import pytest

import rvc_applio_adapter as adapter


def configure_runtime(tmp_path, monkeypatch):
    root = tmp_path / "Applio"
    root.mkdir()
    (root / "core.py").write_text("# fake CLI marker for command construction only\n", encoding="utf-8")
    monkeypatch.setenv("RVC_APPLIO_ROOT", str(root))
    monkeypatch.setenv("RVC_APPLIO_PYTHON", sys.executable)
    monkeypatch.delenv("RVC_INDEX_DIR", raising=False)
    return root


def test_build_command_uses_official_applio_flags_and_sibling_index(tmp_path, monkeypatch):
    root = configure_runtime(tmp_path, monkeypatch)
    source = tmp_path / "input.wav"
    source.write_bytes(b"wav")
    model = tmp_path / "voice.pth"
    model.write_bytes(b"checkpoint")
    index = tmp_path / "voice.index"
    index.write_bytes(b"index")
    output = tmp_path / "out" / "converted.wav"

    command, cwd = adapter.build_command(str(source), str(output), str(model), "-2")

    assert cwd == root
    assert command[:3] == [sys.executable, str(root / "core.py"), "infer"]
    assert command[command.index("--input-path") + 1] == str(source)
    assert command[command.index("--output-path") + 1] == str(output)
    assert command[command.index("--pth-path") + 1] == str(model)
    assert command[command.index("--index-path") + 1] == str(index)
    assert command[command.index("--pitch") + 1] == "-2"
    assert command[command.index("--export-format") + 1] == "WAV"
    assert output.parent.is_dir()


def test_build_command_allows_absent_index_as_empty_cli_argument(tmp_path, monkeypatch):
    configure_runtime(tmp_path, monkeypatch)
    source = tmp_path / "input.wav"
    source.write_bytes(b"wav")
    model = tmp_path / "voice.pth"
    model.write_bytes(b"checkpoint")

    command, _ = adapter.build_command(str(source), str(tmp_path / "out.wav"), str(model), "0")

    assert command[command.index("--index-path") + 1] == ""


def test_build_command_rejects_nonexistent_or_non_pth_checkpoint(tmp_path, monkeypatch):
    configure_runtime(tmp_path, monkeypatch)
    source = tmp_path / "input.wav"
    source.write_bytes(b"wav")

    with pytest.raises(RuntimeError, match="existing .pth"):
        adapter.build_command(str(source), str(tmp_path / "out.wav"), str(tmp_path / "voice.index"), "0")


def test_build_command_validates_tuning_parameters(tmp_path, monkeypatch):
    configure_runtime(tmp_path, monkeypatch)
    source = tmp_path / "input.wav"
    source.write_bytes(b"wav")
    model = tmp_path / "voice.pth"
    model.write_bytes(b"checkpoint")
    monkeypatch.setenv("RVC_INDEX_RATE", "1.5")

    with pytest.raises(ValueError, match="RVC_INDEX_RATE"):
        adapter.build_command(str(source), str(tmp_path / "out.wav"), str(model), "0")


def test_check_installation_detects_cli_options(tmp_path, monkeypatch):
    root = configure_runtime(tmp_path, monkeypatch)
    result = SimpleNamespace(returncode=0, stdout="--input-path --output-path --pth-path --index-path --f0-method --export-format", stderr="")
    calls = []
    monkeypatch.setattr(adapter.subprocess, "run", lambda *args, **kwargs: calls.append((args, kwargs)) or result)

    assert adapter.check_installation() == 0
    assert calls[0][0][0] == [sys.executable, str(root / "core.py"), "infer", "--help"]
    assert calls[0][1]["cwd"] == str(root)


def test_check_installation_rejects_incompatible_cli(tmp_path, monkeypatch):
    configure_runtime(tmp_path, monkeypatch)
    result = SimpleNamespace(returncode=0, stdout="usage without expected flags", stderr="")
    monkeypatch.setattr(adapter.subprocess, "run", lambda *args, **kwargs: result)

    assert adapter.check_installation() == 2
