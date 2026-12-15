import json
import subprocess
import sys
import unittest

from knowrift_worker.protocol import MAX_FRAME_BYTES, decode_hello

HELLO = {
    "protocolVersion": "1.0",
    "type": "hello",
    "workerInstanceId": "测试实例",
    "capabilities": [],
}


def frame(**changes):
    return (json.dumps(HELLO | changes, ensure_ascii=False) + "\n").encode("utf-8")


class WorkerTest(unittest.TestCase):
    def test_one_utf8_frame(self):
        self.assertEqual(HELLO, decode_hello(frame()))

    def test_limit_counts_bytes_without_lf(self):
        padding = "a" * (MAX_FRAME_BYTES + 1 - len(frame()))
        at_limit = frame(workerInstanceId=HELLO["workerInstanceId"] + padding)
        self.assertEqual(len(at_limit), MAX_FRAME_BYTES + 1)
        decode_hello(at_limit)
        with self.assertRaises(ValueError):
            decode_hello(at_limit[:-3] + b"x" + at_limit[-3:])

    def test_rejects_truncation_multiple_frames_and_bad_utf8(self):
        for data in (frame()[:-1], frame() * 2, b"\xff\n", frame()[:-1] + b"\r\n"):
            with self.subTest(data=data), self.assertRaises(ValueError):
                decode_hello(data)

    def test_rejects_duplicate_or_extra_keys(self):
        for data in (b'{"type":"hello",' + frame()[1:], frame(path="outside"), b"{}\n"):
            with self.subTest(data=data), self.assertRaises(ValueError):
                decode_hello(data)

    def test_rejects_wrong_version_type_identity_or_capabilities(self):
        for data in (
            frame(protocolVersion="2.0"), frame(type="ready"), frame(workerInstanceId=""),
            frame(capabilities=[""]), frame(capabilities="parse"), frame(capabilities=[1]),
        ):
            with self.subTest(data=data), self.assertRaises(ValueError):
                decode_hello(data)

    def test_cli_keeps_stdout_empty(self):
        result = subprocess.run(
            [sys.executable, "-B", "-X", "utf8", "-m", "knowrift_worker", "--self-check"],
            capture_output=True, timeout=10, check=True,
        )
        self.assertEqual(result.stdout, b"")
        self.assertIn(b"mode=offline", result.stderr)
        self.assertNotIn(b"ready", result.stderr)
