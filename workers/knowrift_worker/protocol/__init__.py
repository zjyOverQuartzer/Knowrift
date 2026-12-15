"""Offline probe for the v1.0 hello shape, not a live worker handshake."""

import json

VERSION = "1.0"
MAX_FRAME_BYTES = 65_536


def _unique_pairs(items: list[tuple[str, object]]) -> dict[str, object]:
    result = {}
    for name, value in items:
        if name in result:
            raise ValueError("Duplicate field")
        result[name] = value
    return result


def decode_hello(frame: bytes) -> dict[str, object]:
    """Validate a single complete test frame. Do not read a pipe or mark a worker ready."""
    if not frame.endswith(b"\n") or b"\n" in frame[:-1] or b"\r" in frame:
        raise ValueError("Expected one LF-terminated frame")
    if len(frame) - 1 > MAX_FRAME_BYTES:
        raise ValueError("Oversized frame")
    data = json.loads(frame[:-1].decode("utf-8"), object_pairs_hook=_unique_pairs)
    fields = {"protocolVersion", "type", "workerInstanceId", "capabilities"}
    if not isinstance(data, dict) or data.keys() != fields:
        raise ValueError("Unexpected fields")
    if data["protocolVersion"] != VERSION or data["type"] != "hello":
        raise ValueError("Unsupported protocol or message")
    worker_id = data["workerInstanceId"]
    if not isinstance(worker_id, str) or not worker_id:
        raise ValueError("Invalid worker identity")
    capabilities = data["capabilities"]
    if not isinstance(capabilities, list) or any(
        not isinstance(item, str) or not item for item in capabilities
    ):
        raise ValueError("Invalid capabilities")
    return data
