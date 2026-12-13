"""知隙 V0.18 隔离回归。读取同目录建表草案，使用内存库和独立临时库。"""
from pathlib import Path
import sqlite3

if not __debug__:
    raise RuntimeError("请关闭 Python 优化选项，确保断言生效")
ddl = Path(__file__).with_name("知隙会话数据库设计_V0.18.sql").read_text(encoding="utf-8")
cx=sqlite3.connect(':memory:',isolation_level=None)
cx.executescript(ddl)
q=cx.execute
assert q('pragma foreign_keys').fetchone()[0]==1
print(sqlite3.sqlite_version,q("select type,count(*) from sqlite_master where sql is not null group by type").fetchall())
count=0
def reject(query):
    global count
    try:q(query)
    except sqlite3.IntegrityError:count+=1
    else:raise AssertionError(query)
q("insert into project values('P','demo')")
# 已发布的本地片段是题目回查的依据。
def stage(rev,fragment='f1',project='P'):
    q("insert into material_revision values(?,?,'doc',?,'parser1','chunk1','scope',1,'STAGING')",
      (project,rev,rev))
    q("insert into material_fragment values(?,?,?,'page1','hash','local')",(project,rev,fragment))
def publish(rev,project='P'):
    assert q("update material_revision set state='READY' where project_id=? and revision_id=?",(project,rev)).rowcount==1
stage('v1')
publish('v1')
q("insert into session values('S','P','DAILY','topic',NULL)")
q("insert into draft values('S','D1',NULL,'ACTIVE',7,12,7900,'{}')")
reject("insert into draft values('S','D2',NULL,'ACTIVE',1,1,0,'{}')")
q("insert into check_item values('S','I','D1','K',null)")
q("insert into rubric values('S','I','A','required')")
q("insert into question values('S','Q','I','D1',0,1,'q','LOCAL','VERIFIED')")
q("insert into question_source values('S','Q','src','v1','f1',null,null,null,null)")
reject("insert into question values('S','Q3','I','D1',3,1,'q','LOCAL','VERIFIED')")
insert="insert into answer values('S','A','Q','D1',1,'TEXT',null,0,0,'demo',7900,1,null)"
q("begin immediate")
q(insert)
q("update draft set cv=cv+1,cp=cp+1 where sid='S' and did='D1' and state='ACTIVE' and cv=7")
q("rollback")
assert q("select cv,cp from draft").fetchone()==(7,12) and not q('select * from answer').fetchall()
q(insert)
reject(insert.replace("'A'","'A2'"))
q("insert into attempt values('S','T1','A','D1',null,'QUEUED',null,0,0,60000)")
q("update attempt set state='FAILED',reason='model',retryable=1 where tid='T1'")
reject("insert into attempt values('S','T0','A','D1',null,'QUEUED',null,0,0,60000)")
q("insert into answer_receipt values('S','submit','D1','A','T1','hash',8)")
reject("insert into answer_receipt values('S','submit','D1','A','T1','hash',8)")
q("insert into attempt values('S','T2','A','D1','T1','QUEUED',null,0,70000,130000)")
q("update attempt set state='RUNNING' where tid='T2'")
q('begin immediate')
q("update attempt set state='COMPLETED' where tid='T2'")
reject("insert into attempt values('S','T3','A','D1','T1','QUEUED',null,0,80000,140000)")
q("insert into evaluation values('S','E1','A','D1','T2',null,null,'PASSED',null)")
q("commit")
reject("insert into evaluation values('S','E0','A','D1','T2',null,null,'PASSED',null)")
q("insert into finding values('S','E1','A','I','OK','demo',1,'verified')")
reject("insert into finding values('S','E1','B','I','OK','demo',1,'verified')")
q("insert into adoption values('S','D1','A','E1')")
q("insert into progress values('S','D1','I','PASSED',1,7900)")
q("insert into advancement values('S','Q','I','D1','A','E1','END',NULL)")
reject("insert into advancement values('S','Q','I','D1','A','E1','END',NULL)")
q("insert into op_receipt values('S','K1','D1','RESTORE','hash',7,12,13,null,1)")
reject("insert into op_receipt values('S','K2','D1','RESTORE','hash',7,12,13,null,2)")
reject("insert into op_receipt values('S','K3','D1','RESTORE','hash',7,14,16,null,3)")
q("begin immediate")
q("insert into savepoint_record values('S','P1','D1',4,0)")
q("insert into op_receipt values('S','save','D1','SAVE','hash',7,null,null,'P1',4)")
q("update draft set state='SAVED' where sid='S' and did='D1'")
q("update session set head_save_id='P1' where sid='S'")
q("insert into summary_task values('FULL','S','P1','PENDING',null)")
q("commit")
reject("insert into summary_task values('FULL','S','P1','PENDING',null)")
q("insert into draft values('S','D2','P1','ACTIVE',0,0,7900,'{}')")
q("insert into evaluation values('S','E2','A','D2',null,'E1','review','PRACTICE',null)")
q("insert into adoption values('S','D2','A','E2')")
q("insert into progress values('S','D2','I','PRACTICE',1,7900)")
view="select eid,mastery from adoption join progress using(sid,did) join draft using(sid,did) where sid='S' and aid='A' and item_id='I' and state!='DISCARDED' order by (state='ACTIVE') desc limit 1"
assert q(view).fetchone()==('E2','PRACTICE')
q("begin immediate")
for table in ('adoption','progress','evaluation'):q(f"delete from {table} where sid='S' and did='D2'")
q("insert into op_receipt values('S','drop2','D2','DISCARD','hash',0,null,null,null,6)")
q("update draft set state='DISCARDED' where sid='S' and did='D2'")
q('commit')
assert q(view).fetchone()==('E1','PASSED')
assert not q("pragma foreign_key_check").fetchall()
assert q("pragma integrity_check").fetchone()==('ok',)
assert count==12

q("insert into draft values('S','D3','P1','ACTIVE',0,0,7900,'{}')")
q("insert into check_item values('S','J','D3','K2',null)")
q("insert into rubric values('S','J','B','different')")
q("insert into question values('S','Q2','J','D3',0,1,'q2','LOCAL','VERIFIED')")
q("insert into answer values('S','A2','Q2','D3',1,'TEXT',null,0,0,'answer',200,1,null)")
q("insert into attempt values('S','T3','A2','D3',null,'QUEUED',null,0,0,60000)")
q("update attempt set state='FAILED',reason='failure',retryable=1 where tid='T3'")
for label,cmd in [
 ('wrong rubric',"insert into finding values('S','E1','B','J','OK','wrong',1,'repro')"),
 ('failed attempt',"insert into evaluation values('S','E3','A2','D3','T3',null,null,'PASSED',null)"),
 ('saved update',"update progress set mastery='PRACTICE' where sid='S' and did='D1' and item_id='I'"),
 ('discarded insert',"insert into progress values('S','D2','I','PASSED',1,6500)"),
 ('wrong save point',"insert into op_receipt values('S','Op3','D3','SAVE','hash',0,null,null,'P1',4)")]:
    q('begin immediate')
    try:
        assert q(cmd).rowcount==1
        print(label,'accepted')
        raise AssertionError(cmd)
    except sqlite3.IntegrityError as e:
        print(label,'rejected',e)

    finally:q('rollback')

# 原草稿封存后，不能借迁移行、删明细或重开草稿来改变历史。
reject("delete from finding where eid='E1'")
reject("update progress set did='D3' where did='D1'")
reject("update draft set state='ACTIVE' where did='D2'")
reject("update session set head_save_id=null where sid='S'")
reject("update attempt set state='RUNNING' where tid='T3'")
reject("insert into evaluation values('S','BAD','A','D3',null,'E2','stale','OK',null)")
# 两个要点都真实存在，给活动草稿内 I 的评价挂 J 的要点仍须被阻止。
q("insert into evaluation values('S','R','A','D3',null,'E1','review','OK',null)")
reject("insert into finding values('S','R','B','J','OK','wrong',1,'wrong')")
q("insert into finding values('S','R','A','I','OK','demo',1,'verified')")
q("insert into adoption values('S','D3','A','R')")
reject("insert into evaluation values('S','R2','A','D3',null,'E1','stale','OK',null)")
# 超时和取消。每次重试先创建 QUEUED，只有允许重试的前驱可派生后继。
for tid,prev,state in [('T4','T3','TIMED_OUT'),('T5','T4','CANCELLED')]:
    q("insert into attempt values('S',?,'A2','D3',?,'QUEUED',null,0,0,60000)",(tid,prev))
    q("update attempt set state=?,retryable=1 where tid=?",(state,tid))
    reject(f"insert into evaluation values('S','bad','A2','D3','{tid}',null,null,'OK',null)")
    reject(f"update attempt set state='RUNNING',retryable=0 where tid='{tid}'")
q("insert into attempt values('S','T6','A2','D3','T5','QUEUED',null,0,0,60000)")
reject("insert into evaluation values('S','bad','A2','D3','T6',null,null,'OK',null)")
q("begin immediate")
q("update attempt set state='COMPLETED' where tid='T6'")
reject('commit')
assert cx.in_transaction
q('rollback')
assert q("select state from attempt where tid='T6'").fetchone()==('QUEUED',)
# 规则直接裁决，允许 QUEUED 在事务中直达 COMPLETED。
q('begin immediate')
q("update attempt set state='COMPLETED' where tid='T6'")
q("insert into evaluation values('S','E6','A2','D3','T6',null,null,'PRACTICE',null)")
q("insert into adoption values('S','D3','A2','E6')")
q('commit')
reject("update attempt set state='FAILED' where tid='T6'")
# 正常语音稿、保存与维护。模拟已封存的保留项到期清理。
q("insert into question values('S','Q4','J','D3',1,1,'followup','LOCAL','MISSING')")
q("insert into recording values('S','M1','Q4','D3',1,'CAPTURING',0,null)")
q("update recording set state='READY',ended_at=500 where rid='M1'")
q("insert into voice_temp values('S','M1','AUDIO','audio1','hash',1,500,900)")
q("insert into transcription_task values('S','tx1','M1',1,'LOCAL','request',null,'QUEUED')")
q("update transcription_task set state='RUNNING' where transcription_id='tx1'")
q("update transcription_task set state='SUCCEEDED' where transcription_id='tx1'")
q("update recording set state='CONFIRMED' where rid='M1'")
q("insert into answer values('S','A4','Q4','D3',1,'VOICE','M1',1,0,'voice',500,2,null)")
q("insert into attempt values('S','T7','A4','D3',null,'QUEUED',null,0,0,60000)")
q("insert into retained_media values('S','M1','AUDIO','temp',300,'KEPT')")
reject("insert into retained_media values('S','M1','TRANSCRIPT','temp',300,'KEPT')")
q("begin immediate")
q("insert into savepoint_record values('S','P3','D3',55,0)")
reject("update draft set state='SAVED' where did='D3'")
q("rollback")
q("begin immediate")
q("update attempt set state='CANCELLED',retryable=1 where tid='T7'")
q("insert into savepoint_record values('S','P3','D3',55,0)")
q("insert into op_receipt values('S','save3','D3','SAVE','hash',0,null,null,'P3',55)")
q("update draft set state='SAVED' where did='D3'")
q("update session set head_save_id='P3' where sid='S'")
q("insert into summary_task values('FULL','S','P3','DONE','summary.md')")
q('commit')
q("delete from retained_media where rid='M1'")
q("update summary_task set file_ref='edited.md' where save_id='P3'")
assert q("select count(*) from retained_media").fetchone()==(0,)
assert q("select confirmed_text from answer where aid='A4'").fetchone()==('voice',)
assert q("select file_ref from summary_task where save_id='P3'").fetchone()==('edited.md',)
reject("update answer set confirmed_text='changed' where aid='A4'")
# 丢弃一份有正常评价的草稿，验证反向延迟外键与原子清理兼容。
q("insert into draft values('S','D4','P3','ACTIVE',0,0,7900,'{}')")
q("insert into attempt values('S','T8','A4','D4','T7','QUEUED',null,0,90000,150000)")
q("insert into retry_receipt values('S','A4','retry8','D4','T8','hash',1)")
q('begin immediate')
q("update attempt set state='COMPLETED' where tid='T8'")
q("insert into evaluation values('S','E8','A4','D4','T8',null,null,'PASSED',null)")
q("insert into adoption values('S','D4','A4','E8')")
q('commit')
q('begin immediate')
q("delete from adoption where did='D4'")
q("update retry_receipt set tid=null,digest=null where did='D4'")
q("delete from evaluation where eid='E8'")
q("delete from attempt where tid='T8'")
q("insert into op_receipt values('S','drop4','D4','DISCARD','hash',0,null,null,null,10)")
q("update draft set state='DISCARDED' where did='D4'")
q('commit')
assert q("select tid,state from attempt where aid='A4'").fetchall()==[('T7','CANCELLED')]
assert not q("pragma foreign_key_check").fetchall()
assert q("pragma integrity_check").fetchone()==('ok',)
# 事件生命周期。所有时间为测试指定的毫秒，模拟两个领取者依次执行条件更新。
assert count+5==35
q("insert into draft values('S','D5','P3','ACTIVE',0,0,7900,'{}')")
enqueue = ("insert into outbox(sid,event_id,did,kind,dedup_key,body_ref,created_at,max_attempts) "
           "values('S','e1','D5','ADVANCE','D5:Q4','Q4',100,2)")
claim = '''update outbox set state='CLAIMED',worker_id=:worker,claimed_at=:now,lease_until=:until,
           attempt_count=attempt_count+1,claim_version=claim_version+1
           where sid='S' and event_id=:id and state='PENDING' and attempt_count<max_attempts'''
start = '''update outbox set state='RUNNING' where sid='S' and event_id=:id and state='CLAIMED'
           and worker_id=:worker and claim_version=:v and lease_until>:now'''
finish = '''update outbox set state='SUCCEEDED',worker_id=null,claimed_at=null,lease_until=null,
            last_error_code=null,finished_at=:now where sid='S' and event_id=:id and state='RUNNING'
            and worker_id=:worker and claim_version=:v and lease_until>:now'''
expire = '''update outbox set state='RETRY_WAIT',worker_id=null,claimed_at=null,lease_until=null,
            last_error_code='LEASE_EXPIRED',next_retry_at=140 where sid='S' and event_id=:id
            and state='RUNNING' and worker_id=:worker and claim_version=:v and lease_until<=:now'''
due = "update outbox set state='PENDING',next_retry_at=null where sid='S' and event_id=:id and state='RETRY_WAIT' and next_retry_at<=:now"
def args(event='e1',worker='w',now=110,v=1):
    return dict(id=event,worker=worker,now=now,until=now+20,v=v)
q('begin immediate')
q(enqueue)
q('rollback')
assert not q("select 1 from outbox").fetchone()
q(enqueue)
reject(enqueue.replace("'e1'","'different'"))
reject(enqueue.replace("'e1'","'bad'").replace("'D5'","'D1'").replace('D5:','D1:'))
reject("update outbox set state='RUNNING' where event_id='e1'")
reject("update outbox set body_ref='Q2' where event_id='e1'")
reject("update draft set state='DISCARDED' where did='D5'")
assert q(claim,args()).rowcount==1
assert q(claim,args(worker='w2')).rowcount==0
reject("update outbox set worker_id='w2',lease_until=150 where event_id='e1'")
assert q(start,args()).rowcount==1
assert q(finish,args(now=130)).rowcount==0
assert q(expire,args(now=129)).rowcount==0
assert q(expire,args(now=130)).rowcount==1
assert q(due,args(now=139)).rowcount==0
assert q(due,args(now=140)).rowcount==1
second=args(now=141,v=2)
assert q(claim,second).rowcount==1
assert q(start,second).rowcount==1
assert q(finish,args(now=142,v=1)).rowcount==0  # 同一个 worker 再领，老代次回调
assert q(finish,args(worker='w2',now=142,v=2)).rowcount==0
reject("update outbox set state='RETRY_WAIT',next_retry_at=170,claimed_at=null,lease_until=null,worker_id=null,last_error_code='ERR' where event_id='e1'")
q('begin immediate')
assert q(finish,args(now=143,v=2)).rowcount==1
q('rollback')
assert q(finish,args(now=144,v=2)).rowcount==1
assert q(finish,args(now=145,v=2)).rowcount==0
reject("update outbox set state='PENDING',finished_at=null where event_id='e1'")
# 外部结果未知不可自动恢复为待发，手动重试必须新建业务尝试。
external=enqueue.replace("'e1'","'e2'").replace("'ADVANCE'","'EVALUATE'").replace("'D5:Q4','Q4'","'T9','T9'")
reject(external)
q(external.replace('100,2','100,1'))
assert q(claim,args('e2')).rowcount==1
assert q(start,args('e2')).rowcount==1
reject("update outbox set state='UNKNOWN',finished_at=130,claimed_at=null,lease_until=null,worker_id=null where event_id='e2'")
q("update outbox set state='UNKNOWN',last_error_code='SEND_UNCERTAIN',finished_at=130,claimed_at=null,lease_until=null,worker_id=null where event_id='e2'")
reject("update outbox set state='PENDING',finished_at=null where event_id='e2'")
assert q(finish,args('e2')).rowcount==0
# 已保存层允许重试同一总结任务，必须匹配保存点。此处只验证事件约束。
summary=enqueue.replace("'e1'","'e3'").replace("'D5'","'D3'").replace("'ADVANCE'","'SUMMARY'").replace("'D5:Q4','Q4'","'P3:manual1','P3'")
reject(summary.replace("'P3'","'P1'"))
q(summary)
assert q(claim,args('e3')).rowcount==1
assert q(start,args('e3')).rowcount==1
assert q(finish,args('e3',now=120)).rowcount==1
q(enqueue.replace("'e1'","'e4'").replace("D5:Q4","D5:Q5").replace("'Q4'","'Q5'"))
assert q(claim,args('e4')).rowcount==1
assert q(start,args('e4')).rowcount==1
assert q(expire,args('e4',now=130)).rowcount==1
q("update outbox set state='CANCELLED',next_retry_at=null,finished_at=135 where event_id='e4'")
assert q(due,args('e4',now=140)).rowcount==0
q(enqueue.replace("'e1'","'e5'").replace("D5:Q4","D5:Q6").replace("'Q4'","'Q6'"))
q("update outbox set state='FAILED',last_error_code='INVALID_REF',finished_at=115 where event_id='e5'")
assert q("select state from outbox order by event_id").fetchall()==[
    ('SUCCEEDED',),('UNKNOWN',),('SUCCEEDED',),('CANCELLED',),('FAILED',)]
assert not q("pragma foreign_key_check").fetchall()
assert q("pragma integrity_check").fetchone()==('ok',)
assert count+5==47
print("Outbox transition, fencing, recovery and rollback checks passed.")

# 主问与追问中重复出现的文字，按来源回答、事件和码点位置分别验证。
q("insert into check_item values('S','K','D5','K3',null)")
q("insert into rubric values('S','K','P','required')")
for n,seq in [(0,1),(1,3),(2,4)]:
    q("insert into question values('S',?,'K','D5',?,1,'q','LOCAL','VERIFIED')",(f'K{n}',n))
    q("insert into answer values('S',?,?,'D5',1,'TEXT',null,0,0,?,100,1,null)",
      (f'B{n}',f'K{n}','🧭相同' if n==2 else '相同'))
    q("insert into interaction values('S','K',?,?,'D5',?,'ANSWER',?,json_object('answerId',?))",
      (seq,f'K{n}',f'answer{n}',seq,f'B{n}'))
q("insert into interaction values('S','K',2,'K1','D5','hint','HINT',2,'{}')")
q("insert into attempt values('S','X','B2','D5',null,'QUEUED',null,0,0,60000)")
model = ("insert into model_call(sid,tid,call_id,provider_id,model_version,request_digest,auth_version,reserved_at)"
         " values('S','X','M1','service','configured-v1','digest','v1',10)")
tool = ("insert into tool_call(sid,tid,call_id,tool_name,tool_version,request_digest,auth_version,reserved_at)"
        " values('S','X','C1','searchWeb','1','digest','v1',10)")
reject(model)
q("update attempt set state='RUNNING' where tid='X'")
q('begin immediate')
q(model)
q(tool)
q('rollback')
assert not q('select * from model_call').fetchall() and not q('select * from tool_call').fetchall()

# 重放先查原键，即便已用完额度也可复用。相同 ID 不同内容拒绝。
def reserve_search(digest):
    q('begin immediate')
    try:
        row=q("select tool_name,tool_version,request_digest,auth_version,state from tool_call "
              "where sid='S' and tid='X' and call_id='C1'").fetchone()
        if row:
            result=row[-1] if row[:4]==('searchWeb','1',digest,'v1') else 'CONFLICT'
        else:
            q(tool.replace("'digest'","?"),(digest,))
            result='NEW'
        q('commit')
        return result
    except Exception:
        q('rollback')
        raise
assert reserve_search('digest')=='NEW'
assert reserve_search('digest')=='RESERVED'
assert reserve_search('other')=='CONFLICT'
reject(tool)
reject(tool.replace("'C1'","'C0'").replace("'searchWeb'","'unregistered'"))
q(tool.replace("'C1'","'C2'"))
reject(tool.replace("'C1'","'C3'"))
for n in (3,4,5):
    q(tool.replace("'C1'",f"'C{n}'").replace("'searchWeb'","'readFragment'"))
reject(tool.replace("'C1'","'C6'").replace("'searchWeb'","'readPage'"))
assert q("select count(*),sum(tool_name='searchWeb') from tool_call").fetchone()==(5,2)
reject("update tool_call set state='DISPATCHING',started_at=11,auth_version='v2' where call_id='C1'")
reject("update attempt set state='FAILED' where tid='X'")
q("update tool_call set state='DISPATCHING',started_at=11 where tid='X'")
q("update tool_call set state='SUCCEEDED',finished_at=12,elapsed_ms=1,result_ref=call_id where tid='X'")
assert reserve_search('digest')=='SUCCEEDED'
reject("delete from tool_call where call_id='C1'")
for n in range(1,5):
    q(model.replace("'M1'",f"'M{n}'"))
reject("update model_call set state='SUCCEEDED',finished_at=11,result_ref='r' where call_id='M1'")
q("update model_call set state='DISPATCHING',started_at=12 where tid='X'")
q("update model_call set state='FAILED',finished_at=13,error_code='INVALID' where call_id='M1'")
reject(model.replace("'M1'","'M5'"))
reject("update model_call set state='SUCCEEDED',finished_at=14,result_ref='r',error_code=null where call_id='M1'")
reject("update model_call set state='SUCCEEDED',finished_at=14,result_ref='r',input_tokens=-1 where call_id='M2'")
q("update model_call set state='SUCCEEDED',finished_at=14,elapsed_ms=2,result_ref=call_id,input_tokens=30,output_tokens=5 where state='DISPATCHING'")
q('begin immediate')
q("update attempt set state='COMPLETED' where tid='X'")
q("insert into evaluation values('S','EX','B2','D5','X',null,null,'PASSED',null)")
q("insert into finding values('S','EX','P','K','OK','相同',1,'verified')")
evidence="insert into answer_evidence values('S','EX','P','K','B1','K1',3,0,2,'相同',0,'复述')"
q(evidence)
reject(evidence)
reject(evidence.replace("3,0,2,'相同'","2,0,1,'相'"))
reject(evidence.replace("'B1','K1',3","'B0','K1',1"))
independent="insert into answer_evidence values('S','EX','P','K','B2','K2',4,1,3,'相同',1,'另题独立验证')"
reject(independent.replace('4,1,3','4,0,2'))
reject(independent.replace("'相同'","'不同'"))
q(independent)
q('commit')
assert q("select aid,interaction_seq,independent from answer_evidence order by interaction_seq").fetchall()==[('B1',3,0),('B2',4,1)]
reject("update answer_evidence set independent=1 where aid='B1'")
reject("delete from answer_evidence where aid='B1'")
q('begin immediate')
q("delete from finding where eid='EX'")
assert not q("select 1 from answer_evidence").fetchone()
q('rollback')
assert q('select count(*) from answer_evidence').fetchone()==(2,)

# 模拟中断及手动重试，旧调用不能覆盖后继，也不能复用原尝试的额度。
q("insert into attempt values('S','Y','B0','D5',null,'QUEUED',null,0,0,60000)")
q("update attempt set state='RUNNING' where tid='Y'")
q(model.replace("'X'","'Y'"))
q(tool.replace("'X'","'Y'"))
q("update model_call set state='DISPATCHING',started_at=12 where tid='Y'")
q("update model_call set state='UNKNOWN',finished_at=15,error_code='INTERRUPTED' where tid='Y'")
reject("update tool_call set state='DISPATCHING',started_at=16 where tid='Y'")
reject(model.replace("'X'","'Y'").replace("'M1'","'M2'"))
q("update tool_call set state='CANCELLED',finished_at=15,error_code='STOPPED' where tid='Y'")
reject("update attempt set state='COMPLETED' where tid='Y'")
q("update attempt set state='FAILED',reason='UNKNOWN',retryable=1 where tid='Y'")
q("insert into attempt values('S','Z','B0','D5','Y','QUEUED',null,0,61000,121000)")
q("update attempt set state='RUNNING' where tid='Z'")
q(model.replace("'X'","'Z'"))
reject("update model_call set state='SUCCEEDED',result_ref='late',finished_at=16,error_code=null where tid='Y'")
q("update model_call set state='CANCELLED',finished_at=16,error_code='STOPPED' where tid='Z'")
q("update attempt set state='CANCELLED' where tid='Z'")
q('begin immediate')
q("delete from attempt where tid='Z'")
assert not q("select 1 from model_call where tid='Z'").fetchone()
q('rollback')
assert not q("pragma foreign_key_check").fetchall()
assert q("pragma integrity_check").fetchone()==('ok',)
assert count+5==70
print("Answer evidence, replay, budget and interruption checks passed.")

# 资料与索引版本隔离。旧题只按原引用回查。
q("insert into project values('Other','demo')")
stage('foreign','f1','Other')
publish('foreign','Other')
stage('v2','f2')
reject("insert into question_source values('S','K0','bad','foreign','f1',null,null,null,null)")
reject("insert into question_source values('S','K0','bad','v2','f2',null,null,null,null)")
reject("insert into material_revision values('P','bad','doc','s','p','c','h',1,'READY')")
reject("update material_revision set state='READY',fragment_count=2 where project_id='P' and revision_id='v2'")
reject("delete from material_revision where project_id='P' and revision_id='v1'")
reject("update material_fragment set locator='wrong' where project_id='P' and revision_id='v1'")
reject("delete from material_fragment where project_id='P' and revision_id='v1'")
q("insert into model_release values('rel1','BGE-M3','m','CPU','ort1','cfg','weights1',1024,1)")
vec="insert into index_manifest values('P','v2','BGE-M3','b2','cfg','m',1024,1,'hash','ref2','rel1')"
reject(vec)
publish('v2')
reject(vec.replace("1024,1","1024,2"))
reject(vec.replace("1024,1","null,1"))
q(vec.replace("'v2'","'v1'").replace("'b2'","'b1'").replace("'ref2'","'ref1'"))
q("insert into index_slot(project_id,revision_id,engine,build_id) values('P','v1','BGE-M3','b1')")
reject("insert into index_slot(project_id,revision_id,engine,build_id) values('P','v2','BGE-M3','b1')")
reject("delete from index_manifest where build_id='b1'")
q("insert into index_manifest values('P','v2','BM25','k2','seg',null,null,1,'hash','bm',null)")
q("insert into index_slot(project_id,revision_id,engine,build_id) values('P','v2','BM25','k2')")
q(vec)
reject("update index_manifest set dim=768 where build_id='b2'")
reject("update index_slot set revision_id='v2',build_id='b2' where build_id='b1'")

# 两份资料选择、证据和关系随项目指针切换。
def graph(gid,parent,rev):
    q("insert into graph_revision values('P',?,?,'user','edit',10,0)",(gid,parent))
    q("insert into graph_scope values('P',?,'doc',?)",(gid,rev))
    for node in 'ABCDE':
        q("insert into knowledge_node values('P',?,?,?,1,'USER')",(gid,node,node))
graph('g1',None,'v1')
reject("insert into graph_head values('P','g1')")
q("insert into knowledge_edge values('P','g1','e','A','B','PREREQUISITE','VALID','USER')")
reject("update graph_revision set sealed=1 where gid='g1'")
reject("insert into edge_evidence values('P','g1','e','v2','f2','different version')")
reject("insert into node_evidence values('P','g1','B','v1','f2','different source')")
q("insert into edge_evidence values('P','g1','e','v1','f1','support')")
q("insert into node_evidence values('P','g1','A','v1','f1','support')")
q("update graph_revision set sealed=1 where gid='g1'")
q("insert into graph_head values('P','g1')")
reject("delete from edge_evidence where gid='g1'")
reject("update knowledge_node set label='new' where gid='g1'")
reject("insert into knowledge_node values('P','g1','F','F',1,'USER')")
reject("insert into graph_revision values('P','bad',null,'u','stale',11,0)")
graph('g2','g1','v2')
graph('racing','g1','v1')
q("update graph_revision set sealed=1 where gid='racing'")
reject("insert into knowledge_edge values('P','g2','bad','B','A','RELATED','VALID','USER')")
reject("insert into knowledge_edge values('P','g2','bad','B','B','PREREQUISITE','PENDING','USER')")
reject("insert into knowledge_edge values('P','g2','bad','A','Z','PREREQUISITE','PENDING','USER')")
q("insert into knowledge_edge values('P','g2','e','A','B','PREREQUISITE','PENDING','USER')")
q("insert into knowledge_edge values('P','g2','other','A','E','RELATED','PENDING','USER')")
for src,dst in ['BC','CB','CD','EB']:
    q("insert into knowledge_edge values('P','g2',?,?,?,'PREREQUISITE','VALID','USER')",(src+dst,src,dst))
    q("insert into edge_evidence values('P','g2',?,'v2','f2','support')",(src+dst,))
reject("update graph_head set gid='g2' where project_id='P'")
q("update graph_revision set sealed=1 where gid='g2'")
visible = ("select revision_id,engine,build_id from graph_head join graph_scope using(project_id,gid) "
           "join index_slot using(project_id,revision_id) where project_id='P' order by engine")
swap="update graph_head set gid='g2' where project_id='P' and gid='g1'"
q('begin immediate')
assert q(swap).rowcount==1
assert q(visible).fetchall()==[('v2','BM25','k2')]
q('rollback')
assert q(visible).fetchall()==[('v1','BGE-M3','b1')]
assert q(swap).rowcount==1 and q(swap).rowcount==0
reject("update graph_head set gid='racing' where project_id='P'")
assert q(visible).fetchall()==[('v2','BM25','k2')]
q("insert into index_slot(project_id,revision_id,engine,build_id) values('P','v2','BGE-M3','b2')")
assert q(visible).fetchall()==[('v2','BGE-M3','b2'),('v2','BM25','k2')]
assert q("select revision_id,fragment_id from question_source where qid='Q'").fetchone()==('v1','f1')
reject("delete from graph_revision where gid='g2'")
q("delete from graph_revision where gid='racing'")
# 释放旧图与派生索引后，原题仍阻止对 v1 的删除。末尾回滚。
q('begin immediate')
q("delete from graph_revision where gid='g1'")
q("delete from index_slot where build_id='b1'")
q("delete from index_manifest where build_id='b1'")
reject("delete from material_revision where project_id='P' and revision_id='v1'")
q('rollback')
assert not q("pragma foreign_key_check").fetchall()
assert q("pragma integrity_check").fetchone()==('ok',)

# 小型确定性样例。按双向可达性求强连通分量，作为正式线性算法的对照。
def order(nodes,edges,priority):
    nodes=set(nodes)
    links={(a,b) for a,b in edges if a in nodes and b in nodes}
    def reach(x):
        seen={x}
        todo=[x]
        while todo:
            v=todo.pop()
            for a,b in links:
                if a==v and b not in seen:
                    seen.add(b)
                    todo.append(b)
        return seen
    descendants={a:reach(a) for a in nodes}
    cyclic={(a,b) for a,b in links if a in descendants[b]}
    links-=cyclic
    result=[]
    while nodes:
        available=nodes-{b for a,b in links if a in nodes}
        choice=min(available,key=lambda n:(priority.get(n,()),n))
        nodes.remove(choice)
        result.append(choice)
    return ''.join(result),cyclic
edges=q("select src,dst from graph_head join knowledge_edge using(project_id,gid) "
        "where project_id='P' and status='VALID' and kind='PREREQUISITE'").fetchall()
assert set(edges)=={('B','C'),('C','B'),('C','D'),('E','B')}
assert order('ABCDE',edges,{})==('ACDEB',{('B','C'),('C','B')})
assert order('ABCD',edges,{})[0]=='ABCD'  # E 本轮已终止，B 不再等待
assert order('ABC',[],{'A':(1,0),'B':(0,1),'C':(0,0)})[0]=='CBA'

# 两路排名的合成对照。以相同的片段 ID 模拟同版本范围中的片段。
def fuse(routes):
    scores,first={},{}
    for route in routes:
        for rank,f in enumerate(dict.fromkeys(route),1):
            if rank>10:break
            scores[f]=scores.get(f,0)+1/(60+rank)
            first[f]=min(rank,first.get(f,rank))
    return sorted(scores,key=lambda f:(-scores[f],first[f],f))[:5]
initial=fuse(['aabcdegh','abcdegh'])
assert initial==list('abcde')
def complete(first,remaining):
    # 每次定向检索占用一个工具名额。保留每项第一条经核实的独立依据。
    chosen={}
    evidence={**{f:'P1' for f in 'abcde'},'g':'P2','h':'P3'}
    for f in first:
        chosen.setdefault(evidence[f],f)
    for point,f in [('P2','g'),('P3','h')]:
        if point not in chosen and remaining>0:
            remaining-=1
            chosen[point]=f
    return set(chosen.values()),remaining
assert complete(initial,2)==({'a','g','h'},0)
assert complete(initial,1)==({'a','g'},0)
assert complete(initial,0)==({'a'},0)
assert count+5==99
print('Revision isolation, rollback, graph ordering and synthetic retrieval examples passed.')
# 同一录音重新识别，旧结果、旧授权和旧稿不得覆盖当前内容。
q("insert into check_item values('S','voice','D5','v',null)")
for i in range(3):
    q("insert into question values('S',?,'voice','D5',?,1,'voice','LOCAL','VERIFIED')",(f'V{i}',i))
start_voice="insert into recording values('S','M2','V0','D5',2,'CAPTURING',1,null)"
audio="insert into voice_temp values('S','M2','AUDIO','audio2','digest',2,100,200)"
task="insert into transcription_task values('S','x1','M2',2,'LOCAL','hash',null,'QUEUED')"
q(start_voice)
reject(start_voice.replace("'M2'","'M3'"))
reject(audio)
reject("update recording set state='READY',ended_at=0 where rid='M2'")
q("update recording set state='READY',ended_at=100 where rid='M2'")
reject(task)
q(audio)
reject(task.replace("'M2',2","'M2',1"))
reject(task.replace("LOCAL","EXTERNAL"))
q(task)
reject(task.replace("'x1'","'x2'"))
reject("update transcription_task set state='SUCCEEDED' where transcription_id='x1'")
q("update transcription_task set state='RUNNING' where transcription_id='x1'")
reject("update transcription_task set state='UNKNOWN' where transcription_id='x1'")
reject("update recording set state='INVALID' where rid='M2'")
reject("delete from recording where rid='M2'")
q("begin immediate")
q("update transcription_task set state='CANCELLED' where transcription_id='x1'")
remote=task.replace("'x1'","'x2'").replace("'LOCAL','hash',null","'EXTERNAL','hash2','grant1'")
q(remote)
q("commit")
reject("update transcription_task set state='SUCCEEDED' where transcription_id='x1'")
q("update transcription_task set state='RUNNING' where transcription_id='x2'")
reject("update transcription_task set grant_id='new',state='FAILED' where transcription_id='x2'")
q("update transcription_task set state='UNKNOWN' where transcription_id='x2'")
reject(remote.replace("'x2'","'x3'"))
q(task.replace("'x1'","'x3'"))
q("update transcription_task set state='RUNNING' where transcription_id='x3'")
accept_voice = ("update transcription_task set state='SUCCEEDED' where sid='S' and rid='M2' "
                "and transcription_id=? and input_version=2 and state='RUNNING'")
assert q(accept_voice,('x1',)).rowcount==0 and q(accept_voice,('x2',)).rowcount==0
q('begin immediate')
assert q(accept_voice,('x3',)).rowcount==1
q("insert into voice_temp values('S','M2','TRANSCRIPT','raw2','raw',2,101,201)")
q('commit')
assert q("select state from recording where rid='M2'").fetchone()==('REVIEW',)
assert q(accept_voice,('x3',)).rowcount==0
reject(task.replace("'x1'","'x4'"))
reject("delete from transcription_task where transcription_id='x1'")
reject("update recording set input_version=5 where rid='M2'")
q("update recording set input_version=3 where rid='M2'")
edit="insert into voice_temp values('S','M2','EDIT','edit3','digest',3,102,202)"
reject(edit.replace("3,102","2,102"))
q(edit)
reject("update voice_temp set file_key='other' where file_key='edit3'")
reject("update draft set state='DISCARDED' where did='D5'")
voice_answer="insert into answer values('S','VA','V0','D5',3,'VOICE','M2',0,0,'checked',99,110,105)"
reject(voice_answer)
q("begin immediate")
q("update recording set state='CONFIRMED' where rid='M2'")
reject(voice_answer.replace("'D5',3","'D5',2"))
q(voice_answer)
q("rollback")
assert q("select count(*) from voice_temp where rid='M2'").fetchone()==(3,)
assert not q("select 1 from voice_cleanup where file_key='edit3'").fetchone()
q('begin immediate')
q("update recording set state='CONFIRMED' where rid='M2'")
q(voice_answer)
q("insert into attempt values('S','VT','VA','D5',null,'QUEUED',null,0,0,60000)")
q("insert into answer_receipt values('S','voice-submit','D5','VA','VT','hash',1)")
q('commit')
assert not q("select 1 from voice_temp where rid='M2'").fetchone()
assert q("select count(*) from voice_cleanup where file_key in ('audio2','raw2','edit3')").fetchone()==(3,)
reject("update recording set state='INVALID' where rid='M2'")
# 重录后改文字。模拟文件被占用，重试只针对同一文件键。
q(start_voice.replace("'M2','V0'","'M3','V1'"))
q("update recording set state='INVALID' where rid='M3'")
q(start_voice.replace("'M2','V0'","'M4','V1'"))
q("update recording set state='READY',ended_at=105 where rid='M4'")
reject(audio.replace("'M2'","'M4'"))
q(audio.replace("'M2'","'M4'").replace("'audio2'","'audio4'"))
text_answer="insert into answer values('S','VB','V1','D5',4,'TEXT',null,0,0,'manual',100,201,null)"
reject(text_answer)
q("update recording set state='INVALID' where rid='M4'")
q(text_answer)
q("update voice_cleanup set retries=retries+1,next_retry_at=310,last_error='BUSY' where file_key='audio4'")
assert q("delete from voice_cleanup where file_key='audio4' and next_retry_at<=309").rowcount==0
assert q("delete from voice_cleanup where file_key='audio4' and next_retry_at<=310").rowcount==1
assert q("select confirmed_text from answer where aid='VB'").fetchone()==('manual',)
q(start_voice.replace("'M2','V0'","'M5','V2'"))
q("update recording set state='READY',ended_at=110 where rid='M5'")
q(audio.replace("'M2'","'M5'").replace("'audio2'","'audio5'"))
assert q("select file_key from voice_temp where expires_at<=199").fetchall()==[]
assert q("select file_key from voice_temp where expires_at<=200").fetchall()==[('audio5',)]
q("update recording set state='INVALID' where rid='M5'")
q("delete from recording where rid='M5'")
assert q("select 1 from voice_cleanup where file_key='audio5'").fetchone()==(1,)
assert not q("pragma foreign_key_check").fetchall()
assert q("pragma integrity_check").fetchone()==('ok',)
assert count+5==124
print("Transcription identity, recovery, expiry and cleanup queue checks passed.")

# 第 11 章：合成资源记录和调度决策，只检验规则，不启动实际模型。
def estimate(values,baseline):
    # 输入从旧到新，最多取最近 20 个同类有效样本。只使用整数计算。
    v=values[-20:]
    if not v:return baseline
    peak=max(sorted(v)[(95*len(v)+99)//100-1],max(v[-3:]))
    return max(baseline,(peak*115+99)//100)
sample="insert into resource_sample values('s1','rel1','cpu8','batch4','WORKSPACE',100,null,112,null,null,10)"
q(sample)
reject(sample)
reject(sample.replace("'s1'","'s2'").replace('100,null','-1,null'))
reject(sample.replace("'s1'","'s2'").replace('112,null,null','112,30,10'))
reject("update resource_sample set peak_ram=9")
q("insert into resource_sample values('s3','rel1','cpu8','batch8','WORKSPACE',800,null,850,null,null,11)")
q("insert into resource_sample values('s4','rel1','cpu8','batch4','RESIDENT',600,null,620,null,null,12)")
rows=q("select peak_ram from resource_sample where release_id='rel1' and device_profile='cpu8' "
       "and input_profile='batch4' and phase='WORKSPACE' order by measured_at desc,sample_id limit 20").fetchall()
assert rows==[(100,)]
assert estimate([],120)==120 and estimate([100],120)==120
assert estimate([100]*19+[200],120)==230
assert estimate([200]+[100]*19,120)==120
assert estimate([200,200]+[100]*18,120)==230

def priority(base,wait_seconds):
    return base if base<3 else max(2,base-wait_seconds//60)
assert [priority(4,t) for t in [59,60,119,120,600]]==[4,3,3,2,2]
assert priority(3,60)==2 and priority(1,300)==1
def yield_action(can_resume,at_boundary,saved,stopped,workspace_free):
    if not can_resume:return 'WAIT_FOR_END'
    if not at_boundary or not saved:return 'KEEP_SLOT'
    return 'REQUEUE' if stopped and workspace_free else 'KEEP_SLOT'
assert yield_action(False,True,True,True,True)=='WAIT_FOR_END'
assert yield_action(True,True,False,True,True)=='KEEP_SLOT'
assert yield_action(True,True,True,True,False)=='KEEP_SLOT'
assert yield_action(True,True,True,True,True)=='REQUEUE'

# 已验证的模型、配置与向量索引由一条指针共同选择。
q("insert into model_release values('rel2','BGE-M3','m2','CPU','ort2','cfg2','weights2',768,2)")
reject("update model_release set runtime_hash='bad' where release_id='rel2'")
reject("insert into model_head values('BGE-M3','CPU','rel2',1)")
candidate="insert into index_manifest values('P','v2','BGE-M3','b3','cfg2','m2',768,1,'hash3','ref3','rel2')"
reject(candidate.replace("'cfg2'","'cfg'"))
reject(candidate.replace("'m2'","'m'"))
reject(candidate.replace('768','1024'))
reject(candidate.replace("'rel2'","null"))
q(candidate)
reject("delete from model_release where release_id='rel2'")
current=("select build_id,release_id,model_version,dim,generation from index_slot "
         "join index_manifest using(project_id,revision_id,engine,build_id) "
         "where project_id='P' and revision_id='v2' and engine='BGE-M3'")
swap=("update index_slot set build_id=?,generation=generation+1 where project_id='P' "
      "and revision_id='v2' and engine='BGE-M3' and build_id=? and generation=?")
prepare="insert into model_change values('op','P/v2/BGE-M3','b2','b3',1,'PREPARED',null)"
q(prepare)
reject(prepare.replace("'op'","'collision'"))
reject("delete from model_change where change_id='op'")
reject("update model_change set state='ACCEPTED' where change_id='op'")
reject("update index_slot set build_id='b3' where build_id='b2'")
for end in ('rollback','commit'):
    q('begin immediate')
    assert q(swap,('b3','b2',1)).rowcount==1
    assert q("update model_change set state='OBSERVING' where change_id='op' and state='PREPARED'").rowcount==1
    q(end)
    if end=='rollback':
        assert q(current).fetchone()==('b2','rel1','m',1024,1)
        assert q("select state from model_change where change_id='op'").fetchone()==('PREPARED',)
assert q(current).fetchone()==('b3','rel2','m2',768,2)
reject("update model_change set state='ROLLED_BACK' where change_id='op'")
q('begin immediate')
assert q(swap,('b2','b3',2)).rowcount==1
q("update model_change set state='ROLLED_BACK',reason='probe failed' where change_id='op'")
q('commit')
assert q(current).fetchone()==('b2','rel1','m',1024,3)
assert q(swap,('b3','b2',1)).rowcount==0  # 指针值相同，旧代次仍然无效
reject("update model_change set state='ACCEPTED' where change_id='op'")
q("insert into model_release values('asr1','Whisper','small','CUDA','cuda1','prompt1','wa',null,1)")
q("insert into model_release values('asr2','Whisper','small','CUDA','cuda2','prompt2','wb',null,2)")
reject("insert into model_head values('Whisper','CPU','asr1',1)")
q("insert into model_head values('Whisper','CUDA','asr1',1)")
reject("update model_head set release_id='asr2' where model_id='Whisper'")
q("update model_head set release_id='asr2',generation=2 where release_id='asr1'")
q("update model_head set release_id='asr1',generation=3 where release_id='asr2'")
assert q("select release_id,generation from model_head").fetchall()==[('asr1',3)]
assert not q("pragma foreign_key_check").fetchall()
assert q("pragma integrity_check").fetchone()==('ok',)
assert count+5==143
print('Resource profile, priority aging, yield, release and rollback checks passed.')
print('Rejected:',count+5,'including 5 previous gaps. Positive paths and integrity checks passed.')
cx.close()

# 两个连接同时申请第 5 个工具名额和第 2 个搜索名额。退出时清理独立临时库。
from concurrent.futures import ThreadPoolExecutor
import tempfile,threading
with tempfile.TemporaryDirectory(prefix='knowrift-v09-') as temp:
    fn=str(Path(temp)/'ledger.sqlite')
    db=sqlite3.connect(fn,isolation_level=None)
    db.executescript(ddl)
    db.executescript("""
    INSERT INTO project VALUES('P','test');
    INSERT INTO session VALUES('S','P','DAILY','topic',NULL);
    INSERT INTO draft VALUES('S','D',NULL,'ACTIVE',0,0,0,'{}');
    INSERT INTO check_item VALUES('S','I','D','k',NULL);
    INSERT INTO question VALUES('S','Q','I','D',0,1,'q','LOCAL','VERIFIED');
    INSERT INTO answer VALUES('S','A','Q','D',1,'TEXT',NULL,0,0,'ok',1,1,NULL);
    INSERT INTO attempt VALUES('S','T','A','D',NULL,'QUEUED',NULL,0,0,60000);
    UPDATE attempt SET state='RUNNING' WHERE tid='T';
    """)
    stmt="INSERT INTO tool_call(sid,tid,call_id,tool_name,tool_version,request_digest,auth_version,reserved_at) VALUES('S','T',?,?,'1','h','auth',1)"
    db.executemany(stmt,[('c1','searchWeb'),('c2','readPage'),('c3','readFragment'),('c4','retrieveEvidence')])
    start=threading.Barrier(2,timeout=5)
    def compete(k):
        c=sqlite3.connect(fn,isolation_level=None,timeout=5)
        try:
            c.execute('pragma foreign_keys=on')
            c.execute('pragma recursive_triggers=on')
            start.wait()
            c.execute('begin immediate')
            c.execute(stmt,(k,'searchWeb'))
            c.execute('commit')
            return 'success'
        except sqlite3.IntegrityError as e:
            c.execute('rollback')
            return str(e)
        finally:c.close()
    with ThreadPoolExecutor(2) as pool:
        result=sorted(pool.map(compete,['c5','c6']))
    counts=db.execute("select count(*), sum(tool_name='searchWeb') from tool_call").fetchone()
    print(result,counts)
    assert result==['CALL_NOT_ADMISSIBLE','success'] and counts==(5,2)
    assert db.execute('pragma integrity_check').fetchone()==('ok',)
    assert not db.execute('pragma foreign_key_check').fetchall()
    db.close()

# V0.18 专项。独立运行，不修改原回归数据。
import json
import re
newdb = sqlite3.connect(':memory:', isolation_level=None)
newdb.executescript(ddl)
def run18(statement, *args):
    return newdb.execute(statement, args)

rejections = []
def blocked18(reason, statement, *args):
    try:
        run18(statement, *args)
    except sqlite3.IntegrityError as error:
        assert reason in str(error), (reason, error)
        rejections.append(reason)
    else:
        raise AssertionError(statement)

cas = ddl.split("/* BEGIN_DRAFT_CAS\n")[1].split("\nEND_DRAFT_CAS")[0]
manual = Path(__file__).with_name("知隙详细设计说明书_V0.18.md").read_text(encoding="utf-8")
assert cas in manual.split("### 6.4 ")[1].split("### 6.5 ")[0]
run18("INSERT INTO project VALUES ('X','sample')")
run18("INSERT INTO session VALUES ('SX','X','INTERVIEW','topic',NULL)")
run18("""INSERT INTO draft VALUES ('SX','DA',NULL,'ACTIVE',7,12,0,?)""",json.dumps({"phase":"PRESENTING"}))
def snapshot18():
    return run18("SELECT cv,cp,elapsed_ms,position_json FROM draft WHERE did='DA'").fetchone()

params = dict(sid='SX', did='DA', expected=7, read_cp=12, base=None, elapsed=0, position=snapshot18()[3])
run18("BEGIN IMMEDIATE")
run18("UPDATE draft SET cp=13,position_json=? WHERE did='DA'",json.dumps({"phase":"ANSWERING"}))
put_receipt = "INSERT INTO presentation_receipt VALUES ('SX','DA',?,'digest','shown-1','q1','TEXT_VISIBLE',13)"
run18(put_receipt,'op1')
run18("COMMIT")
blocked18("UNIQUE",put_receipt,'double')
blocked18("RETAIN_IDENTITY","DELETE FROM presentation_receipt")
assert newdb.execute(cas,params).rowcount==0
assert snapshot18()[:2]==(7,13)
run18("UPDATE draft SET cp=14,elapsed_ms=8000 WHERE did='DA'")
blocked18("CHECKPOINT_ORDER","UPDATE draft SET cp=15,elapsed_ms=5000 WHERE did='DA'")
blocked18("CHECKPOINT_ORDER","UPDATE draft SET cv=cv+1 WHERE did='DA'")
run18("BEGIN IMMEDIATE")
cv,cp,elapsed,pos=snapshot18()
merged=dict(json.loads(pos),newFact=True)
params.update(read_cp=cp,elapsed=elapsed,position=json.dumps(merged))
assert newdb.execute(cas,params).rowcount==1
run18("COMMIT")
assert snapshot18()[:3]==(8,15,8000) and json.loads(snapshot18()[3])['phase']=='ANSWERING'
assert run18("SELECT result_cp FROM presentation_receipt WHERE op_key='op1'").fetchone()==(13,)
assert newdb.execute(cas,params).rowcount==0

def finish18(did,point,finished):
    run18("BEGIN IMMEDIATE")
    run18("INSERT INTO savepoint_record VALUES ('SX',?,?,1,?)",point,did,finished)
    run18("UPDATE draft SET state='SAVED' WHERE did=?",did)
    run18("UPDATE session SET head_save_id=? WHERE sid='SX'",point)
    run18("COMMIT")

finish18('DA','P1',0)
blocked18("INVALID_SUMMARY_AUDIENCE","INSERT INTO summary_task VALUES ('FULL','SX','P1','PENDING',NULL)")
run18("INSERT INTO summary_task VALUES ('PROGRESS','SX','P1','PENDING',NULL)")
blocked18("IMMUTABLE_SUMMARY_AUDIENCE","UPDATE summary_task SET audience='FULL'")
blocked18("INVALID_SESSION_HEAD","UPDATE session SET mode='DAILY' WHERE sid='SX'")

def continue18(key,point,digest,did):
    run18("BEGIN IMMEDIATE")
    try:
        old=run18("SELECT digest,did FROM continue_receipt WHERE sid='SX' AND op_key=?",key).fetchone()
        if old:
            result=old[1] if old[0]==digest else 'CONTENT_CONFLICT'
        elif run18("SELECT 1 FROM draft WHERE sid='SX' AND state='ACTIVE'").fetchone():
            result='ACTIVE_DRAFT_EXISTS'
        else:
            run18("INSERT INTO draft VALUES ('SX',?,?,'ACTIVE',0,0,8000,'{}')",did,point)
            run18("INSERT INTO continue_receipt VALUES ('SX',?,?,?,?,2)",key,digest,point,did)
            result=did
        run18("COMMIT")
        return result
    except Exception:
        run18("ROLLBACK")
        raise

assert continue18('k','P1','P1-v','DB')=='DB'
assert continue18('k','P1','P1-v','ignored')=='DB'
assert continue18('k','P1','different','ignored')=='CONTENT_CONFLICT'
assert continue18('other','P1','P1-v','DC')=='ACTIVE_DRAFT_EXISTS'
blocked18("UNIQUE","INSERT INTO draft VALUES ('SX','DX','P1','ACTIVE',0,0,0,'{}')")
run18("UPDATE draft SET state='DISCARDED' WHERE did='DB'")
assert continue18('k','P1','P1-v','ignored')=='DB'
assert not run18("SELECT 1 FROM draft WHERE state='ACTIVE'").fetchone()
assert continue18('k2','P1','P1-v','DC')=='DC'
finish18('DC','P2',1)
run18("INSERT INTO summary_task VALUES ('FULL','SX','P2','PENDING',NULL)")
assert run18("SELECT audience FROM summary_task ORDER BY save_id").fetchall()==[('PROGRESS',),('FULL',)]
for point in ('P1','P2'):
    blocked18("INVALID_DRAFT_BASE","INSERT INTO draft VALUES ('SX','late',?,'ACTIVE',0,0,0,'{}')",point)

run18("INSERT INTO service_config_version VALUES ('svc',1,'test','endpoint',NULL,'ref',1,1)")
run18("INSERT INTO external_grant VALUES ('grant',1,'X','ASR','test','endpoint','scope','ONCE',100,0)")
dispatch18="""INSERT INTO external_dispatch VALUES (?,?,'grant',?,'svc',?,
 'X','ASR',?,'input',?,'DISPATCHING')"""
for scope,tick in [('other',50),('scope',100)]:
    blocked18("DISPATCH_NOT_ALLOWED",dispatch18,'a','1',1,1,scope,tick)
run18(dispatch18,'a','1',1,1,'scope',50)
blocked18("DISPATCH_NOT_ALLOWED",dispatch18,'b','2',1,1,'scope',51)
run18("UPDATE external_grant SET revoked=1")
blocked18("DISPATCH_NOT_CURRENT","UPDATE external_dispatch SET state='ACCEPTED'")
run18("UPDATE external_dispatch SET state='REJECTED'")
blocked18("IMMUTABLE_GRANT","UPDATE external_grant SET revoked=0")
run18("INSERT INTO external_grant VALUES ('grant',2,'X','ASR','test','endpoint','scope','ONCE',200,0)")
run18("UPDATE service_config_version SET active=0")
run18("INSERT INTO service_config_version VALUES ('svc',2,'test','endpoint',NULL,'newref',2,1)")
blocked18("DISPATCH_NOT_ALLOWED",dispatch18,'b','2',1,2,'scope',52)
blocked18("DISPATCH_NOT_ALLOWED",dispatch18,'b','2',2,1,'scope',52)
blocked18("UNIQUE",dispatch18,'b','1',2,2,'scope',52)
run18(dispatch18,'b','2',2,2,'scope',52)
run18("UPDATE external_dispatch SET state='ACCEPTED' WHERE dispatch_id='b'")
pub="INSERT INTO restore_publication VALUES ('job','package','mapping','Y',1,30)"
run18("BEGIN IMMEDIATE")
run18("INSERT INTO project VALUES ('Y','restored')")
run18(pub)
run18("ROLLBACK")
assert not run18("SELECT 1 FROM restore_publication").fetchone()
assert not run18("SELECT 1 FROM project WHERE project_id='Y'").fetchone()
run18("BEGIN IMMEDIATE")
run18("INSERT INTO project VALUES ('Y','restored')")
run18(pub)
run18("COMMIT")
blocked18("UNIQUE",pub)
assert run18("SELECT project_id FROM restore_publication WHERE restore_id='job'").fetchone()==('Y',)
assert not run18("PRAGMA foreign_key_check").fetchall()
assert run18("PRAGMA integrity_check").fetchone()==('ok',)
print("V0.18 checkpoint, continuation, summaries, grant and restore publication passed. Additional rejections:", len(rejections))
newdb.close()
