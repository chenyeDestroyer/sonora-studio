"""Call the deployment's configured image or speech API. No provider secrets enter work options."""
import base64
import http.client
import io
import json
import os
import wave
from urllib.parse import urlsplit

MAX_RESPONSE = 32 * 1024 * 1024
IMAGE_SIZES = {"1:1": ("1024x1024", (512, 512)), "4:3": ("1536x1024", (640, 480)),
               "3:4": ("1024x1536", (480, 640))}


def request(path, payload):
    base = urlsplit(os.environ["SONORA_MEDIA_API_BASE"])
    local = base.hostname in {"localhost", "127.0.0.1", "::1"}
    if (not base.hostname or base.username is not None or base.password is not None or base.query or base.fragment
            or not (base.scheme == "https" or local and base.scheme == "http")):
        raise ValueError("Invalid provider API base")
    transport = http.client.HTTPSConnection if base.scheme == "https" else http.client.HTTPConnection
    connection = transport(base.hostname, base.port, timeout=150)
    try:
        headers = {"Content-Type": "application/json", "Authorization": "Bearer " + os.environ["SONORA_MEDIA_API_KEY"]}
        connection.request("POST", base.path.rstrip("/") + path, json.dumps(payload).encode(), headers)
        response = connection.getresponse()
        if response.status != 200:
            raise ValueError(f"Media API returned HTTP {response.status}")
        data = response.read(MAX_RESPONSE + 1)
        if len(data) > MAX_RESPONSE:
            raise ValueError("Media response too large")
        return data
    finally:
        connection.close()


def generate(kind, prompt, options, output):
    model = options["model"]
    allowed = os.getenv("SONORA_API_" + kind + "_MODELS", "").split(",")
    if not model or model not in {name.strip() for name in allowed}:
        raise ValueError("Model is not enabled")
    if kind == "IMAGE":
        from PIL import Image, ImageOps
        size, dimensions = IMAGE_SIZES[options["aspect"]]
        payload = {"model": model, "prompt": prompt, "size": size, "n": 1}
        # GPT Image returns inline base64 by default. Other compatible servers can require the format field.
        if os.getenv("SONORA_API_IMAGE_RESPONSE_FORMAT") == "b64_json":
            payload["response_format"] = "b64_json"
        data = json.loads(request("/images/generations", payload))
        with Image.open(io.BytesIO(base64.b64decode(data["data"][0]["b64_json"], validate=True))) as source:
            if source.width * source.height > 16_000_000:
                raise ValueError("Image exceeds pixel limit")
            image = ImageOps.fit(source.convert("RGB"), dimensions)
        if options.get("posterTitle"):
            from poster import typeset
            image = typeset(image, options["posterTitle"], options.get("posterDetails", ""))
        image.save(output, format="PNG")
    else:
        data = request("/audio/speech", {"model": model, "input": prompt, "response_format": "wav",
                       "voice": os.getenv("SONORA_API_VOICE", "alloy"), "speed": options["speed"]})
        with wave.open(io.BytesIO(data), "rb") as audio:
            frames = audio.getnframes()
            frame_size = audio.getsampwidth() * audio.getnchannels()
            if frames < 1 or frames * frame_size > MAX_RESPONSE or len(audio.readframes(frames)) != frames * frame_size:
                raise ValueError("Empty or incomplete PCM WAV")
        output.write_bytes(data)
