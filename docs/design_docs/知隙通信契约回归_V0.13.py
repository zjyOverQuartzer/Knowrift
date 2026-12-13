"""离线契约检查与时序样例。依赖 jsonschema 4、openapi-pydantic 0.5。"""
from pathlib import Path
import json
import re

from jsonschema import Draft202012Validator as Validator
from openapi_pydantic import OpenAPI

if not __debug__:
    raise RuntimeError("请关闭 Python 优化选项以启用断言")
base = Path(__file__).parent
def read(name):
    return (base / name).read_text(encoding="utf-8")

def unique_pairs(items):
    out = {}
    for k, v in items:
        if k in out:
            raise ValueError("重复键")
        out[k] = v
    return out

def invalid_constant(x):
    raise ValueError(x)

def parse(data):
    return json.loads(data, object_pairs_hook=unique_pairs, parse_constant=invalid_constant)

api = parse(read("知隙核心接口_OpenAPI_V0.13.json"))
wire = parse(read("知隙工作进程协议_V0.13.json"))
schemas = api["components"]["schemas"]
OpenAPI.model_validate(api)
Validator.check_schema(wire)
for schema in schemas.values():
    Validator.check_schema(schema)

def walk(obj):
    if isinstance(obj, dict):
        if "$ref" in obj:
            ref = obj["$ref"]
            assert ref.startswith("#/")
            target = api
            for key in ref[2:].split("/"):
                target = target[key]
        for v in obj.values():
            walk(v)
    elif isinstance(obj, list):
        for v in obj:
            walk(v)
walk(api)
operations = set()
for path, methods in api["paths"].items():
    for verb, op in methods.items():
        assert op["operationId"] not in operations
        operations.add(op["operationId"])
        assert set(re.findall(r"{(\w+)}", path)) == {
            p["name"] for p in op["parameters"] if p["in"] == "path" and p["required"]}
        if verb == "post":
            assert op["requestBody"]["required"]
assert len(operations) == 18

checks = 0
def check(key, value, valid=True):
    global checks
    schema = wire if key == "wire" else {
        "components": api["components"], "$ref": "#/components/schemas/" + key}
    errors = list(Validator(schema).iter_errors(value))
    assert (not errors) == valid, (key, errors[:1])
    checks += 1

for k, schema in schemas.items():
    for example in schema.get("examples", []):
        check(k, example)
answer = schemas["submitAnswerRequest"]["examples"][0]
check("submitAnswerRequest", dict(answer, recordingId=None), False)
check("submitAnswerRequest", dict(answer, inputMode="TEXT"), False)
check("submitAnswerRequest", dict(answer, inputMode="TEXT", recordingId=None, keepTranscript=False))
check("submitAnswerRequest", dict(answer, unexpected=1), False)
check("submitAnswerRequest", dict(answer, answerDurationMs=-1), False)
err = schemas["Error409"]["examples"][0]
check("Error409", dict(err, success=True), False)
check("Error409", dict(err, data={}), False)
check("Error403", err, False)
check("restoreDraftRequest", dict(requestId="r", projectId="p", idempotencyKey="i",
                                  draftId="d", expectedContentVersion=3, baseSavepointId=None), False)
transcription = dict(requestId="r",projectId="p",sessionId="s",draftId="d",questionId="q",
                     recordingId="m",transcriptionId="x",inputVersion=2,audioRef="a",engine="EXTERNAL",terms=[])
check("transcribeRequest", transcription, False)
check("transcribeRequest", dict(transcription, grantId="g"))
check("transcribeRequest", dict(transcription, grantId="g",terms=["private"]),False)

# 同一个序列化入口内读快照和高水位，订阅登记和积压复制也是一个步骤。
class Stream:
    def __init__(self):
        self.key = ("core-7", "s-42")
        self.high, self.value = 105, 8
        self.history, self.live = [], None
    def snapshot(self):
        return self.key, self.high, self.value
    def commit(self, version):
        self.value = version
        self.high += 1
        event = self.snapshot()
        self.history = (self.history + [event])[-2:]
        if self.live is not None:
            self.live.append(event)
        return event
    def subscribe(self, key, after):
        if key != self.key or not self.high-len(self.history) <= after <= self.high:
            return None
        self.live = []
        return [e for e in self.history if e[1] > after]

def apply(state, event):
    if event[0] != state[0] or event[1] > state[1]+1:
        return None
    if event[1] <= state[1]:
        return state
    return event

stream = Stream()
snapshot = stream.snapshot()
event106 = stream.commit(9)
replay = stream.subscribe(*snapshot[:2])
event107 = stream.commit(10)
assert replay == [event106] and stream.live == [event107]
assert apply(snapshot, event107) is None
state = snapshot
for item in replay + [event106] + stream.live:
    state = apply(state, item)
assert state == stream.snapshot()
stream.commit(11)
assert stream.subscribe(*snapshot[:2]) is None
assert stream.subscribe(("core-8", "s-42"), 107) is None
assert stream.subscribe(stream.key, 999) is None
assert stream.subscribe(stream.key, 108) == []

# 字节分帧，先找换行再解码，防止中文多字节被截断。模拟有界接收。
LIMIT = 65536
def frames(chunks):
    buf = bytearray()
    for chunk in chunks:
        for octet in chunk:
            if octet == 10:
                data = parse(buf.decode("utf-8"))
                Validator(wire).validate(data)
                yield data
                buf.clear()
            elif len(buf) >= LIMIT:
                raise ValueError("单行超限")
            else:
                buf.append(octet)
    if buf:
        raise ValueError("消息被截断")

run = wire["examples"][0]
check("wire", run)
check("wire", dict(run, protocolVersion="2.0"), False)
check("wire", dict(run, apiKey="forbidden"), False)
check("wire", dict(run, type="unknown"), False)
payload = run["payload"].copy()
del payload["transcriptionId"]
check("wire", dict(run,payload=payload),False)
cancel = {k:run[k] for k in ("protocolVersion","workerInstanceId","taskId","reservationId")}
cancel.update(type="cancel",reason="用户重录",sequence=2)
line = json.dumps(cancel,ensure_ascii=False).encode()
split = line.index("用".encode())+1
assert list(frames([line[:split],line[split:]+b"\n"+line+b"\n"])) == [cancel,cancel]
assert list(frames([line.ljust(LIMIT)+b"\n"])) == [cancel]
for bad in (line, b'{"type":1,"type":2}\n', b"\xff\n", line.ljust(LIMIT+1)+b"\n"):
    try:
        list(frames([bad]))
    except ValueError:
        pass
    else:
        raise AssertionError("错误帧未拒绝")

# 本次取消不再接收业务结果。退出确认是另一路恢复条件。
def notice(kind, seq, **changes):
    data = dict(cancel, type=kind,sequence=seq)
    del data["reason"]
    data.update(changes)
    check("wire", data)
    return data
class Release:
    def __init__(self):
        self.seen, self.returns = set(), 0
    def receive(self, message):
        if any(message[k]!=run[k] for k in ("workerInstanceId","taskId","reservationId")):
            return
        self.seen.add(message["type"])
        if {"COMPUTE_STOPPED","WORKSPACE_RELEASED"} <= self.seen and not self.returns:
            self.returns += 1
lease = Release()
lease.receive(notice("CANCEL_ACCEPTED",1))
lease.receive(notice("COMPUTE_STOPPED",2))
lease.receive(notice("WORKSPACE_RELEASED",3,reservationId="old"))
lease.receive(notice("WORKSPACE_RELEASED",3,workerInstanceId="old"))
assert lease.returns == 0
lease.receive(notice("WORKSPACE_RELEASED",3))
lease.receive(notice("WORKSPACE_RELEASED",3))
assert lease.returns == 1

doc = read("知隙详细设计说明书_V0.13.md")
examples = [parse(s) for s in re.findall(r"```json\n(.*?)```", doc, re.S)]
for key, idx in [("submitAnswer",0),("retryEvaluation",2)]:
    check(key+"Request", examples[idx])
    assert schemas[key+"Response"]["examples"][0]["data"] == examples[idx+1]
for k in ["submitAnswerResponse","Error409","resolveReceiptResponse","StreamEvent"]:
    assert schemas[k]["examples"][0] in examples, k
assert run in examples
for path, methods in api["paths"].items():
    for method in methods:
        assert method.upper() + " " + path + "`" in doc, path
print("OpenAPI parsed:",len(operations),"operations,",len(schemas),"schemas,",checks,"example checks")
print("SSE replay, scope reset, UTF-8 framing, cancellation and document checks passed.")
