#[tauri::command]
pub fn host_version() -> &'static str {
    env!("CARGO_PKG_VERSION")
}

#[tauri::command]
pub fn workspace_state(
    state: tauri::State<'_, crate::core::Workspace>,
) -> crate::core::WorkspaceState {
    state.state()
}

#[tauri::command]
pub fn retry_core(state: tauri::State<'_, crate::core::Workspace>) {
    state.retry();
}

type Workspace = crate::core::Workspace;
use crate::core::{materials, project_outputs};
use serde_json::{Value, json};

async fn run_material<T: Send + 'static>(
    work: impl FnOnce() -> Result<T, String> + Send + 'static,
) -> Result<T, String> {
    tauri::async_runtime::spawn_blocking(work)
        .await
        .map_err(|_| "CORE_NOT_READY")?
}

#[tauri::command]
pub async fn create_project(
    state: tauri::State<'_, Workspace>,
    name: String,
    idempotency_key: String,
    output_token: Option<String>,
) -> Result<Value, String> {
    let core = state.client()?;
    let workspace=state.directory().to_owned();
    let selection=state.output_selection.clone();
    run_material(move || {
        if let Some(token)=output_token {
            let mut guard=selection.lock().map_err(|_| "PROJECT_OUTPUT_UNAVAILABLE")?;
            let selected=guard.as_mut().filter(|choice|choice.token==token).ok_or("PROJECT_FOLDER_SELECTION_EXPIRED")?;
            let previous=selected.created.as_ref().filter(|(key,_)|key==&idempotency_key).map(|(_,project)|project.as_str());
            project_outputs::prepare(&selected.path,previous)?;
            let data=materials::create(&core,name,idempotency_key.clone())?;
            let project=data["projectId"].as_str().ok_or("INVALID_RESPONSE")?;
            selected.created=Some((idempotency_key,project.to_owned()));
            project_outputs::bind(&workspace,project,&selected.path).map_err(|_|"PROJECT_OUTPUT_BIND_PENDING")?;
            *guard=None;
            Ok(data)
        } else {
            materials::create(&core,name,idempotency_key)
        }
    }).await
}

#[tauri::command]
pub async fn pick_project_folder(window: tauri::WebviewWindow, state: tauri::State<'_, Workspace>) -> Result<Option<Value>,String> {
    let owner=window.hwnd().map_err(|_| "FOLDER_PICKER_UNAVAILABLE")?.0 as isize;
    let selection=state.output_selection.clone();
    run_material(move || {
        let Some(picked)=project_outputs::pick(owner)? else { return Ok(None) };
        let data=json!({"token":picked.token,"path":picked.path});
        *selection.lock().map_err(|_| "PROJECT_OUTPUT_UNAVAILABLE")?=Some(picked);
        Ok(Some(data))
    }).await
}

#[tauri::command]
pub async fn project_output_folder(state: tauri::State<'_, Workspace>, project_id: String, open: bool) -> Result<Option<String>,String> {
    let workspace=state.directory().to_owned();
    run_material(move || project_outputs::view(&workspace,&project_id,open)).await
}

#[tauri::command]
pub async fn project_materials(
    state: tauri::State<'_, Workspace>,
    project_id: String,
) -> Result<Value, String> {
    let core = state.client()?;
    run_material(move || materials::view(&core, &project_id)).await
}

#[tauri::command]
pub async fn pick_material(
    window: tauri::WebviewWindow,
    state: tauri::State<'_, Workspace>,
    project_id: String,
) -> Result<Option<serde_json::Value>, String> {
    let core = state.client()?;
    let workspace = state.directory().to_owned();
    let owner = window.hwnd().map_err(|_| "FILE_PICKER_UNAVAILABLE")?.0 as isize;
    let pending = state.pending_imports();
    run_material(move || {
        let mut pending = pending.try_lock().map_err(|_| "IMPORT_IN_PROGRESS")?;
        materials::pick_and_import(&core, &workspace, owner, &project_id, &mut pending)
    })
    .await
}

#[tauri::command]
pub async fn read_import_task(
    state: tauri::State<'_, Workspace>,
    project_id: String,
    task_id: String,
) -> Result<Value, String> {
    let core = state.client()?;
    run_material(move || materials::task(&core, &project_id, &task_id)).await
}

#[tauri::command]
pub async fn cancel_material_import(
    state: tauri::State<'_, Workspace>, project_id: String, revision_id: String,
) -> Result<Value, String> {
    let core = state.client()?;
    run_material(move || core.material_request(
        &["projects", &project_id, "materials", &revision_id, "cancel"], &[], Some(json!({}))
    )).await
}

#[tauri::command]
pub async fn read_file_detail(state: tauri::State<'_, Workspace>, project_id: String, revision_id: String) -> Result<Value,String> {
    let core=state.client()?;
    run_material(move || materials::file_detail(&core,&project_id,&revision_id)).await
}

#[tauri::command]
pub async fn read_markdown_images(state: tauri::State<'_, Workspace>, project_id: String, revision_id: String, image: Option<String>) -> Result<Value,String> {
    let core=state.client()?;
    run_material(move || materials::markdown_images(&core,&project_id,&revision_id,image.as_deref())).await
}

#[tauri::command]
pub async fn read_file_parsed(state: tauri::State<'_, Workspace>, project_id: String, revision_id: String, page: Option<String>) -> Result<Value,String> {
    let core=state.client()?;
    run_material(move || materials::parsed(&core,&project_id,&revision_id,page.as_deref())).await
}

#[tauri::command]
pub async fn read_file_markdown_source(state: tauri::State<'_, Workspace>, project_id: String, revision_id: String, offset: u32) -> Result<Value,String> {
    let core=state.client()?;
    run_material(move || materials::markdown_source(&core,&project_id,&revision_id,offset)).await
}

#[tauri::command]
pub async fn open_file_source(state: tauri::State<'_, Workspace>, project_id: String, revision_id: String) -> Result<(),String> {
    let core=state.client()?;
    let workspace=state.directory().to_owned();
    run_material(move || materials::open_document(&core,&workspace,&project_id,&revision_id)).await
}

#[tauri::command]
pub async fn render_material_pdf_page(state: tauri::State<'_, Workspace>, project_id: String, revision_id: String, page: u32) -> Result<tauri::ipc::Response, String> {
    let core = state.client()?;
    let workspace = state.directory().to_owned();
    run_material(move || materials::render_pdf_page(&core, &workspace, &project_id, &revision_id, page))
        .await.map(tauri::ipc::Response::new)
}

#[tauri::command]
pub async fn select_material_scope(
    state: tauri::State<'_, Workspace>,
    project_id: String,
    expected_scope_version: u64,
    material_revision_ids: Vec<String>,
    graph_edit: Option<Value>,
    idempotency_key: String,
) -> Result<Value, String> {
    let core = state.client()?;
    run_material(move || {
        materials::select(
            &core,
            &project_id,
            expected_scope_version,
            material_revision_ids,
            graph_edit,
            idempotency_key,
        )
    })
    .await
}

#[tauri::command]
pub async fn read_material_original(
    state: tauri::State<'_, Workspace>,
    project_id: String,
    revision_id: String,
    scope_version: u64,
    fragment_id: Option<String>,
    page: Option<String>,
) -> Result<Value, String> {
    let core = state.client()?;
    run_material(move || {
        materials::original(
            &core,
            &project_id,
            &revision_id,
            scope_version,
            fragment_id.as_deref(),
            page.as_deref(),
        )
    })
    .await
}

#[tauri::command]
pub async fn search_materials(
    state: tauri::State<'_, Workspace>,
    project_id: String,
    scope_version: u64,
    query: String,
    mode: String,
) -> Result<Value, String> {
    let core = state.client()?;
    run_material(move || materials::search(&core, &project_id, scope_version, query, mode)).await
}

use crate::core::model_settings::{Confirmation, Operation, Save};

#[tauri::command]
pub async fn live_practice(
    state: tauri::State<'_, Workspace>,
    practice: crate::core::model_settings::Practice,
) -> Result<Value, String> {
    let send = state.model_settings_sender();
    run_material(move || send(Operation::Practice(practice))).await
}

#[tauri::command]
pub async fn read_model_settings(state: tauri::State<'_, Workspace>) -> Result<Value, String> {
    let send = state.model_settings_sender();
    run_material(move || send(Operation::Read)).await
}

#[tauri::command]
pub async fn manage_model_profiles(
    state: tauri::State<'_, Workspace>,
    action: String,
    profile_id: Option<String>,
    profile_revision: Option<u64>,
    config_version: Option<u64>,
) -> Result<Value, String> {
    let operation = match (action.as_str(), profile_id, profile_revision, config_version) {
        ("list", None, None, None) => Operation::Profiles,
        ("read", Some(id), None, None) => Operation::Profile(id),
        ("activate", Some(profile_id), Some(profile_revision), Some(config_version)) =>
            Operation::Activate { profile_id, profile_revision, config_version },
        _ => return Err("INVALID_SETTINGS_REQUEST".into()),
    };
    let send = state.model_settings_sender();
    run_material(move || send(operation)).await
}

#[tauri::command]
pub async fn save_model_settings(
    state: tauri::State<'_, Workspace>,
    change: Save,
) -> Result<Value, String> {
    let send = state.model_settings_sender();
    run_material(move || send(Operation::Save(change))).await
}

#[tauri::command]
pub async fn enable_model_probe(
    state: tauri::State<'_, Workspace>,
    config_version: u64,
    enabled: bool,
) -> Result<Value, String> {
    let send = state.model_settings_sender();
    run_material(move || {
        send(Operation::Enable {
            config_version,
            enabled,
        })
    })
    .await
}

#[tauri::command]
pub async fn test_model_connection(
    state: tauri::State<'_, Workspace>,
    config_version: u64,
    request_id: String,
    confirmation: Confirmation,
) -> Result<Value, String> {
    let send = state.model_settings_sender();
    run_material(move || {
        send(Operation::Probe {
            config_version,
            request_id,
            confirmation,
        })
    })
    .await
}

#[tauri::command]
pub async fn read_model_probe_receipt(
    state: tauri::State<'_, Workspace>,
    config_version: u64,
    request_id: String,
) -> Result<Value, String> {
    let send = state.model_settings_sender();
    run_material(move || {
        send(Operation::Receipt {
            config_version,
            request_id,
        })
    })
    .await
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::{Value, json};

    #[test]
    fn version_matches_the_desktop_package() {
        let config: Value = serde_json::from_str(include_str!("../tauri.conf.json")).unwrap();
        assert_eq!(config["version"], host_version());
    }

    #[test]
    fn only_main_can_request_a_version() {
        let grant: Value =
            serde_json::from_str(include_str!("../capabilities/self-check.json")).unwrap();
        assert_eq!(grant["windows"], json!(["main"]));
        assert_eq!(
            grant["permissions"],
            json!([
                "allow-host-version",
                "allow-workspace-state",
                "allow-retry-core",
                "allow-create-project",
                "allow-pick-project-folder",
                "allow-project-output-folder",
                "allow-project-materials",
                "allow-pick-material",
                "allow-read-import-task",
                "allow-select-material-scope",
                "allow-read-material-original",
                "allow-read-file-detail", "allow-read-markdown-images", "allow-cancel-material-import",
                "allow-read-file-parsed",
                "allow-read-file-markdown-source",
                "allow-open-file-source",
                "allow-render-material-pdf-page",
        "allow-search-materials",
                "allow-start-check",
                "allow-read-check",
                "allow-present-check",
                "allow-edit-check",
                "allow-check-hint",
                "allow-follow-check",
                "allow-check-items",
                "allow-check-clock",
                "allow-retry-evaluation",
                "allow-progress-check",
                "allow-review-check",
                "allow-retry-receipt",
                "allow-list-session-history",
                "allow-read-session-savepoint",
                "allow-update-session-summary",
                "allow-close-session-draft",
                "allow-restore-session-draft",
                "allow-continue-session",
                "allow-read-session-operation-receipt",
                "allow-submit-answer",
                "allow-answer-receipt",
                "allow-pending-answer",
                "allow-pause-check-clock",
                "allow-live-practice",
                "allow-read-model-settings",
                "allow-manage-model-profiles",
                "allow-save-model-settings",
                "allow-enable-model-probe",
                "allow-test-model-connection",
                "allow-read-model-probe-receipt"
            ])
        );
        assert!(grant.get("remote").is_none());
    }
}

use crate::core::{answers, checks};

#[tauri::command]
pub async fn pending_answer(state: tauri::State<'_, Workspace>) -> Result<Value, String> {
    let journal = state.answers.clone();
    run_material(move || journal.pending()).await
}

#[tauri::command]
pub async fn submit_answer(
    state: tauri::State<'_, Workspace>,
    command: answers::Confirm,
) -> Result<Value, String> {
    let submitted = answers::tick();
    let core = state.client()?;
    let journal = state.answers.clone();
    let clock = checks::clock(
        &state,
        command.instance.clone(),
        command.scope.clone(),
        command.segment.clone(),
    );
    run_material(move || journal.submit(&core, command, submitted, clock)).await
}

#[tauri::command]
pub async fn answer_receipt(
    state: tauri::State<'_, Workspace>,
    project: String,
    session: String,
    action: answers::Action,
) -> Result<Value, String> {
    let core = state.client()?;
    let journal = state.answers.clone();
    run_material(move || journal.reconcile(&core, &project, &session, action)).await
}

#[tauri::command]
pub async fn start_check(
    state: tauri::State<'_, Workspace>,
    project: String,
    scope_ref: String,
    key: String,
    retest_finding: Option<String>,
) -> Result<Value, String> {
    let core = state.client()?;
    run_material(move || checks::start(&core, &project, &scope_ref, &key, retest_finding.as_deref())).await
}

#[tauri::command]
pub async fn read_check(
    state: tauri::State<'_, Workspace>,
    project: String,
    session: String,
) -> Result<Value, String> {
    let core = state.client()?;
    run_material(move || checks::pair(&core, &project, &session)).await
}

#[tauri::command]
pub async fn present_check(
    state: tauri::State<'_, Workspace>,
    instance: String,
    scope: checks::Scope,
    key: String,
    segment: String,
) -> Result<Value, String> {
    let core = state.client()?;
    let (tick, observed) = state.presentation_tick(&instance, &key);
    let prime = state.check_prime_sender();
    run_material(move || {
        let result = checks::present(&core, &instance, scope.clone(), &key, tick)?;
        prime(instance, checks::clock_scope(scope, segment), observed);
        Ok(result)
    })
    .await
}

#[tauri::command]
pub async fn edit_check(
    state: tauri::State<'_, Workspace>,
    instance: String,
    scope: checks::Scope,
    key: String,
    segment: String,
    version: u64,
    text: String,
) -> Result<Value, String> {
    let core = state.client()?;
    let journal = state.answers.clone();
    run_material(move || {
        journal.editable(|| checks::edit(&core, &instance, scope, &key, &segment, version, &text))
    })
    .await
}

#[tauri::command]
pub async fn check_hint(
    workspace: tauri::State<'_, Workspace>,
    instance: String,
    scope: checks::Scope,
    key: String,
    hint_id: Option<String>,
    state: String,
) -> Result<Value, String> {
    let core = workspace.client()?;
    let journal = workspace.answers.clone();
    run_material(move || {
        journal.editable(|| checks::hint(&core, &instance, scope, &key, hint_id, &state))
    })
    .await
}

#[tauri::command]
pub async fn follow_check(
    state: tauri::State<'_, Workspace>,
    instance: String,
    project: String,
    session: String,
    events: tauri::ipc::Channel<Value>,
) -> Result<(), String> {
    let core = state.client()?;
    let cancelled = state.begin_check_stream();
    run_material(move || {
        checks::follow(
            &core,
            &instance,
            &project,
            &session,
            |event| events.send(event).is_ok(),
            cancelled,
        )
    })
    .await
}

#[tauri::command]
pub async fn check_items(
    state: tauri::State<'_, Workspace>,
    project: String,
    session: String,
    instance: String,
) -> Result<Value, String> {
    run_material(checks::checklist(&state, project, session, instance)).await
}

#[tauri::command]
pub async fn check_clock(
    state: tauri::State<'_, Workspace>,
    instance: String,
    scope: checks::Scope,
    segment: String,
) -> Result<Value, String> {
    let journal = state.answers.clone();
    let clock = checks::clock(&state, instance, scope, segment);
    run_material(move || journal.editable(clock)).await
}

#[tauri::command]
#[allow(clippy::too_many_arguments)]
pub async fn retry_evaluation(
    state: tauri::State<'_, Workspace>,
    instance: String,
    project: String,
    session: String,
    draft: String,
    content_version: u64,
    answer: String,
    previous_attempt: String,
    key: String,
) -> Result<Value, String> {
    run_material(checks::retry_evaluation(
        &state,
        instance,
        project,
        session,
        draft,
        content_version,
        answer,
        previous_attempt,
        key,
    ))
    .await
}

#[tauri::command]
#[allow(clippy::too_many_arguments)]
pub async fn review_check(
    state: tauri::State<'_, Workspace>,
    instance: String,
    project: String,
    session: String,
    draft: String,
    content_version: u64,
    prior: String,
    reason: String,
    answer: String,
    key: String,
) -> Result<Value, String> {
    run_material(checks::review(
        &state,
        instance,
        project,
        session,
        draft,
        content_version,
        prior,
        reason,
        answer,
        key,
    ))
    .await
}

#[tauri::command]
#[allow(clippy::too_many_arguments)]
pub async fn progress_check(
    state: tauri::State<'_, Workspace>,
    instance: String,
    project: String,
    session: String,
    draft: String,
    content_version: u64,
    question: String,
    answer: String,
    key: String,
) -> Result<Value, String> {
    run_material(checks::progress(
        &state,
        instance,
        project,
        session,
        draft,
        content_version,
        question,
        answer,
        key,
    ))
    .await
}

#[tauri::command]
pub async fn retry_receipt(
    state: tauri::State<'_, Workspace>,
    instance: String,
    project: String,
    session: String,
    answer: String,
    key: String,
) -> Result<Value, String> {
    run_material(checks::retry_receipt(
        &state, instance, project, session, answer, key,
    ))
    .await
}

#[tauri::command]
pub async fn list_session_history(
    state: tauri::State<'_, Workspace>,
    project_id: String,
    cursor: Option<String>,
) -> Result<Value, String> {
    let core = state.client()?;
    run_material(move || {
        let mut params = Vec::new();
        if let Some(cursor) = cursor.as_deref() {
            params.push(("cursor", cursor));
        }
        core.material_request(&["projects", &project_id, "history"], &params, None)
    })
    .await
}

#[tauri::command]
pub async fn read_session_savepoint(
    state: tauri::State<'_, Workspace>,
    project_id: String,
    session: String,
    savepoint: String,
) -> Result<Value, String> {
    let core = state.client()?;
    let _ = project_id;
    run_material(move || {
        core.material_request(
            &["sessions", &session, "savepoints", &savepoint],
            &[("projectId", &project_id)],
            None,
        )
    })
    .await
}

#[tauri::command]
pub async fn update_session_summary(
    state: tauri::State<'_, Workspace>,
    session: String,
    body: Value,
) -> Result<Value, String> {
    let core = state.client()?;
    run_material(move || {
        core.material_request(&["sessions", &session, "summary-actions"], &[], Some(body))
    })
    .await
}

#[tauri::command]
pub async fn close_session_draft(
    state: tauri::State<'_, Workspace>,
    session: String,
    body: Value,
) -> Result<Value, String> {
    let core = state.client()?;
    run_material(move || core.material_request(&["sessions", &session, "close"], &[], Some(body)))
        .await
}

#[tauri::command]
pub async fn restore_session_draft(
    state: tauri::State<'_, Workspace>,
    session: String,
    body: Value,
) -> Result<Value, String> {
    let core = state.client()?;
    run_material(move || core.material_request(&["sessions", &session, "restore"], &[], Some(body)))
        .await
}

#[tauri::command]
pub async fn continue_session(
    state: tauri::State<'_, Workspace>,
    session: String,
    body: Value,
) -> Result<Value, String> {
    let core = state.client()?;
    run_material(move || {
        core.material_request(&["sessions", &session, "continuations"], &[], Some(body))
    })
    .await
}

#[tauri::command]
pub async fn read_session_operation_receipt(
    state: tauri::State<'_, Workspace>,
    session: String,
    project_id: String,
    operation: String,
    draft_id: String,
    idempotency_key: Option<String>,
    source_checkpoint_version: Option<u64>,
) -> Result<Value, String> {
    let core = state.client()?;
    run_material(move || {
        let project = project_id;
        let op = operation;
        let draft = draft_id;
        let key = idempotency_key;
        let checkpoint = source_checkpoint_version.map(|value| value.to_string());
        let mut params = vec![
            ("projectId", project.as_str()),
            ("operation", op.as_str()),
            ("draftId", draft.as_str()),
        ];
        if let Some(value) = key.as_deref() {
            params.push(("idempotencyKey", value));
        }
        if let Some(value) = checkpoint.as_deref() {
            params.push(("sourceCheckpointVersion", value));
        }
        core.material_request(&["sessions", &session, "operation-receipts"], &params, None)
    })
    .await
}

#[tauri::command]
pub fn pause_check_clock(state: tauri::State<'_, Workspace>) {
    state.pause_check();
}
