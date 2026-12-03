"""Read the UTF-8 prompt from stdin and optional JSON settings from SONORA_WORK_OPTIONS."""
import argparse
import json
import os
from pathlib import Path
import sys

HERE = Path(__file__).resolve().parent
WORKBENCH = HERE / "models"
IMAGE_SIZES = {"1:1": (512, 512), "4:3": (640, 480), "3:4": (480, 640)}


def generate_image(prompt, output, *, aspect="1:1", steps=2, seed=None, posterTitle=None, posterDetails=""):
    import torch
    from diffusers import StableDiffusionPipeline

    model = Path(os.getenv("SONORA_IMAGE_MODEL", HERE / "models" / "sd-turbo"))
    gpu = torch.cuda.is_available()
    pipeline = StableDiffusionPipeline.from_pretrained(
        str(model), variant="fp16", torch_dtype=torch.float16 if gpu else torch.float32,
        local_files_only=True, safety_checker=None, requires_safety_checker=False,
    )
    device = "cuda" if gpu else "cpu"
    pipeline.to(device)
    pipeline.enable_attention_slicing()
    generator = torch.Generator(device=device).manual_seed(seed) if seed is not None else None
    width, height = IMAGE_SIZES[aspect]
    with torch.inference_mode():
        image = pipeline(prompt, num_inference_steps=steps, guidance_scale=0.0,
                         height=height, width=width, generator=generator).images[0]
    if posterTitle:
        from poster import typeset
        image = typeset(image, posterTitle, posterDetails)
    image.save(output, format="PNG")


def generate_audio(prompt, output, *, speed=1.0, seed=None):
    repo = Path(os.getenv("SONORA_COSY_REPO", WORKBENCH / "CosyVoice3"))
    model = Path(os.getenv("SONORA_COSY_MODEL", WORKBENCH / "CosyVoice2-0.5B"))
    sys.path[:0] = [str(repo), str(repo / "third_party/Matcha-TTS")]
    import torch
    import numpy as np
    import soundfile
    from cosyvoice.cli.cosyvoice import CosyVoice2
    from cosyvoice.utils.common import set_all_random_seed

    torch.set_num_threads(4)
    engine = CosyVoice2(model_dir=str(model), fp16=torch.cuda.is_available())
    if seed is not None:
        set_all_random_seed(seed)
    reference = str(repo / "asset/zero_shot_prompt.wav")
    with torch.inference_mode():
        stream = engine.inference_zero_shot(prompt, "希望你以后能够做的比我还好呦。", reference,
                                            stream=False, speed=speed)
        chunks = [item["tts_speech"].detach().float().cpu() for item in stream]
    if not chunks:
        raise ValueError("No speech generated")
    samples = torch.cat(chunks, dim=-1).flatten().numpy()
    if not np.isfinite(samples).all() or not np.any(samples):
        raise ValueError("Invalid speech waveform")
    soundfile.write(output, samples, engine.sample_rate, format="WAV", subtype="PCM_16")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("kind", choices=["IMAGE", "AUDIO"])
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    os.environ.setdefault("HF_HUB_OFFLINE", "1")
    os.environ.setdefault("HF_HOME", str(HERE / ".cache" / "huggingface"))
    os.environ.setdefault("MODELSCOPE_CACHE", str(WORKBENCH / "download-cache/modelscope"))
    os.environ.setdefault("MPLCONFIGDIR", str(HERE / ".cache" / "matplotlib"))
    content = sys.stdin.buffer.read().decode("utf-8-sig").strip()
    if not content:
        parser.error("empty prompt")
    args.output.parent.mkdir(parents=True, exist_ok=True)
    options = json.loads(os.environ.get("SONORA_WORK_OPTIONS", "{}"))
    if "model" in options:
        from api_media import generate
        generate(args.kind, content, options, args.output)
    elif args.kind == "IMAGE":
        generate_image(content, args.output, **options)
    else:
        generate_audio(content, args.output, **options)
