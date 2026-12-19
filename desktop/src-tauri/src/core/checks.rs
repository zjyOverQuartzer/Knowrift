use super::{CoreClient, Workspace};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

#[derive(Clone, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Scope {
    pub project_id: String,
    pub session_id: String,
    draft_id: String,
    expected_content_version: u64,
    presentation_id: String,
    visible_question_id: String,
}

fn property<'a>(data: &'a Value, key: &str) -> Result<&'a str, String> {
    data[key].as_str().ok_or_else(|| "INVALID_RESPONSE".into())
}

pub fn start(core: &CoreClient, project: &str, scope: &str, key: &str, retest_finding: Option<&str>) -> Result<Value, String> {
    let mut body = json!({
        "projectId":project, "scopeRef":scope, "idempotencyKey":key, "mode":"DAILY",
        "allowSearch":false, "allowExtension":false
    });
    if let Some(finding) = retest_finding {
        body["retestFinding"] = json!(finding);
    }
    core.material_request(
        &["sessions"],
        &[],
        Some(body),
    )
}

pub fn pair(core: &CoreClient, project: &str, session: &str) -> Result<Value, String> {
    for _ in 0..4 {
        let snapshot =
            core.material_request(&["sessions", session], &[("projectId", project)], None)?;
        match pair_snapshot(core, project, session, &snapshot["session"]) {
            Ok(visible) if snapshot["coreInstanceId"] == core.identity().0 => {
                return Ok(json!({"snapshot":snapshot,"visible":visible}));
            }
            Err(code) if code == "STALE_VERSION" => continue,
            Err(code) => return Err(code),
            Ok(_) => return Err("INVALID_RESPONSE".into()),
        }
    }
    Err("STALE_VERSION".into())
}

fn pair_snapshot(
    core: &CoreClient,
    project: &str,
    session: &str,
    current: &Value,
) -> Result<Value, String> {
    let draft = property(current, "draftId")?;
    let shown = property(&current["presentation"], "presentationId")?;
    let cv = current["contentVersion"]
        .as_u64()
        .ok_or("INVALID_RESPONSE")?
        .to_string();
    let cp = current["checkpointVersion"]
        .as_u64()
        .ok_or("INVALID_RESPONSE")?
        .to_string();
    let visible = core.material_request(
        &["sessions", session, "visible"],
        &[
            ("projectId", project),
            ("draftId", draft),
            ("presentationId", shown),
            ("contentVersion", &cv),
            ("checkpointVersion", &cp),
        ],
        None,
    )?;
    if current["sessionId"] != session
        || visible["sessionId"] != session
        || visible["draftId"] != draft
        || visible["presentationId"] != shown
        || visible["contentVersion"] != current["contentVersion"]
        || visible["checkpointVersion"] != current["checkpointVersion"]
        || visible["phase"] != current["presentation"]["phase"]
        || (!matches!(
            current["presentation"]["phase"].as_str(),
            Some("WAITING" | "ENDED")
        ) && visible["visibleQuestionId"] != current["presentation"]["visibleQuestionId"])
    {
        return Err("INVALID_RESPONSE".into());
    }
    Ok(visible)
}

pub fn present(
    core: &CoreClient,
    instance: &str,
    scope: Scope,
    key: &str,
    tick: u64,
) -> Result<Value, String> {
    must_match(core, instance)?;
    let mut body = json!(scope);
    body["event"] = json!("TEXT_VISIBLE");
    body["occurredAtTickMs"] = json!(tick);
    body["idempotencyKey"] = json!(key);
    core.material_request(
        &["sessions", &scope.session_id, "presentations"],
        &[],
        Some(body),
    )
}

pub fn edit(
    core: &CoreClient,
    instance: &str,
    scope: Scope,
    key: &str,
    segment: &str,
    version: u64,
    text: &str,
) -> Result<Value, String> {
    must_match(core, instance)?;
    let mut body = json!(scope);
    body.as_object_mut()
        .ok_or("INVALID_ARGUMENT")?
        .remove("sessionId");
    body["idempotencyKey"] = json!(key);
    body["action"] = json!("EDIT_TEXT");
    body["segmentId"] = json!(segment);
    body["expectedInputVersion"] = json!(version);
    body["text"] = json!(text);
    core.material_request(&["sessions", &scope.session_id, "inputs"], &[], Some(body))
}

pub fn hint(
    core: &CoreClient,
    instance: &str,
    scope: Scope,
    key: &str,
    hint_id: Option<String>,
    state: &str,
) -> Result<Value, String> {
    must_match(core, instance)?;
    let mut body = json!(scope);
    body.as_object_mut()
        .ok_or("INVALID_ARGUMENT")?
        .remove("sessionId");
    body["idempotencyKey"] = json!(key);
    let endpoint = match state {
        "REQUEST" => "hints",
        "UNRESOLVED" | "SHOWN" => {
            body["hintId"] = json!(hint_id.ok_or("INVALID_ARGUMENT")?);
            body["state"] = json!(state);
            body["channel"] = json!("TEXT");
            body["occurredAtTickMs"] = json!(super::answers::tick());
            "hint-deliveries"
        }
        _ => return Err("INVALID_ARGUMENT".into()),
    };
    core.material_request(&["sessions", &scope.session_id, endpoint], &[], Some(body))
}

fn must_match(core: &CoreClient, instance: &str) -> Result<(), String> {
    if core.identity().0 != instance {
        return Err("INSTANCE_EXPIRED".into());
    }
    Ok(())
}

pub fn follow(
    core: &CoreClient,
    instance: &str,
    project: &str,
    session: &str,
    send: impl Fn(Value) -> bool,
    cancelled: impl Fn() -> bool,
) -> Result<(), String> {
    must_match(core, instance)?;
    core.follow_session(
        project,
        session,
        |snapshot| {
            let Ok(visible) = pair_snapshot(core, project, session, &snapshot.session) else {
                return false;
            };
            send(json!({"pair":{"visible":visible,"snapshot":{
                "coreInstanceId":snapshot.core_instance_id,"streamId":snapshot.stream_id,
                "cursor":snapshot.cursor,"session":snapshot.session,"tasks":snapshot.tasks
            }}}))
        },
        |_| send(json!({"changed":true})),
        cancelled,
        |online| online && send(json!({"online":true})),
    )
    .map_err(str::to_owned)
}

pub fn checklist(
    workspace: &Workspace,
    project: String,
    session: String,
    instance: String,
) -> impl FnOnce() -> Result<Value, String> + use<> {
    let send = workspace.check_sender();
    move || {
        send(
            instance,
            json!({"action":"checklist","projectId":project,"sessionId":session}),
        )
    }
}

pub fn clock_scope(scope: Scope, segment: String) -> Value {
    let mut body = json!(scope);
    body["action"] = json!("clock");
    body["segmentId"] = json!(segment);
    body
}

pub fn clock(
    workspace: &Workspace,
    instance: String,
    scope: Scope,
    segment: String,
) -> impl FnOnce() -> Result<Value, String> + use<> {
    let send = workspace.check_sender();
    move || send(instance, clock_scope(scope, segment))
}

#[allow(clippy::too_many_arguments)]
pub fn retry_evaluation(
    workspace: &Workspace,
    instance: String,
    project: String,
    session: String,
    draft: String,
    content_version: u64,
    answer: String,
    previous_attempt: String,
    key: String,
) -> impl FnOnce() -> Result<Value, String> + use<> {
    let send = workspace.check_sender();
    move || {
        send(
            instance,
            json!({"action":"retry","projectId":project,"sessionId":session,
        "draftId":draft,"expectedContentVersion":content_version,"answerId":answer,
        "previousAttemptId":previous_attempt,"idempotencyKey":key}),
        )
    }
}

#[allow(clippy::too_many_arguments)]
pub fn review(
    workspace: &Workspace,
    instance: String,
    project: String,
    session: String,
    draft: String,
    content_version: u64,
    prior: String,
    reason: String,
    answer: String,
    key: String,
) -> impl FnOnce() -> Result<Value, String> + use<> {
    let send = workspace.check_sender();
    move || {
        send(
            instance,
            json!({"action":"review","projectId":project,"sessionId":session,
        "draftId":draft,"expectedContentVersion":content_version,"prior":prior,"reason":reason,
        "answerId":answer,"idempotencyKey":key}),
        )
    }
}

pub fn progress(
    workspace: &Workspace,
    instance: String,
    project: String,
    session: String,
    draft: String,
    content_version: u64,
    question: String,
    answer: String,
    key: String,
) -> impl FnOnce() -> Result<Value, String> + use<> {
    let send = workspace.check_sender();
    move || {
        send(
            instance,
            json!({"action":"progress","projectId":project,"sessionId":session,
        "draftId":draft,"expectedContentVersion":content_version,"questionId":question,
        "answerId":answer,"idempotencyKey":key}),
        )
    }
}

pub fn retry_receipt(
    workspace: &Workspace,
    instance: String,
    project: String,
    session: String,
    answer: String,
    key: String,
) -> impl FnOnce() -> Result<Value, String> + use<> {
    let send = workspace.check_sender();
    move || {
        send(
            instance,
            json!({"action":"retry-receipt","projectId":project,
        "sessionId":session,"answerId":answer,"idempotencyKey":key}),
        )
    }
}
