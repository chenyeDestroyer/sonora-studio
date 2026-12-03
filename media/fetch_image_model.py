"""Download the SD-Turbo fp16 Diffusers weights and matching configs."""
import concurrent.futures
import hashlib
import json
import os
from pathlib import Path
import shutil
import time
import urllib.request

ROOT = Path(__file__).resolve().parent / "models" / "sd-turbo"
REPO = "https://huggingface.co/stabilityai/sd-turbo"
API = "https://huggingface.co/api/models/stabilityai/sd-turbo"
FILES = [
    "model_index.json", "scheduler/scheduler_config.json",
    "tokenizer/merges.txt", "tokenizer/special_tokens_map.json",
    "tokenizer/tokenizer_config.json", "tokenizer/vocab.json",
    "text_encoder/config.json", "unet/config.json", "vae/config.json",
    "text_encoder/model.fp16.safetensors",
    "unet/diffusion_pytorch_model.fp16.safetensors",
    "vae/diffusion_pytorch_model.fp16.safetensors", "LICENSE.md",
]

def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(4 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()

def matches(path, meta):
    if not path.exists() or path.stat().st_size != meta["size"]:
        return False
    if "lfs" in meta:
        return sha256(path) == meta["lfs"]["sha256"]
    header = f"blob {meta['size']}\0".encode()
    return hashlib.sha1(header + path.read_bytes()).hexdigest() == meta["blobId"]

def download(name, revision, meta):
    dest = ROOT / name
    dest.parent.mkdir(parents=True, exist_ok=True)
    if matches(dest, meta):
        return
    temp = dest.with_suffix(dest.suffix + ".part")
    for attempt in range(5):
        try:
            base = os.getenv("SONORA_IMAGE_MIRROR", f"{REPO}/resolve/{revision}")
            url = f"{base.rstrip('/')}/{name}"
            with urllib.request.urlopen(url, timeout=90) as src, temp.open("wb") as out:
                shutil.copyfileobj(src, out, length=1 << 20)
            if not matches(temp, meta):
                raise IOError("model file verification failed")
            temp.replace(dest)
            print(f"Verified {name}", flush=True)
            return
        except OSError as error:
            print(f"{name}: {error}", flush=True)
            if attempt == 4:
                raise
            time.sleep(2 ** attempt)

if __name__ == "__main__":
    info = json.load(urllib.request.urlopen(API + "?blobs=true", timeout=45))
    files = {item["rfilename"]: item for item in info["siblings"]}
    with concurrent.futures.ThreadPoolExecutor(max_workers=5) as pool:
        list(pool.map(lambda name: download(name, info["sha"], files[name]), FILES))
    (ROOT / "revision.txt").write_text(info["sha"] + "\n", encoding="ascii")
