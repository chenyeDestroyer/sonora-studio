"""Contract tests against an HTTP provider fixture, through the real Python worker CLI."""
import base64
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from io import BytesIO
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile
import threading
import unittest
import wave

from PIL import Image

ROOT = Path(__file__).resolve().parents[1]


class Provider(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        data = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        self.server.calls.append((self.path, data))
        if self.headers.get("Authorization") != "Bearer " + self.server.key:
            self.send_error(401)
            return
        if data["model"] == "reject":
            self.send_error(503)
            return
        stream = BytesIO()
        if self.path == "/v1/images/generations":
            Image.new("RGB", (64, 64), "#4589ae").save(stream, "PNG")
            body = json.dumps({"data": [{"b64_json": base64.b64encode(stream.getvalue()).decode()}]}).encode()
        elif self.path == "/v1/audio/speech":
            with wave.open(stream, "wb") as file:
                file.setparams((1, 2, 16000, 0, "NONE", ""))
                file.writeframes(bytes([23, 1]) * 1600)
            body = stream.getvalue()
        else:
            self.send_error(404)
            return
        self.send_response(200)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


class ApiWorkerTest(unittest.TestCase):
    def setUp(self):
        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Provider)
        self.server.key = secrets.token_urlsafe()
        self.server.calls = []
        self.addCleanup(self.server.server_close)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.addCleanup(self.server.shutdown)
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.output = Path(self.directory.name) / "clip"
        self.env = dict(os.environ, SONORA_MEDIA_API_BASE=f"http://127.0.0.1:{self.server.server_port}/v1",
                        SONORA_MEDIA_API_KEY=self.server.key, SONORA_API_IMAGE_MODELS="image-v1,reject",
                        SONORA_API_AUDIO_MODELS="speech-v1", SONORA_API_VOICE="demo")

    def run_worker(self, kind, options):
        return subprocess.run([sys.executable, str(ROOT / "media/worker.py"), kind, str(self.output)],
                              input="春天到了。".encode(), capture_output=True, timeout=20,
                              env=dict(self.env, SONORA_WORK_OPTIONS=json.dumps(options)))

    def test_image(self):
        res = self.run_worker("IMAGE", {"model": "image-v1", "aspect": "4:3"})
        self.assertEqual(res.returncode, 0, res.stderr)
        with Image.open(self.output) as img:
            self.assertEqual((img.format, img.size), ("PNG", (640, 480)))
        path, request = self.server.calls[0]
        self.assertEqual((path, request["size"], request["model"]), ("/v1/images/generations", "1536x1024", "image-v1"))

    def test_audio(self):
        res = self.run_worker("AUDIO", {"model": "speech-v1", "speed": 1.1})
        self.assertEqual(res.returncode, 0, res.stderr)
        with wave.open(str(self.output)) as wav:
            self.assertEqual(wav.getnframes(), 1600)
        path, request = self.server.calls[0]
        self.assertEqual((path, request["voice"], request["speed"]), ("/v1/audio/speech", "demo", 1.1))

    def test_wrong_kind(self):
        self.assertNotEqual(self.run_worker("IMAGE", {"model": "speech-v1"}).returncode, 0)
        self.assertFalse(self.server.calls)

    def test_provider_failure(self):
        res = self.run_worker("IMAGE", {"model": "reject", "aspect": "1:1"})
        self.assertNotEqual(res.returncode, 0)
        self.assertFalse(self.output.exists())
        self.assertNotIn(self.server.key.encode(), res.stderr + res.stdout)
        self.assertEqual(len(self.server.calls), 1)


if __name__ == "__main__":
    unittest.main()
