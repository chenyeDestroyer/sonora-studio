"""Exercise the running studio over HTTP, including its real local inference queue."""
import hashlib
import io
import json
import os
from pathlib import Path
import secrets
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen
import uuid
import wave

from PIL import Image, ImageStat

BASE = "http://127.0.0.1:" + os.getenv("SONORA_PORT", "8186") + "/api"
OUT = Path(__file__).resolve().parent / "samples"

def call(path, token=None, body=None, raw=False):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    data = None if body is None else json.dumps(body).encode("utf-8")
    with urlopen(Request(BASE + path, data=data, headers=headers), timeout=40) as response:
        return response.read() if raw else json.load(response)

def account():
    credentials = {"username": "studio_" + uuid.uuid4().hex[:14], "password": secrets.token_urlsafe(18)}
    return call("/auth/register", body=credentials)

def require_error(path, status, token, body=None):
    try:
        call(path, token, body, raw=True)
    except HTTPError as exc:
        assert exc.code == status, (path, exc.code)
        return
    raise AssertionError("Expected HTTP " + str(status))

def main():
    OUT.mkdir(parents=True, exist_ok=True)
    owner, other = account(), account()
    token = owner["token"]
    order_id = str(uuid.uuid4())
    order = call("/activities/1/orders", token, {"requestId": order_id})
    deadline = time.monotonic() + 120
    while order["status"] == "PROCESSING" and time.monotonic() < deadline:
        time.sleep(0.2)
        order = call("/orders/" + order_id, token)
    assert order["status"] == "PENDING_PAYMENT", order
    payment = call("/orders/" + order_id + "/pay", token, {})
    assert payment["status"] == "PAID", payment
    credits = call("/me", token)["credits"]
    report = {"userId": owner["userId"], "orderId": order_id, "orderStatus": payment["status"],
              "creditsBefore": credits, "works": []}
    works = {}
    for kind, prompt in [
        ("IMAGE", "A small red sailboat on a blue mountain lake, watercolor painting, morning light"),
        ("AUDIO", "欢迎来到声绘工坊，让灵感变成可以听见的故事。"),
    ]:
        req = {"requestId": str(uuid.uuid4()), "kind": kind, "prompt": prompt}
        work = call("/works", token, req)
        assert call("/works", token, req)["id"] == work["id"]
        require_error("/works", 409, token, dict(req, prompt=prompt + "!"))
        works[work["id"]] = time.monotonic()
    assert call("/me", token)["credits"] == credits - 3
    assert not call("/works", other["token"])
    seen = {}
    while works:
        for work in call("/works", token):
            ident = work["id"]
            if ident not in works:
                continue
            if seen.get(ident) != work["status"]:
                seen[ident] = work["status"]
                print(work["kind"], work["status"], ident, flush=True)
            assert time.monotonic() - works[ident] < 2100, work
            assert work["status"] != "FAILED", work
            if work["status"] != "SUCCEEDED":
                continue
            path = "/works/" + ident + "/file"
            require_error(path, 404, other["token"])
            require_error(path, 401, None)
            blob = call(path, token, raw=True)
            stats = {}
            if work["kind"] == "IMAGE":
                name = "lake.png"
                with Image.open(io.BytesIO(blob)) as img:
                    assert img.format == "PNG" and img.size == (512, 512)
                    stats["width"], stats["height"] = img.size
                    stats["channelStdDev"] = ImageStat.Stat(img.convert("RGB")).stddev
                    assert min(stats["channelStdDev"]) > 1
            else:
                name = "welcome.wav"
                with wave.open(io.BytesIO(blob)) as wav:
                    stats["sampleRate"] = wav.getframerate()
                    stats["seconds"] = wav.getnframes() / wav.getframerate()
                    frames = wav.readframes(wav.getnframes())
                    assert stats["seconds"] > 0.2 and len(set(frames)) > 10
            (OUT / name).write_bytes(blob)
            report["works"].append({**work, **stats, "file": name, "bytes": len(blob),
                                    "sha256": hashlib.sha256(blob).hexdigest(),
                                    "otherUserFileHttp": 404, "anonymousFileHttp": 401})
            del works[ident]
        if works:
            time.sleep(3)
    report["creditsAfter"] = call("/me", token)["credits"]
    assert report["creditsAfter"] == credits - 3
    (OUT / "acceptance.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print("Verified both model outputs", flush=True)

if __name__ == "__main__":
    main()
