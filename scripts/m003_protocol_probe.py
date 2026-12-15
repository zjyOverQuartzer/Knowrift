"""Exercise the bundled worker's real stdin/stdout protocol boundary."""

import json
import subprocess
import sys
import time
from pathlib import Path

python = Path(sys.argv[1])
component_root = Path(sys.argv[2])
environment = {
    "PATH": str(python.parent),
    "PYTHONHOME": str(python.parent),
    "PYTHONPATH": str(component_root),
    "SYSTEMROOT": __import__("os").environ.get("SYSTEMROOT", r"C:\Windows"),
}
process = subprocess.Popen(
    [str(python), "-B", "-X", "utf8", "-m", "knowrift_worker", "--protocol-probe"],
    stdin=subprocess.PIPE,
    stdout=subprocess.PIPE,
    stderr=subprocess.PIPE,
    text=True,
    encoding="utf-8",
    env=environment,
)
try:
    ready = process.stdout.readline()
    message = json.loads(ready)
    expected = {"protocolVersion", "type", "workerInstanceId", "capabilities"}
    if set(message) != expected or message["protocolVersion"] != "1.0" or message["type"] != "hello":
        raise RuntimeError(f"invalid worker hello: {message!r}")
    worker_id = message["workerInstanceId"]
    if not isinstance(worker_id, str) or not worker_id.startswith("probe-"):
        raise RuntimeError("invalid worker instance identity")
    shutdown = {
        "protocolVersion": "1.0",
        "type": "shutdown",
        "workerInstanceId": worker_id,
        "reason": "preflight-probe-complete",
    }
    process.stdin.write(json.dumps(shutdown, separators=(",", ":")) + "\n")
    process.stdin.flush()
    process.stdin.close()
    code = process.wait(timeout=10)
    diagnostic = process.stderr.read()
    print(f"WORKER_HELLO {json.dumps(message, ensure_ascii=False, separators=(',', ':'))}")
    print(diagnostic, end="")
    print(f"WORKER_EXIT_CODE {code}")
    if code != 0 or "KNOWRIFT_WORKER_PROTOCOL_PROBE_OK protocol=1.0" not in diagnostic:
        raise RuntimeError("worker did not acknowledge shutdown and exit cleanly")
except Exception:
    process.kill()
    process.wait()
    raise
