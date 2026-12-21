"""Prepare this Mac once before building the Jarvis APK. Requires Python 3.12 and uv."""
import argparse
from pathlib import Path
import hashlib
import json
import os
import secrets
import subprocess
import tarfile
import tempfile

HERE = Path(__file__).resolve().parent
BASE = Path.home() / "Library/Caches/visor-build/p1"
TOKEN = HERE.parents[1] / "secrets/lab-p1.token"
MODELS = {
    "asr-models/sherpa-onnx-paraformer-zh-int8-2025-10-07":
        "a071ee5419e14adb34d7f970ab98105a45e6608018b168f023ca2e4810744abe",
    "asr-models/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09":
        "7305f7905bfcf77fa0b39388a313f3da35c68d971661a65475b56fb2162c8e63",
    "tts-models/vits-melo-tts-zh_en": "e58351ed7149f290a54534538badd4077cdbe6fddc964b24d0bee870415d1514",
    "asr-models/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20":
        "27ffbd9ee24ad186d99acc2f6354d7992b27bcab490812510665fa8f9389c5f8",
}


def install(model, digest):
    path = BASE / "models" / model.split("/")[1]
    details = ["model.onnx", "tokens.txt", "lexicon.txt", "number.fst", "phone.fst", "date.fst"] if model.startswith("tts") else [
        f"{part}-epoch-99-avg-1.int8.onnx" for part in ("encoder", "decoder", "joiner")] + ["tokens.txt"]
    if "sense-voice" in model or "paraformer" in model:
        details = ["model.int8.onnx","tokens.txt"]
    if all((path / item).is_file() for item in details):
        return
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=BASE) as tmp:
        archive = Path(tmp) / "model.tar.bz2"
        url = f"https://github.com/k2-fsa/sherpa-onnx/releases/download/{model}.tar.bz2"
        subprocess.run(["curl", "-fsSL", "--retry", "2", url, "-o", str(archive)], check=True)
        with archive.open("rb") as data:
            if hashlib.file_digest(data, "sha256").hexdigest() != digest:
                raise ValueError("model checksum mismatch")
        with tarfile.open(archive) as tar:
            for member in tar:
                if not member.name.startswith(path.name + "/"):
                    continue
                if model.startswith("asr") and member.name.endswith(".onnx") and not member.name.endswith(".int8.onnx"):
                    continue
                tar.extract(member, path.parent, filter="data")


def fetch(url, path, digest):
    def valid(file):
        with file.open("rb") as data:
            return hashlib.file_digest(data, "sha256").hexdigest() == digest
    if path.is_file() and valid(path):
        return
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=path.parent) as tmp:
        output = Path(tmp) / path.name
        subprocess.run(["curl", "-fsSL", "--retry", "2", url, "-o", str(output)], check=True)
        if not valid(output):
            raise ValueError(f"checksum mismatch for {path.name}")
        output.replace(path)


def install_qwen():
    spec = json.loads((HERE / "qwen-tts.json").read_text())
    name = spec["name"]
    url = f"https://modelscope.cn/models/mlx-community/{name}/resolve/{spec['revision']}"
    for file, digest in spec["files"].items():
        fetch(f"{url}/{file}", BASE / "models" / name / file, digest)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--voice", choices=("qwen", "melo"), default="qwen")
    args = parser.parse_args()
    BASE.mkdir(parents=True, exist_ok=True)
    python = BASE / "venv/bin/python"
    if not python.exists():
        subprocess.run(["uv", "venv", "-p", "3.12", str(BASE / "venv")], check=True)
    mcp_python = BASE / "mcp-venv/bin/python"
    if not mcp_python.exists():
        subprocess.run(["uv", "venv", "-p", "3.12", str(BASE / "mcp-venv")], check=True)
    subprocess.run(["uv", "pip", "install", "--python", str(mcp_python), "mcp==1.30.0"], check=True)
    extra = ["mlx-audio==0.6.12", "mlx==0.33.0"] if args.voice == "qwen" else []
    subprocess.run(["uv", "pip", "install", "--python", str(python), "-r", str(HERE / "requirements.txt"),
                    *extra], check=True)
    for name, checksum in MODELS.items():
        install(name, checksum)
    if args.voice == "qwen":
        install_qwen()
    TOKEN.parent.mkdir(parents=True, exist_ok=True)
    if not TOKEN.exists():
        with os.fdopen(os.open(TOKEN, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), "w") as output:
            output.write(secrets.token_hex(32))
    from lan import provision
    provision()
    print("Models and local build key ready.")
