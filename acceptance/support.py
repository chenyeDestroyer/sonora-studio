"""Local-only fixtures shared by the acceptance runners (Python 3 standard library)."""
import hashlib
import json
import os
from pathlib import Path
import secrets
import shlex
import socket
import subprocess
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen
import uuid


ROOT = Path(__file__).resolve().parents[1]
EVIDENCE = ROOT / "evidence"
MYSQL = os.getenv("SONORA_TEST_MYSQL", "mysql")
BASE = f"http://127.0.0.1:{int(os.getenv('SONORA_PORT', '8186'))}"


def sql(statement, database="sonora_studio"):
    if database not in ("sonora_studio","sonora_acceptance_media"):
        raise ValueError("Unknown acceptance database")
    config = os.environ["SONORA_TEST_MYSQL_CONFIG"]
    result = subprocess.run(
        [MYSQL, "--defaults-extra-file=" + config,
         "--protocol=TCP", "--host=127.0.0.1", "--batch", "--raw", "-N", database],
        input="SET time_zone='+00:00';\n"+statement, text=True, encoding="utf-8", capture_output=True, timeout=90)
    if result.returncode:
        raise RuntimeError(result.stderr[:800])
    return [row.split("\t") for row in result.stdout.splitlines()]


def redis(commands):
    password = os.getenv("SONORA_REDIS_PASSWORD")
    config = Path(os.getenv("SONORA_TEST_REDIS_CONFIG", ""))
    if password is None and config.is_file():
        for line in config.read_text().splitlines():
            fields = shlex.split(line, comments=True)
            if fields and fields[0] == "requirepass":
                password = fields[1]
    setup = [("AUTH", password)] if password else []
    setup.append(("SELECT", os.getenv("SPRING_DATA_REDIS_DATABASE", "0")))
    parts = []
    for args in setup + commands:
        parts.append(f"*{len(args)}\r\n".encode())
        for arg in args:
            buf = str(arg).encode()
            parts.extend([f"${len(buf)}\r\n".encode(), buf, b"\r\n"])
    with socket.create_connection(("127.0.0.1", 6379), timeout=30) as connection:
        connection.sendall(b"".join(parts))
        with connection.makefile("rb") as stream:
            values = []
            for _ in setup + commands:
                line = stream.readline().rstrip(b"\r\n")
                if not line or line.startswith(b"-"):
                    raise RuntimeError("Redis command failed: " + line.decode())
                if line.startswith(b"$"):
                    length = int(line[1:])
                    values.append(None if length < 0 else stream.read(length + 2)[:-2].decode())
                else:
                    values.append(line[1:].decode())
    return values[len(setup):]


def http(method, path, token=None, body=None):
    headers = {"Content-Type": "application/json"}
    if token:
        headers["Authorization"] = "Bearer " + token
    req = Request(BASE + path, data=json.dumps(body).encode() if body is not None else None,
                  method=method, headers=headers)
    try:
        response = urlopen(req, timeout=30)
    except HTTPError as exc:
        response = exc
    with response:
        payload = response.read()
        return response.status, json.loads(payload) if payload else None


def activity(stock):
    ident = int(time.time() * 1000) * 1000 + secrets.randbelow(1000)
    sql(f"""INSERT INTO studio_activity(id,title,stock,starts_at,ends_at,credits)
         VALUES({ident},'Acceptance {ident}',{int(stock)},UTC_TIMESTAMP()-INTERVAL 1 DAY,
                UTC_TIMESTAMP()+INTERVAL 1 DAY,20);""")
    return ident


def identities(size):
    # Real login is exercised separately. Load fixtures cannot log in by password.
    prefix = "qa_" + uuid.uuid4().hex[:16] + "_"
    names = [prefix + str(i) for i in range(size)]
    for start in range(0, size, 250):
        values = ",".join(f"('{name}','!load-fixture')" for name in names[start:start+250])
        sql(f"INSERT INTO studio_user(username,password_hash) VALUES {values};")
    rows = sql(f"SELECT id FROM studio_user WHERE LEFT(username,{len(prefix)})='{prefix}' ORDER BY id;")
    assert len(rows) == size
    sql(f"""INSERT INTO studio_wallet(user_id,credits)
            SELECT id,0 FROM studio_user WHERE LEFT(username,{len(prefix)})='{prefix}';""")
    sessions = [(int(row[0]), secrets.token_urlsafe(32), str(uuid.uuid4())) for row in rows]
    for start in range(0, size, 250):
        redis([("SET", "sonora:session:" + hashlib.sha256(token.encode()).hexdigest(), uid, "EX", 1800)
               for uid, token, _ in sessions[start:start+250]])
    return sessions


def persist(target, data):
    target.write_text(json.dumps(data, indent=2, ensure_ascii=False), encoding="utf-8")
