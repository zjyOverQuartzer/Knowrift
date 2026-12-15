"""Run a local probe only. Standard output is reserved for future protocol frames."""

import argparse
import sys

from .protocol import VERSION, decode_hello

SAMPLE = (
    '{"protocolVersion":"1.0","type":"hello",'
    '"workerInstanceId":"自检","capabilities":[]}\n'
).encode("utf-8")


def main() -> int:
    parser = argparse.ArgumentParser(allow_abbrev=False)
    parser.add_argument("--self-check", action="store_true", required=True)
    parser.parse_args()
    message = decode_hello(SAMPLE)
    if message["workerInstanceId"] != "自检" or message["capabilities"]:
        raise RuntimeError("Worker self-check failed")
    print(f"KNOWRIFT_WORKER_SELF_CHECK_OK protocol={VERSION} mode=offline", file=sys.stderr)
    return 0


if __name__ == "__main__":
    sys.exit(main())
