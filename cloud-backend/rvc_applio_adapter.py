#!/usr/bin/env python3
"""Thin, argument-safe bridge from the FastAPI backend to Applio's RVC CLI.

Applio is installed separately so the lightweight API environment does not
inherit the engine's large ML dependency set. No model weights are bundled.
"""
from __future__ import annotations

import argparse
import os
import shutil
import subprocess
import sys
from pathlib import Path

F0_METHODS = {"rmvpe", "crepe", "fcpe", "hybrid[crepe+rmvpe]", "hybrid[crepe+fcpe]", "hybrid[rmvpe+fcpe]", "hybrid[crepe+rmvpe+fcpe]"}


def _bounded_float(name: str, default: float, low: float, high: float) -> str:
    raw = os.getenv(name, str(default))
    try:
        value = float(raw)
    except ValueError as exc:
        raise ValueError(f"{name} must be a number") from exc
    if not low <= value <= high:
        raise ValueError(f"{name} must be between {low} and {high}")
    return str(value)


def _applio_paths() -> tuple[Path, str]:
    root_value = os.getenv("RVC_APPLIO_ROOT", "").strip()
    if not root_value:
        raise RuntimeError("RVC_APPLIO_ROOT is not configured")
    root = Path(root_value).expanduser().resolve()
    if not (root / "core.py").is_file():
        raise RuntimeError("Applio core.py was not found under RVC_APPLIO_ROOT")

    configured_python = os.getenv("RVC_APPLIO_PYTHON", "").strip()
    if configured_python:
        python = str(Path(configured_python).expanduser()) if os.path.sep in configured_python else shutil.which(configured_python)
    else:
        candidate = root / ".venv" / "bin" / "python"
        python = str(candidate) if candidate.is_file() else shutil.which("python3")
    if not python or not Path(python).is_file() or not os.access(python, os.X_OK):
        raise RuntimeError("Applio's Python interpreter is missing or not executable")
    return root, str(python)


def _index_for_model(model_path: Path, explicit_index: str = "") -> str:
    if explicit_index:
        index = Path(explicit_index).expanduser().resolve()
        if not index.is_file() or index.suffix.lower() != ".index":
            raise RuntimeError("Configured RVC index must be an existing .index file")
        return str(index)
    sibling = model_path.with_suffix(".index")
    if sibling.is_file():
        return str(sibling)
    index_dir_value = os.getenv("RVC_INDEX_DIR", "").strip()
    if not index_dir_value:
        return ""
    index_dir = Path(index_dir_value).expanduser()
    if not index_dir.is_dir():
        raise RuntimeError("RVC_INDEX_DIR is configured but does not exist")
    matches = sorted(index_dir.glob(f"{model_path.stem}*.index"))
    if len(matches) > 1:
        exact = [p for p in matches if p.stem == model_path.stem]
        if len(exact) == 1:
            return str(exact[0])
        raise RuntimeError("Multiple RVC index files match this model; keep one unambiguous index")
    return str(matches[0]) if matches else ""


def build_command(input_path: str, output_path: str, model_value: str, pitch: str, explicit_index: str = "") -> tuple[list[str], Path]:
    root, python = _applio_paths()
    source = Path(input_path).expanduser().resolve()
    model = Path(model_value).expanduser().resolve()
    output = Path(output_path).expanduser().resolve()
    if not source.is_file():
        raise RuntimeError("Input audio file does not exist")
    if not model.is_file() or model.suffix.lower() != ".pth":
        raise RuntimeError("Configured RVC model must be an existing .pth inference checkpoint")
    try:
        pitch_value = float(pitch)
    except ValueError as exc:
        raise ValueError("pitch must be numeric") from exc
    if not -24 <= pitch_value <= 24:
        raise ValueError("pitch must be between -24 and 24 semitones")
    pitch_cli = int((abs(pitch_value) + 0.5) // 1) * (1 if pitch_value >= 0 else -1)

    f0_method = os.getenv("RVC_F0_METHOD", "rmvpe").strip().lower()
    if f0_method not in F0_METHODS:
        raise ValueError(f"RVC_F0_METHOD must be one of: {', '.join(sorted(F0_METHODS))}")
    index_rate = _bounded_float("RVC_INDEX_RATE", 0.75, 0.0, 1.0)
    volume_envelope = _bounded_float("RVC_VOLUME_ENVELOPE", 0.8, 0.0, 1.0)
    protect = _bounded_float("RVC_PROTECT", 0.33, 0.0, 0.5)
    index_path = _index_for_model(model, explicit_index)
    output.parent.mkdir(parents=True, exist_ok=True)

    command = [
        python, str(root / "core.py"), "infer",
        "--input-path", str(source),
        "--output-path", str(output),
        "--pth-path", str(model),
        "--index-path", index_path,
        "--pitch", str(pitch_cli),
        "--f0-method", f0_method,
        "--index-rate", index_rate,
        "--volume-envelope", volume_envelope,
        "--protect", protect,
        "--export-format", "WAV",
    ]
    return command, root


def check_installation() -> int:
    root, python = _applio_paths()
    result = subprocess.run(
        [python, str(root / "core.py"), "infer", "--help"],
        cwd=str(root), capture_output=True, text=True, timeout=120,
    )
    if result.returncode != 0:
        print("Applio inference CLI preflight failed; inspect the engine installation logs.", file=sys.stderr)
        return result.returncode or 1
    required = ("--input-path", "--output-path", "--pth-path", "--index-path", "--f0-method", "--export-format")
    missing = [flag for flag in required if flag not in result.stdout and flag not in result.stderr]
    if missing:
        print("Installed Applio CLI is incompatible; missing expected inference options.", file=sys.stderr)
        return 2
    print("Applio CLI preflight passed (installation only; no voice checkpoint was tested).")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="verify Applio CLI availability without converting audio")
    parser.add_argument("--input", help="input WAV path")
    parser.add_argument("--output", help="output WAV path")
    parser.add_argument("--model", help="RVC .pth inference checkpoint")
    parser.add_argument("--index", default="", help="optional matching RVC .index file")
    parser.add_argument("--pitch", default="0", help="semitone shift")
    args = parser.parse_args()
    try:
        if args.check:
            return check_installation()
        if not all((args.input, args.output, args.model)):
            parser.error("--input, --output, and --model are required unless --check is used")
        command, root = build_command(args.input, args.output, args.model, args.pitch, args.index)
        result = subprocess.run(command, cwd=str(root), check=False)
        if result.returncode != 0:
            print(f"Applio inference failed with exit status {result.returncode}.", file=sys.stderr)
            return result.returncode or 1
        output = Path(args.output).expanduser().resolve()
        if not output.is_file() or output.stat().st_size <= 44:
            print("Applio exited without producing a valid WAV output.", file=sys.stderr)
            return 3
        return 0
    except (OSError, RuntimeError, ValueError, subprocess.TimeoutExpired) as exc:
        print(f"RVC adapter configuration/inference error: {exc}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
