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

api = parse(read("知隙核心接口_OpenAPI_V0.18.json"))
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
assert len(operations) == 31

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

# 展示限于当前可见题。服务端业务位置可已推进。
event_key = 'recordPresentationRequest'
go, play = schemas[event_key]["examples"]
feedback, waiting, ready = schemas["Presentation"]["examples"]
check(event_key, dict(go, playbackId="unexpected"), False)
check(event_key, {k:v for k,v in play.items() if k!="playbackId"}, False)
check(event_key, dict(go, event="SKIP"), False)
check(event_key, dict(go, occurredAtTickMs=-1), False)
check(event_key, dict(go, event="TEXT_VISIBLE"))
check("Presentation", dict(ready, channel=None), False)
check("Presentation", dict(waiting, elapsedMs=1), False)
check("Presentation", dict(waiting, canContinue=True), False)
check("Presentation", dict(feedback, visibleQuestionId=None), False)
session = dict(sessionId="S1",draftId="D2",contentVersion=10,checkpointVersion=15,
               baseSavepointId="P1",mode="DAILY",questionId="Q3",questionSnapshotVersion=1,
               status="ACTIVE",answerId=None,progressionPending=False,presentation=feedback)
def read_view(s, valid=True):
    check('readSessionResponse', dict(requestId='r',success=True,error=None,
        data=dict(coreInstanceId="core", streamId="stream", cursor=5, session=s,tasks=[])),valid)
read_view(session)
read_view(dict(session, progressionPending=True), False)
read_view(dict(session, mode="INTERVIEW"), False)
read_view(dict(session, mode="INTERVIEW", presentation=waiting))
check("startSessionResponse",dict(requestId="r",success=True,error=None,data=dict(session,presentation=waiting)))
# 用持久化快照的内存副本重放，避免将回执视作新展示命令。
def present(s, cmd, cache):
    key = cmd['idempotencyKey']
    body = {k:v for k,v in cmd.items() if k!='requestId'}
    if key in cache:
        return (200, cache[key][1]) if body == cache[key][0] else (409, None)
    p = s['presentation']
    if (s['sessionId'] != cmd['sessionId'] or s['draftId'] != cmd['draftId']
        or s['contentVersion'] != cmd['expectedContentVersion']
        or any(p[k] != cmd[k] for k in ('presentationId','visibleQuestionId'))):
        return 409, None
    if cmd['event']=='CONTINUE':
        if s['mode'] != 'DAILY' or s['progressionPending'] or p['phase']!='FEEDBACK' or not p['canContinue']:
            return 409, None
        s['presentation'] = dict(waiting)
    else:
        if p['phase']!='PRESENTING' or (p['channel']=='PLAYBACK' and
            (cmd['event']!='PLAYBACK_ENDED' or cmd.get('playbackId')!='play3')) or (
            p['channel']=='TEXT' and cmd['event']!='TEXT_VISIBLE'):
            return 409, None
        s['presentation'] = dict(p,phase='ANSWERING')
    s['checkpointVersion'] += 1
    cache[key] = body, s['checkpointVersion']
    return 201, s['checkpointVersion']

cache = {}
assert present(dict(session, progressionPending=True),go,cache)==(409,None)
assert present(dict(session, presentation=dict(feedback,canContinue=False)),go,cache)==(409,None)
assert present(session,go,cache)==(201,16)
assert present(session,dict(go,requestId="again"),cache)==(200,16)
assert present(session,dict(go,visibleQuestionId="old"),cache)==(409,None)
assert present(session,dict(go,idempotencyKey="double-click"),cache)==(409,None)
assert session["presentation"]==waiting and session["contentVersion"]==10
session.update(presentation=dict(ready),contentVersion=11,checkpointVersion=17)
text_event = dict(play,event='TEXT_VISIBLE',idempotencyKey='text')
del text_event['playbackId']
assert present(session,text_event,cache)==(409,None)
assert present(session,dict(play,playbackId='old'),cache)==(409,None)
assert present(session,play,cache)==(201,18)
session['presentation']['elapsedMs'] = 31000
session['checkpointVersion'] = 19
restored = parse(json.dumps(session))
assert present(restored,play,cache)==(200,18)
assert present(restored,go,cache)==(200,16)
assert present(restored,dict(play,idempotencyKey="duplicate"),cache)==(409,None)
assert restored==session and restored['presentation']['elapsedMs']==31000
read_view(restored)
interview = dict(session,mode='INTERVIEW',presentation=dict(ready,channel='TEXT'))
assert present(interview,text_event,{})==(201,20)
assert interview['presentation']['phase']=='ANSWERING'
print("Presentation contract, feedback, timing, idempotency and restore checks passed.")

# V0.18 展示、稿件、继续与总结投影。用结构反例和内存时序分别检查。
def ok(data):
    return dict(requestId="r",success=True,data=data,error=None)

base_view=dict(sessionId='sx',draftId='D2',presentationId='show2',contentVersion=9,checkpointVersion=12)
prompt_view=dict(**base_view,mode="DAILY",phase="ANSWERING",visibleQuestionId="Q2",visibleSnapshotVersion=3,
                 questionText="解释线程。",allowedActions=["SUBMIT","HELP"],deliveredHints=[],
                 input=dict(kind='TEXT',inputVersion=1,segmentId='t1',text=''))
check('readVisibleViewResponse',ok(prompt_view))
check('VisibleView',dict(prompt_view,nextQuestionText='Q3'),False)
check('VisibleView',dict(prompt_view,mode='INTERVIEW'),False)
masked=dict(prompt_view,mode='INTERVIEW',allowedActions=['SUBMIT'],dialogue=[])
del masked['deliveredHints']
check('VisibleView',masked)
check('VisibleView',dict(masked,dialogue=[dict(questionId='q1',questionText='题',confirmedText='答')]))
check('VisibleView',dict(masked,dialogue=[dict(questionId='q1',questionText='题',confirmedText='答',conclusion='hidden')]),False)
check('VisibleView',dict(masked,allowedActions=['HELP']),False)
check('VisibleView',dict(masked,phase='PRESENTING'),False)
check('VisibleView',dict(masked,feedback={}),False)
feedback_data=dict(answerId="a2",evaluationVersionId="E1",confirmedText="回答",conclusion="待巩固",
    points=[dict(pointId="p1",description="调度",verdict="遗漏",answerQuote=None,assisted=False,evidence=[])],
    sources=[dict(kind="UNVERIFIED",label="未找到可核验来源",locator=None,excerpt=None)],gaps=["调度"],reviewReason=None)
fb={k:v for k,v in prompt_view.items() if k not in ('input','deliveredHints')}
fb.update(phase='FEEDBACK',feedback=feedback_data,allowedActions=['CONTINUE','REVIEW'],presentationId='feedback2')
check('VisibleView',fb)
check('VisibleView',dict(fb,mode='INTERVIEW'),False)
def visible_from(s,views):
    key=s['presentation']['visibleQuestionId']
    v=views[key]
    assert v['presentationId']==s['presentation']['presentationId']
    return v
assert visible_from(dict(questionId='Q3',presentation=dict(visibleQuestionId='Q2',presentationId='feedback2')),
                    {'Q2':fb})['feedback']['evaluationVersionId']=='E1'
check('VisibleView',dict(base_view,mode='DAILY',phase='WAITING',allowedActions=['EXIT']))
check('readScopeResponse',ok(dict(schemas['readScopeResponse']['examples'][0]['data'],scopeRef='')),False)
check('listProjectsResponse',ok(dict(items=[dict(projectId='p',name='示例')],nextCursor=None)))
ctx=dict(requestId='r',idempotencyKey='k',projectId='p',draftId='D2',expectedContentVersion=9)
shown=dict(ctx,presentationId='show2',visibleQuestionId='Q2')
check('requestHintRequest',dict(shown,kind='HINT'))
check('requestHintResponse',ok(dict(hintId='h',text='提示',contentVersion=9)))
check('recordHintDeliveryRequest',dict(shown,hintId='h',delivery='SHOWN',channel='TEXT',
    startOffset=0,endOffset=2,sequence=1,occurredAtTickMs=125))
check('recordHintDeliveryResponse',ok(dict(hintId='h',contentVersion=10,checkpointVersion=13)))
review=dict(ctx,sessionId='sx',expectedEvaluationVersionId='E1',reason='原文可查',supplement=None)
check('reviewAnswerRequest',review)
check('reviewAnswerRequest',dict(review,expectedEvaluationVersionId=None),False)
check('reviewAnswerResponse',ok(dict(answerId='a2',previousEvaluationVersionId='E1',
    evaluationVersionId='E2',contentVersion=10,checkpointVersion=13)))
record=dict(shown,expectedInputVersion=1,segmentId='t1',recordingId='m1')
for event,fields in [('START',{}),('STOP',dict(audioRef='f',answerDurationMs=8000)),('EDIT',dict(text='五')),
                     ('RERECORD',dict(nextRecordingId='m2')),('CANCEL',{}),('USE_TEXT',{})]:
    check('updateAnswerInputRequest',dict(record,action=event,**fields))
check('updateAnswerInputRequest',dict(record,action='RERECORD'),False)
check('updateAnswerInputRequest',dict(record,action='USE_TEXT',text='hidden'),False)
check('updateAnswerInputRequest',dict(shown,expectedInputVersion=2,segmentId='t2',action='EDIT_TEXT',text=''))
check('updateAnswerInputResponse',ok(dict(segmentId='t2',inputVersion=2,recordingId='m2',contentVersion=9,checkpointVersion=13)))
voice=dict(prompt_view,phase="REVIEWING",allowedActions=["EDIT","SUBMIT"],
           input=dict(kind="VOICE_REVIEW",recordingId="m2",inputVersion=5,segmentId="t2",text="五"))
check('VisibleView',voice)
locked=dict(voice,input=dict(kind='LOCKED',inputVersion=5,segmentId='t2'))
check('VisibleView',locked,False)
check('VisibleView',dict(locked,allowedActions=['CHECK_RECEIPT']),True)
def eligible(v,cmd):
    draft=v['input']
    return ('SUBMIT' in v['allowedActions'] and
        all(v[k]==cmd[k] for k in ('presentationId','draftId')) and
        v['visibleQuestionId']==cmd['questionId'] and
        v['visibleSnapshotVersion']==cmd['questionSnapshotVersion'] and
        v['contentVersion']==cmd['expectedContentVersion'] and
        all(draft.get(k)==cmd.get(k) for k in ('inputVersion','recordingId','segmentId')) and
        (v['phase'],draft['kind'],cmd['inputMode']) in
        [('ANSWERING','TEXT','TEXT'),('REVIEWING','VOICE_REVIEW','VOICE')])
durations={'t1':8000,'t2':5000}
submitted=dict(answer,recordingId='m2',segmentId='t2',presentationId='show2',confirmedText='五',
               expectedContentVersion=9,answerDurationMs=durations['t2'])
check('submitAnswerRequest',submitted)
assert eligible(voice,submitted) and submitted['answerDurationMs']==5000
assert not eligible(voice,dict(submitted,segmentId='t1'))
assert not eligible(voice,dict(submitted,recordingId='m1'))
assert not eligible(locked,submitted)
check('submitAnswerRequest',{k:v for k,v in submitted.items() if k!='segmentId'},False)
check('continueSessionRequest',dict(schemas['continueSessionRequest']['examples'][0],draftId='D1'),False)
check('continueSessionRequest',dict(schemas['continueSessionRequest']['examples'][0],baseSavepointId=None),False)
check('listHistoryResponse',ok(dict(items=[dict(sessionId='sx',mode='INTERVIEW',topic='x',headSavepointId='P1',
     activeDraftId=None,status='SAVED_INCOMPLETE',savedAtMs=12)],nextCursor=None)))
item=dict(questionId='Q2',questionText='解释线程。',confirmedText='我的回答',answerDurationMs=5000)
progress=dict(sessionId='sx',savepointId='P1',mode='INTERVIEW',finished=False,audience='PROGRESS',
              questions=[item],summaryVersion=1,summaryMarkdown='已答一题')
check('readSavepointResponse',ok(progress))
check('SavepointView',dict(progress,questions=[dict(item,feedback=feedback_data)]),False)
check('SavepointView',dict(progress,audience='FULL',questions=[dict(item,feedback=feedback_data)]),False)
check('SavepointView',dict(progress,audience='FULL',finished=True,questions=[dict(item,feedback=feedback_data)]))
sm=dict(requestId='r',idempotencyKey='k',projectId='p',savepointId='P1',expectedSummaryVersion=1)
for fmt in ('HTML','MARKDOWN','PDF'):
    check('updateSummaryRequest',dict(sm,action='EXPORT',format=fmt,destinationRef='file'))
check('updateSummaryRequest',dict(sm,action='POLISH'),False)
check('updateSummaryRequest',dict(sm,action='POLISH',grantId='g'))
check('updateSummaryRequest',dict(sm,action='RETRY',audience='FULL'),False)
check('updateSummaryRequest',dict(sm,action='EDIT',markdown='编辑稿'))
check('updateSummaryResponse',ok(dict(taskId='t',audience='PROGRESS',savepointId='P1')))
print('V0.18 visible view, voice gates, continuation and summary masks passed.')

# 进度投影负例。仅对合成样本检查字段白名单，未调用导出器或真实服务。
def project_summary(save, purpose):
    if save["mode"]=="INTERVIEW" and not save["finished"]:
        progress_words = {"answeredCount":len(save["questions"])}
        if purpose=='POLISH':
            return progress_words
        return dict(progress_words,questions=[
            {k:q[k] for k in ("questionId","questionText","confirmedText","answerDurationMs")}
            for q in save["questions"]])
    return save

internal=dict(progress,questions=[dict(item,feedback=feedback_data,hiddenScore=7)])
for outlet in ('PREVIEW','MARKDOWN','PDF','HTML','POLISH','RETRY'):
    output=project_summary(internal,outlet)
    assert 'feedback' not in json.dumps(output) and 'hiddenScore' not in json.dumps(output)
    if outlet=='POLISH':
        assert output=={'answeredCount':1}
assert project_summary(dict(internal,finished=True,savepointId='P2',audience='FULL'),'PREVIEW')['questions'][0]['feedback']
assert 'feedback' not in project_summary(internal,'PREVIEW')['questions'][0]
import sys
doc = (Path(sys.argv[1]) if len(sys.argv)>1 else base / "知隙详细设计说明书_V0.18.md").read_text(encoding="utf-8")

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
