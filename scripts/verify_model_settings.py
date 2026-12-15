
from __future__ import annotations

import argparse
import hashlib
import json
import sqlite3
import subprocess
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

PROMPT = "Reply with OK. This is a synthetic Knowrift connection check."


def identity():
    return uuid.uuid4().hex


def wait_for(predicate):
    until = time.monotonic() + 12
    while time.monotonic() < until:
        result = predicate()
        if result:
            return result
        time.sleep(0.04)
    raise AssertionError("Timed out waiting for test condition")


class Receiver:
    def __init__(self, output=None):
        self.events = []
        self.release = threading.Event()
        self.output = output
        receiver = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_POST(self):
                raw = self.rfile.read(int(self.headers["Content-Length"]))
                body = json.loads(raw)
                received = self.headers.get("Authorization")
                target = self.path
                expected_hash = None
                if receiver.output:
                    expected = receiver.output / "expected-digest"
                    if expected.is_file():
                        expected_hash = expected.read_text(encoding="utf-8").strip()
                record = {
                    "path": target,
                    "fieldsMatch": body == {"model": "fixture", "max_tokens": 4, "stream": False,
                                              "messages": [{"role": "user", "content": PROMPT}]},
                    "credentialPresent": received is not None,
                    "credentialMatches": received is not None and expected_hash is not None
                    and hashlib.sha256(received.encode()).hexdigest() == expected_hash,
                }
                receiver.events.append(record)
                if receiver.output:
                    with (receiver.output / "receiver.jsonl").open("a", encoding="utf-8") as log:
                        log.write(json.dumps(record) + "\n")
                if target == "/slow/chat/completions" or (receiver.output and (receiver.output / "hold").exists()):
                    receiver.release.wait(9)
                if target == "/redirect/chat/completions":
                    self.send_response(307)
                    self.send_header("Location", receiver.url + "/unapproved/chat/completions")
                else:
                    self.send_response(200)
                self.send_header("Content-Length", "0")
                self.send_header("Connection", "close")
                self.end_headers()

            def log_message(self, *_):
                pass

        class TestServer(ThreadingHTTPServer):
            def handle_error(self, *args):
                # Closing an in-flight request can intentionally reset the socket.
                pass

        self.server = TestServer(("127.0.0.1", 0), Handler)
        self.url = f"http://127.0.0.1:{self.server.server_port}"

    def __enter__(self):
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        return self

    def __exit__(self, *args):
        self.release.set()
        self.server.shutdown()
        self.server.server_close()


class Pipe:
    def __init__(self, java, jar, database):
        self.instance = identity()
        self.proc = subprocess.Popen(
            [str(java), "-jar", str(jar), "--desktop-core"],
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
            )
        ready = self.exchange({"type": "hello", "major": 1, "minor": 0, "coreInstanceId": self.instance,
                               "token": identity() + identity(), "databasePath": str(database),
                               "capabilities": ["projects.read", "session.events", "model.settings"]})
        assert ready["type"] == "ready" and "model.settings" in ready["capabilities"]

    def __enter__(self):
        return self

    def __exit__(self, *args):
        try:
            self.proc.stdin.close()
            assert self.proc.wait(timeout=12) == 0
        finally:
            if self.proc.poll() is None:
                self.proc.kill()
                self.proc.wait()

    def exchange(self, request):
        self.proc.stdin.write((json.dumps(request) + "\n").encode("utf-8"))
        self.proc.stdin.flush()
        return json.loads(self.proc.stdout.readline())

    def call(self, op, **payload):
        request = identity()
        result = self.exchange({"type": "model.settings", "coreInstanceId": self.instance,
                                "request": request, "payload": {"op": op, **payload}})
        assert result["coreInstanceId"] == self.instance and result["request"] == request
        assert result["type"] == "model.settings.result"
        return result["result"]


def regress(java, jar, out):
    db = out / "pipe" / "knowrift.sqlite3"
    steps = []
    with Receiver() as sink, Pipe(java, jar, db) as pipe:
        def save(version, url, action="keep", ref="", provider="Fixture"):
            return pipe.call("save", configVersion=version, endpoint=url, provider=provider,
                             model="fixture", keyAction=action, credentialRef=ref)

        def enable(version, permitted=True):
            return pipe.call("enable", configVersion=version, enabled=permitted)

        def reserve(version, request, budget=0, **confirmation):
            view = pipe.call("read")
            fields = dict(zeroCostConfirmed=True, confirmedEndpoint=view["endpoint"],
                          confirmedCredential=bool(view["credentialRef"]))
            fields.update(confirmation)
            return pipe.call("reserve", configVersion=version, requestId=request, zeroCostBudget=budget, **fields)

        def send(version, request, key_version=0, **fields):
            return pipe.call("send", configVersion=version, requestId=request,
                             credentialVersion=key_version, **fields)

        def state_for(request, captured_time=None):
            with sqlite3.connect(db) as connection:
                row = connection.execute(
                    "SELECT state,reserved_at FROM external_dispatch WHERE dispatch_id=?", (request,)).fetchone()
            if row is not None and captured_time is not None:
                assert row[1] == captured_time
            return row[0] if row else None

        def complete(version, expected):
            return wait_for(lambda: (view := pipe.call("read"))["configVersion"] == version
                            and view.get("testState") == expected and view)

        assert pipe.call("read")["enabled"] is False
        assert save(0, sink.url + "/v1")["configVersion"] == 1
        assert save(0, sink.url + "/stale")["code"] == "STALE_CONFIG"
        assert reserve(1, identity())["code"] == "OUTBOUND_DISABLED"
        assert send(1, identity())["code"] == "DISPATCH_NOT_CURRENT"
        assert enable(1)["enabled"] is True
        assert reserve(1, identity(), 1)["code"] == "COST_ADMISSION_REQUIRED"
        assert pipe.call("reserve", configVersion=1, requestId=identity(), zeroCostBudget=0)["code"] == "COST_ADMISSION_REQUIRED"
        assert reserve(1, identity(), zeroCostConfirmed=False)["code"] == "COST_ADMISSION_REQUIRED"
        assert reserve(1, identity(), confirmedEndpoint=sink.url + "/different")["code"] == "COST_ADMISSION_REQUIRED"
        assert reserve(1, identity(), confirmedCredential=True)["code"] == "COST_ADMISSION_REQUIRED"
        with sqlite3.connect(db) as connection:
            assert connection.execute("SELECT count(*) FROM external_dispatch").fetchone()[0] == 0
            assert connection.execute("SELECT count(*) FROM external_grant").fetchone()[0] == 0
        assert not sink.events
        steps.append("Save CAS, default off, missing grant and nonzero budget rejected with zero sends.")

        request = identity()
        assert reserve(1, request)["state"] == "RESERVED"
        assert reserve(1, request)["state"] == "DISPATCHING"
        assert send(1, request, key_version=7)["code"] == "DISPATCH_NOT_CURRENT"
        assert send(1, request)["state"] == "DISPATCHING"
        initial = complete(1, "ACCEPTED")
        assert send(1, request)["code"] == "DISPATCH_NOT_CURRENT"
        assert reserve(1, request)["state"] == "ACCEPTED"
        assert state_for(request, initial["testedAt"]) == "ACCEPTED"
        assert len(sink.events) == 1 and sink.events[0]["fieldsMatch"] and not sink.events[0]["credentialPresent"]
        steps.append("One fixed synthetic request and one durable dispatch after duplicate reserve/send.")

        expiring = identity()
        assert reserve(1, expiring)["state"] == "RESERVED"
        time.sleep(5.2)
        assert send(1, expiring)["code"] == "DISPATCH_NOT_CURRENT"
        assert state_for(expiring) == "NOT_SENT" and len(sink.events) == 1
        revoked = identity()
        assert reserve(1, revoked)["state"] == "RESERVED"
        assert enable(1, False)["enabled"] is False
        assert send(1, revoked)["code"] == "DISPATCH_NOT_CURRENT"
        assert state_for(revoked) == "NOT_SENT" and len(sink.events) == 1
        steps.append("Expired or revoked reservations never reached the receiver.")

        assert save(1, "https://example.invalid/v1")["configVersion"] == 2
        assert enable(2)["enabled"] is True
        assert reserve(2, identity())["code"] == "COST_ADMISSION_REQUIRED"
        assert save(2, sink.url + "/redirect")["configVersion"] == 3
        request = identity()
        assert reserve(3, request)["state"] == "RESERVED"
        assert send(3, request)["state"] == "DISPATCHING"
        complete(3, "REJECTED")
        assert len(sink.events) == 2 and sink.events[1]["path"] == "/redirect/chat/completions"
        steps.append("Remote admission rejected and 307 reached no alternate path.")

        protected_ref = identity()
        assert save(3, sink.url + "/v1/../slow/", "replace", protected_ref)["credentialVersion"] == 1
        assert pipe.call("read")["endpoint"] == sink.url + "/slow"
        assert save(4, sink.url + "/different")["code"] == "CREDENTIAL_ACTION_REQUIRED"
        assert save(4, sink.url + "/slow", provider="Other")["code"] == "CREDENTIAL_ACTION_REQUIRED"
        assert save(4, sink.url + "/different", "replace", protected_ref)["code"] == "CREDENTIAL_ACTION_REQUIRED"
        assert len(sink.events) == 2
        steps.append("A changed destination or provider must replace or remove the existing credential.")
        request = identity()
        assert reserve(4, request)["credentialVersion"] == 1
        assert send(4, request, 0, credential="synthetic-key-a")["code"] == "DISPATCH_NOT_CURRENT"
        send(4, request, 1, credential="synthetic-key-a")
        wait_for(lambda: len(sink.events) == 3)
        assert save(4, sink.url + "/slow", "replace", identity())["credentialVersion"] == 2
        sink.release.set()
        assert wait_for(lambda: state_for(request) == "ACCEPTED")
        assert "testState" not in pipe.call("read")
        receipt = pipe.call("receipt", requestId=request, configVersion=4)
        assert receipt["state"] == "ACCEPTED" and set(receipt) == {"state", "requestId", "endpoint", "configVersion", "testedAt"}
        assert pipe.call("receipt", requestId=request, configVersion=5)["code"] == "PROBE_RECEIPT_NOT_FOUND"
        steps.append("A response arriving after a pure credential rotation stayed on its original configuration.")

        sink.release.clear()
        request = identity()
        assert reserve(5, request)["credentialVersion"] == 2
        send(5, request, 2, credential="synthetic-key-b")
        wait_for(lambda: len(sink.events) == 4)
        enable(5, False)
        sink.release.set()
        wait_for(lambda: state_for(request) in ("REJECTED", "UNKNOWN"))
        steps.append("Revocation while the receiver was holding a response prevented acceptance.")

        sink.release.clear()
        request = identity()
        enable(5)
        reserve(5, request)
        send(5, request, 2, credential="synthetic-key-b")
        wait_for(lambda: len(sink.events) == 5)
        complete(5, "UNKNOWN")
        sink.release.set()
        assert len(sink.events) == 5
        steps.append("Late response after the deadline stayed UNKNOWN without retry.")

        stranded = identity()
        reserve(5, stranded)
        sink.release.set()
    with Pipe(java, jar, db) as restarted:
        view = restarted.call("read")
        assert view["configVersion"] == 5 and view["credentialVersion"] == 2
        assert view["enabled"] is False and view["testState"] == "UNKNOWN"
        assert restarted.call("save", configVersion=5, endpoint=sink.url + "/v1", provider="Fixture",
                              model="fixture", keyAction="remove")["configVersion"] == 6
        view = restarted.call("read")
        assert "testState" not in view and not view["credentialRef"]
        assert any(row["requestId"] == stranded and row["state"] == "UNKNOWN" for row in view["previousReceipts"])
        assert restarted.call("receipt", requestId=stranded, configVersion=5)["state"] == "UNKNOWN"
        assert state_for(stranded) == "UNKNOWN"
        assert restarted.call("reserve", configVersion=5, requestId=stranded, zeroCostBudget=0)["code"] == "STALE_CONFIG"
    steps.append("Interrupted reservation recovered to UNKNOWN and restart restored default off.")
    report = {"status": "PASS", "receiverCount": len(sink.events), "checks": steps, "events": sink.events}
    (out / "pipe-result.json").write_text(json.dumps(report, indent=2), encoding="utf-8")
    print(json.dumps({"status": "PASS", "receiverCount": len(sink.events), "checks": len(steps)}))


def main():
    cli = argparse.ArgumentParser()
    cli.add_argument("mode", choices=("receive", "regress"))
    cli.add_argument("out", type=Path)
    cli.add_argument("--java", type=Path)
    cli.add_argument("--jar", type=Path)
    args = cli.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)
    if args.mode == "regress":
        regress(args.java.resolve(), args.jar.resolve(), args.out.resolve())
    else:
        with Receiver(args.out) as sink:
            (args.out / "listener-url").write_text(sink.url, encoding="ascii")
            while not (args.out / "stop").exists():
                time.sleep(0.2)


if __name__ == "__main__":
    main()
