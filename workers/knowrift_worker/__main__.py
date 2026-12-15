"""Run a local probe only. Standard output is reserved for future protocol frames."""

import argparse
import json
import secrets
import sys

from .protocol import MAX_FRAME_BYTES, VERSION, decode_hello

SAMPLE = (
    '{"protocolVersion":"1.0","type":"hello",'
    '"workerInstanceId":"自检","capabilities":[]}\n'
).encode("utf-8")


def main() -> int:
    parser = argparse.ArgumentParser(allow_abbrev=False)
    modes = parser.add_mutually_exclusive_group(required=True)
    modes.add_argument("--self-check", action="store_true")
    modes.add_argument("--protocol-probe", action="store_true")
    args = parser.parse_args()

    if args.protocol_probe:
        return protocol_probe()
    message = decode_hello(SAMPLE)
    if message["workerInstanceId"] != "自检" or message["capabilities"]:
        raise RuntimeError("Worker self-check failed")
    print(f"KNOWRIFT_WORKER_SELF_CHECK_OK protocol={VERSION} mode=offline", file=sys.stderr)
    return 0


def protocol_probe() -> int:
    """Exercise real UTF-8 stdin/stdout framing without claiming scheduler integration."""
    worker_id = "probe-" + secrets.token_hex(12)
    hello = {
        "protocolVersion": VERSION,
        "type": "hello",
        "workerInstanceId": worker_id,
        "capabilities": [],
    }
    sys.stdout.write(json.dumps(hello, ensure_ascii=False, separators=(",", ":")) + "\n")
    sys.stdout.flush()

    frame = sys.stdin.buffer.readline(MAX_FRAME_BYTES + 2)
    if not frame or len(frame) > MAX_FRAME_BYTES + 1 or not frame.endswith(b"\n"):
        print("KNOWRIFT_WORKER_PROTOCOL_PROBE_FAILED reason=invalid-frame", file=sys.stderr)
        return 2
    try:
        message = json.loads(frame[:-1].decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError):
        print("KNOWRIFT_WORKER_PROTOCOL_PROBE_FAILED reason=invalid-json", file=sys.stderr)
        return 2
    expected = {"protocolVersion", "type", "workerInstanceId", "reason"}
    if (
        not isinstance(message, dict)
        or set(message) != expected
        or message["protocolVersion"] != VERSION
        or message["type"] != "shutdown"
        or message["workerInstanceId"] != worker_id
        or not isinstance(message["reason"], str)
        or not message["reason"]
    ):
        print("KNOWRIFT_WORKER_PROTOCOL_PROBE_FAILED reason=invalid-shutdown", file=sys.stderr)
        return 2
    if sys.stdin.buffer.read(1):
        print("KNOWRIFT_WORKER_PROTOCOL_PROBE_FAILED reason=trailing-data", file=sys.stderr)
        return 2
    print(f"KNOWRIFT_WORKER_PROTOCOL_PROBE_OK protocol={VERSION}", file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
