use super::{CoreClient, checks, client::random_hex, model_settings::dpapi};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{
    fs,
    io::Write,
    path::{Path, PathBuf},
    sync::Mutex,
};
use windows_sys::{
    Wdk::System::SystemInformation::NtQuerySystemInformation,
    Win32::System::SystemInformation::GetTickCount64,
};

const ERROR: &str = "ANSWER_JOURNAL_UNAVAILABLE";

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Confirm {
    pub scope: checks::Scope,
    pub instance: String,
    pub segment: String,
    pub version: u64,
    pub text: String,
    pub snapshot_version: u64,
}

#[derive(Serialize, Deserialize)]
struct Intent {
    session: String,
    instance: String,
    boot: Option<[u8; 16]>,
    body: Value,
}

pub fn tick() -> u64 {
    unsafe { GetTickCount64() }
}

// SystemBootEnvironmentInformation (90) starts with the kernel's boot identifier GUID.
// Failure never authorizes a retry using ticks from another OS startup.
fn boot_id() -> Option<[u8; 16]> {
    let mut data = [0u64; 4];
    let mut size = 0;
    let status = unsafe { NtQuerySystemInformation(90, data.as_mut_ptr().cast(), 32, &mut size) };
    if status < 0 || size < 16 || (data[0] == 0 && data[1] == 0) {
        return None;
    }
    let mut guid = [0u8; 16];
    guid[..8].copy_from_slice(&data[0].to_ne_bytes());
    guid[8..].copy_from_slice(&data[1].to_ne_bytes());
    Some(guid)
}

pub struct Journal {
    file: PathBuf,
    gate: Mutex<()>,
}

impl Journal {
    pub fn new(root: &Path) -> Self {
        Self {
            file: root.join("answer-intent.dpapi"),
            gate: Mutex::new(()),
        }
    }

    fn load(&self) -> Result<Option<Intent>, String> {
        let bytes = match fs::read(&self.file) {
            Ok(bytes) if bytes.len() <= 65536 => bytes,
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => return Ok(None),
            _ => return Err(ERROR.into()),
        };
        let mut plain = dpapi(&bytes, false).ok_or(ERROR)?;
        let result = serde_json::from_slice(&plain)
            .map(Some)
            .map_err(|_| ERROR.to_owned());
        plain.fill(0);
        result
    }

    fn save(&self, intent: &Intent) -> Result<(), String> {
        let mut plain = serde_json::to_vec(intent).map_err(|_| ERROR)?;
        let encrypted = dpapi(&plain, true);
        plain.fill(0);
        let bytes = encrypted.ok_or(ERROR)?;
        let tmp = self
            .file
            .with_extension(format!("{}.tmp", random_hex::<16>()?));
        let write = || -> std::io::Result<()> {
            let mut f = fs::OpenOptions::new()
                .create_new(true)
                .write(true)
                .open(&tmp)?;
            f.write_all(&bytes)?;
            f.sync_all()?;
            drop(f);
            fs::rename(&tmp, &self.file)
        };
        write().map_err(|_| {
            let _ = fs::remove_file(&tmp);
            ERROR.to_owned()
        })
    }

    pub fn pending(&self) -> Result<Value, String> {
        let _lock = self.gate.lock().map_err(|_| ERROR)?;
        Ok(match self.load()? {
            None => Value::Null,
            Some(intent) => json!({"project":intent.body["projectId"], "session":intent.session}),
        })
    }

    pub fn editable<T>(&self, operation: impl FnOnce() -> Result<T, String>) -> Result<T, String> {
        let _lock = self.gate.lock().map_err(|_| ERROR)?;
        if self.file.try_exists().map_err(|_| ERROR)? {
            return Err("ANSWER_LOCKED".into());
        }
        operation()
    }

    pub fn submit(
        &self,
        core: &CoreClient,
        command: Confirm,
        submitted: u64,
        final_time: impl FnOnce() -> Result<Value, String>,
    ) -> Result<Value, String> {
        let _lock = self.gate.lock().map_err(|_| ERROR)?;
        if self.load()?.is_some() {
            return Err("ANSWER_LOCKED".into());
        }
        if command.instance != core.identity().0 {
            return Err("INSTANCE_EXPIRED".into());
        }
        let scope = command.scope;
        let timed = final_time()?;
        let mut body = json!(scope);
        let object = body.as_object_mut().ok_or("INVALID_ARGUMENT")?;
        object.remove("sessionId");
        let question = object
            .remove("visibleQuestionId")
            .ok_or("INVALID_ARGUMENT")?;
        body["questionId"] = question;
        body["questionSnapshotVersion"] = json!(command.snapshot_version);
        body["segmentId"] = json!(command.segment);
        body["inputVersion"] = json!(command.version);
        body["confirmedText"] = json!(command.text);
        body["inputMode"] = json!("TEXT");
        body["idempotencyKey"] = json!(random_hex::<16>()?);
        body["submittedAtTickMs"] = json!(submitted);
        body["deadlineTickMs"] = json!(submitted + 60_000);
        body["answerDurationMs"] = timed["elapsedMs"].clone();
        let intent = Intent {
            session: scope.session_id,
            instance: command.instance,
            boot: boot_id(),
            body,
        };
        let pair = checks::pair(core, &scope.project_id, &intent.session)?;
        if !intent.matches(&pair) {
            return Err("STALE_VERSION".into());
        }
        self.save(&intent)?;
        self.send(core, &intent)
    }

    pub fn reconcile(
        &self,
        core: &CoreClient,
        project: &str,
        session: &str,
        action: Action,
    ) -> Result<Value, String> {
        let _lock = self.gate.lock().map_err(|_| ERROR)?;
        let Some(mut intent) = self.load()? else {
            return Ok(json!({"status":"NONE"}));
        };
        if intent.session != session || intent.body["projectId"] != project {
            return Err("ANSWER_LOCKED".into());
        }
        let receipt = match intent.receipt(core) {
            Ok(receipt) => receipt,
            Err(code) if code == "DRAFT_CLOSED" || code == "FORBIDDEN" => {
                self.clear()?;
                return Err(code);
            }
            Err(code) => return Err(code),
        };
        if receipt["receiptStatus"] == "ACCEPTED" {
            if receipt["currentAttempt"]["state"]
                .as_str()
                .is_none_or(str::is_empty)
                || receipt["currentAttempt"]["attemptId"]
                    .as_str()
                    .is_none_or(str::is_empty)
                || receipt["sessionId"] != session
                || receipt["draftId"] != intent.body["draftId"]
                || receipt["questionId"] != intent.body["questionId"]
            {
                return Err("INVALID_RESPONSE".into());
            }
            if matches!(action, Action::Finish) {
                self.clear()?;
            }
            return Ok(intent.view("ACCEPTED", receipt));
        }
        if receipt["receiptStatus"] != "NOT_FOUND" {
            return Ok(intent.view("PENDING", receipt));
        }
        let pair = checks::pair(core, project, session)?;
        let current = &pair["snapshot"]["session"];
        let visible = &pair["visible"];
        if current["sessionId"] == session
            && current["draftId"] == intent.body["draftId"]
            && current["questionId"] == intent.body["questionId"]
            && current["questionSnapshotVersion"] == intent.body["questionSnapshotVersion"]
            && current["answerId"]
                .as_str()
                .is_some_and(|id| !id.is_empty())
            && visible["visibleQuestionId"] == intent.body["questionId"]
            && visible["presentationId"] == intent.body["presentationId"]
            && visible["input"]["kind"] == "ACCEPTED"
            && visible["phase"] == "REVIEWING"
        {
            // Recheck after the authoritative snapshot: our own POST could have won meanwhile.
            let checked = intent.receipt(core)?;
            if checked["receiptStatus"] != "NOT_FOUND" {
                return Ok(intent.view("PENDING", checked));
            }
            if matches!(action, Action::Finish) {
                self.clear()?;
            }
            return Ok(intent.view("OTHER_ANSWER", json!({"status":current["status"]})));
        }
        // Only a reaped child permits resending a still-unanswered question.
        if core.identity().0 == intent.instance {
            return Ok(intent.view("PENDING", receipt));
        }
        if !intent.matches(&pair) {
            return Ok(intent.view("CONFLICT", receipt));
        }
        if intent.boot.is_none() || intent.boot != boot_id() {
            if matches!(action, Action::DiscardExpired) {
                self.clear()?;
                return Ok(json!({"status":"REJECTED"}));
            }
            return Ok(intent.view("EXPIRED_BOOT", receipt));
        }
        if !matches!(action, Action::Continue) {
            return Ok(intent.view("CONTINUE", receipt));
        }
        intent.instance = core.identity().0.to_owned();
        self.save(&intent)?;
        self.send(core, &intent)
    }

    fn clear(&self) -> Result<(), String> {
        fs::remove_file(&self.file).map_err(|_| ERROR.into())
    }

    fn send(&self, core: &CoreClient, intent: &Intent) -> Result<Value, String> {
        let response = core.material_request(
            &["sessions", &intent.session, "answers"],
            &[],
            Some(intent.body.clone()),
        );
        match response {
            Ok(data)
                if data["receiptStatus"] == "ACCEPTED"
                    && data["sessionId"] == intent.session
                    && data["draftId"] == intent.body["draftId"]
                    && data["questionId"] == intent.body["questionId"] =>
            {
                // POST only acknowledges acceptance. READ supplies the current attempt.
                Ok(intent.view("PENDING", data))
            }
            Err(code) if code == "DRAFT_CLOSED" || code == "FORBIDDEN" => {
                self.clear()?;
                Err(code)
            }
            Err(code) if code == "ANSWER_EXISTS" => Ok(intent.view("PENDING", Value::Null)),
            Err(code)
                if matches!(
                    code.as_str(),
                    "STALE_VERSION" | "INVALID_ARGUMENT" | "CONTENT_CONFLICT"
                ) =>
            {
                let receipt = intent.receipt(core)?;
                let pair = checks::pair(core, intent.project()?, &intent.session)?;
                if receipt["receiptStatus"] == "NOT_FOUND" && intent.same_editor(&pair) {
                    self.clear()?;
                    return Ok(json!({"status":"REJECTED"}));
                }
                Ok(intent.view("PENDING", receipt))
            }
            _ => Ok(intent.view("PENDING", Value::Null)),
        }
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum Action {
    Read,
    Continue,
    DiscardExpired,
    Finish,
}

impl Intent {
    fn project(&self) -> Result<&str, String> {
        self.body["projectId"].as_str().ok_or_else(|| ERROR.into())
    }

    fn same_editor(&self, pair: &Value) -> bool {
        let v = &pair["visible"];
        v["sessionId"] == self.session
            && v["draftId"] == self.body["draftId"]
            && v["visibleQuestionId"] == self.body["questionId"]
            && v["presentationId"] == self.body["presentationId"]
            && v["phase"] == "ANSWERING"
            && v["input"]["kind"] == "TEXT"
            && v["input"]["segmentId"] == self.body["segmentId"]
            && v["allowedActions"]
                .as_array()
                .is_some_and(|entries| entries.iter().any(|item| item == "SUBMIT"))
    }

    fn matches(&self, pair: &Value) -> bool {
        let v = &pair["visible"];
        self.same_editor(pair)
            && v["visibleSnapshotVersion"] == self.body["questionSnapshotVersion"]
            && v["contentVersion"] == self.body["expectedContentVersion"]
            && v["input"]["inputVersion"] == self.body["inputVersion"]
            && v["input"]["text"] == self.body["confirmedText"]
            && pair["snapshot"]["session"]["presentation"]["elapsedMs"]
                == self.body["answerDurationMs"]
    }

    fn receipt(&self, core: &CoreClient) -> Result<Value, String> {
        let key = self.body["idempotencyKey"].as_str().ok_or(ERROR)?;
        core.material_request(
            &["sessions", &self.session, "answer-receipts", key],
            &[("projectId", self.project()?)],
            None,
        )
    }

    fn view(&self, status: &str, receipt: Value) -> Value {
        json!({"status":status, "receipt":receipt, "questionId":self.body["questionId"],
            "presentationId":self.body["presentationId"], "text":self.body["confirmedText"],
            "duration":self.body["answerDurationMs"]})
    }
}
