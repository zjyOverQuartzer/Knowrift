use super::{client::random_hex, windows::Child};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{
    fs::{self, OpenOptions},
    io::{Read, Write},
    path::{Path, PathBuf},
    ptr::{null, null_mut},
    time::{Duration, Instant},
};
use windows_sys::Win32::{
    Foundation::LocalFree,
    Security::Cryptography::{
        CRYPT_INTEGER_BLOB, CRYPTPROTECT_UI_FORBIDDEN, CryptProtectData, CryptUnprotectData,
    },
};

type Result<T> = std::result::Result<T, &'static str>;

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Save {
    config_version: u64,
    profile_id: Option<String>,
    profile_revision: Option<u64>,
    name: Option<String>,
    provider: String,
    endpoint: String,
    model: String,
    key_action: String,
    api_key: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Confirmation {
    endpoint: String,
    credential: bool,
    zero_cost_confirmed: bool,
    zero_cost_budget: u64,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Practice {
    index: i32,
    project_id: String,
    scope_ref: String,
    action: String,
    config_version: u64,
    digest: String,
    answer: String,
    confirmed: bool,
}

pub enum Operation {
    Practice(Practice),
    Read,
    Profiles,
    Profile(String),
    Activate { profile_id: String, profile_revision: u64, config_version: u64 },
    Save(Save),
    Enable {
        config_version: u64,
        enabled: bool,
    },
    Probe {
        config_version: u64,
        request_id: String,
        confirmation: Confirmation,
    },
    Receipt {
        config_version: u64,
        request_id: String,
    },
}

pub fn execute(child: &mut Child, instance: &str, root: &Path, op: Operation) -> Result<Value> {
    let dir = root.join("credentials").join("dialogue");
    match op {
        Operation::Practice(p) => {
            let mut command = json!({"op":"practice","index":p.index,"action":p.action,"projectId":p.project_id,
                "scopeRef":p.scope_ref,"configVersion":p.config_version,"answer":p.answer,
                "confirmed":p.confirmed,"digest":p.digest,"requestId":random_hex::<16>()?});
            if !matches!(p.action.as_str(), "preview" | "history" | "review" | "draft" | "edit" | "rollback-review" | "save-review" | "insights"
                | "interview-list" | "interview-read" | "interview-save" | "interview-end" | "budget-read" | "budget-save"
                | "preparation-list" | "preparation-pause") {
                if !p.confirmed || !matches!(p.action.as_str(), "question" | "evaluate" | "follow" | "correct" | "summary"
                    | "reassess" | "retest-question" | "retest-answer" | "interview-start" | "interview-answer" | "preparation-start") {
                    return Err("INVALID_SETTINGS_REQUEST");
                }
                let config = request(child, instance, json!({"op":"read"}))?;
                if config["diagnostic"].is_object() { return Ok(config); }
                if config["configVersion"] != p.config_version
                    || config["provider"].as_str().map(|value| !value.eq_ignore_ascii_case("DeepSeek")).unwrap_or(true)
                    || config["endpoint"] != "https://api.deepseek.com"
                    || config["model"] != "deepseek-flash"
                {
                    return Err("STALE_CONFIG");
                }
                let reference = config["credentialRef"].as_str().ok_or("INVALID_CREDENTIAL")?;
                command["credential"] = Value::String(load_credential(&dir, reference)?);
            }
            request(child, instance, command)
        }
        Operation::Read => read_view(child, instance, &dir, json!({"op":"read"})),
        Operation::Profiles => read_view(child, instance, &dir, json!({"op":"list"})),
        Operation::Profile(id) => read_view(child, instance, &dir, json!({"op":"profile","profileId":id})),
        Operation::Activate { profile_id, profile_revision, config_version } => {
            let target = request(child, instance, json!({"op":"profile","profileId":profile_id}))?;
            if target["diagnostic"].is_object() { return Ok(target); }
            if target["practiceSupported"] != true { return Err("PRACTICE_PROFILE_UNAVAILABLE"); }
            if target["profileRevision"] != profile_revision { return Err("STALE_CONFIG"); }
            let reference = target["credentialRef"].as_str().filter(|s| !s.is_empty()).ok_or("CREDENTIAL_UNAVAILABLE")?;
            let mut credential = load_credential(&dir, reference)?;
            clear_string(&mut credential);
            read_view(child,instance,&dir,json!({"op":"activate","profileId":profile_id,
                "profileRevision":profile_revision,"configVersion":config_version}))
        }
        Operation::Enable {
            config_version,
            enabled,
        } => read_view(
            child,
            instance,
            &dir,
            json!({"op":"enable","configVersion":config_version,"enabled":enabled}),
        ),
        Operation::Save(mut change) => {
            let mut key = change.api_key.take().unwrap_or_default();
            let prepared = match change.key_action.as_str() {
                "keep" | "remove" if key.is_empty() => Ok(String::new()),
                "replace" if valid_key(&key) => prepare(&dir, key.as_bytes(), encrypt),
                _ => Err("INVALID_CREDENTIAL"),
            };
            clear_string(&mut key);
            let reference = prepared?;
            let mut command = json!({
                "op":"save","configVersion":change.config_version,"provider":change.provider.trim(),
                "endpoint":change.endpoint.trim(),"model":change.model.trim(),"keyAction":change.key_action,
                "credentialRef":reference
            });
            if let Some(profile_id) = change.profile_id {
                command["profileId"] = json!(profile_id);
                command["profileRevision"] = json!(change.profile_revision);
                command["name"] = json!(change.name);
            }
            // Failed/ambiguous updates leave cleanup to the next authoritative read.
            read_view(child,instance,&dir,command)
        }
        Operation::Receipt {
            config_version,
            request_id,
        } => {
            if !valid_ref(&request_id) {
                return Err("INVALID_SETTINGS_REQUEST");
            }
            request(
                child,
                instance,
                json!({"op":"receipt","configVersion":config_version,"requestId":request_id}),
            )
        }
        Operation::Probe {
            config_version,
            request_id,
            confirmation,
        } => {
            if !valid_ref(&request_id) {
                return Err("INVALID_SETTINGS_REQUEST");
            }
            let reservation = request(
                child,
                instance,
                json!({
                    "op":"reserve","configVersion":config_version,"requestId":request_id,
                    "zeroCostBudget":confirmation.zero_cost_budget,"zeroCostConfirmed":confirmation.zero_cost_confirmed,
                    "confirmedEndpoint":confirmation.endpoint,"confirmedCredential":confirmation.credential
                }),
            )?;
            if reservation["state"] != "RESERVED" {
                return Ok(reservation);
            }
            let version = reservation["credentialVersion"]
                .as_u64()
                .ok_or("MODEL_PIPE_FAILED")?;
            if reservation["configVersion"].as_u64() != Some(config_version) {
                return Err("MODEL_PIPE_FAILED");
            }
            let reference = reservation["credentialRef"]
                .as_str()
                .ok_or("MODEL_PIPE_FAILED")?;
            let mut command = json!({"op":"send","configVersion":config_version,
                "credentialVersion":version,"requestId":request_id});
            if !reference.is_empty() {
                match load_credential(&dir, reference) {
                    Ok(key) => command["credential"] = Value::String(key),
                    Err(code) => {
                        command["op"] = json!("abandon");
                        let _ = request(child, instance, command);
                        return Err(code);
                    }
                }
            }
            request(child, instance, command)
        }
    }
}

fn read_view(child: &mut Child, instance: &str, dir: &Path, command: Value) -> Result<Value> {
    let mut result = request(child, instance, command)?;
    if result["diagnostic"].is_object() { return Ok(result); }
    let data = result.as_object_mut().ok_or("MODEL_PIPE_FAILED")?;
    let retained = data.remove("retainedCredentials").ok_or("MODEL_PIPE_FAILED")?;
    let retained = retained.as_array().ok_or("MODEL_PIPE_FAILED")?;
    if let Some(profiles) = data.get_mut("profiles") {
        for profile in profiles.as_array_mut().ok_or("MODEL_PIPE_FAILED")? {
            redact_profile(profile.as_object_mut().ok_or("MODEL_PIPE_FAILED")?, dir)?;
        }
    } else {
        redact_profile(data,dir)?;
    }
    let cleanup_pending = match fs::read_dir(dir) {
        Ok(entries) => entries
            .filter_map(std::result::Result::ok)
            .fold(false, |pending, entry| {
                let name = entry.file_name();
                let Some(id) = name.to_str().and_then(|name| name.strip_suffix(".dpapi")) else {
                    return pending;
                };
                (valid_ref(id) && !retained.iter().any(|value| value.as_str() == Some(id))
                    && fs::remove_file(entry.path()).is_err())
                    || pending
            }),
        Err(error) => error.kind() != std::io::ErrorKind::NotFound,
    };
    if cleanup_pending {
        data.insert("cleanupPending".into(), Value::Bool(true));
    }
    Ok(result)
}

fn redact_profile(data: &mut serde_json::Map<String, Value>, dir: &Path) -> Result<()> {
    let reference = data.remove("credentialRef").ok_or("MODEL_PIPE_FAILED")?;
    let reference = reference.as_str().ok_or("MODEL_PIPE_FAILED")?;
    data.remove("credentialVersion");
    data.insert("keyConfigured".into(), Value::Bool(!reference.is_empty()));
    if !reference.is_empty()
        && (!valid_ref(reference) || !dir.join(format!("{reference}.dpapi")).is_file())
    {
        data.insert("credentialProblem".into(), json!("CREDENTIAL_UNAVAILABLE"));
    }
    Ok(())
}

fn request(child: &mut Child, instance: &str, command: Value) -> Result<Value> {
    let reply = pipe_request(child, instance, "model.settings", command)
        .map_err(|_| "MODEL_PIPE_FAILED")?;
    match reply["code"].as_str() {
        Some(_) if reply["diagnostic"].is_object() => Ok(reply),
        None => Ok(reply),
        Some("INVALID_MODEL_CONFIG") => Err("INVALID_MODEL_CONFIG"),
        Some("INVALID_SETTINGS_REQUEST") => Err("INVALID_SETTINGS_REQUEST"),
        Some("STALE_CONFIG") => Err("STALE_CONFIG"),
        Some("BUDGET_EXHAUSTED") => Err("BUDGET_EXHAUSTED"),
        Some("INVALID_BUDGET_LIMIT") => Err("INVALID_BUDGET_LIMIT"),
        Some("PREPARATION_SCOPE_CHANGED") => Err("PREPARATION_SCOPE_CHANGED"),
        Some("PREPARATION_ALREADY_RUNNING") => Err("PREPARATION_ALREADY_RUNNING"),
        Some("INTERVIEW_NO_SOURCE") => Err("INTERVIEW_NO_SOURCE"),
        Some("PRACTICE_FAILED") => Err("PRACTICE_FAILED"),
        Some("MODEL_AUTH_REJECTED") => Err("MODEL_AUTH_REJECTED"),
        Some("MODEL_BALANCE_INSUFFICIENT") => Err("MODEL_BALANCE_INSUFFICIENT"),
        Some("MODEL_REQUEST_REJECTED") => Err("MODEL_REQUEST_REJECTED"),
        Some("MODEL_RATE_LIMITED") => Err("MODEL_RATE_LIMITED"),
        Some("MODEL_TIMEOUT") => Err("MODEL_TIMEOUT"),
        Some("MODEL_CONNECTION_FAILED") => Err("MODEL_CONNECTION_FAILED"),
        Some("MODEL_RESPONSE_INVALID") => Err("MODEL_RESPONSE_INVALID"),
        Some("CREDENTIAL_ACTION_REQUIRED") => Err("CREDENTIAL_ACTION_REQUIRED"),
        Some("PROBE_RECEIPT_NOT_FOUND") => Err("PROBE_RECEIPT_NOT_FOUND"),
        Some("OUTBOUND_DISABLED") => Err("OUTBOUND_DISABLED"),
        Some("COST_ADMISSION_REQUIRED") => Err("COST_ADMISSION_REQUIRED"),
        Some("PROBE_ALREADY_PENDING") => Err("PROBE_ALREADY_PENDING"),
        Some("DISPATCH_NOT_CURRENT") => Err("DISPATCH_NOT_CURRENT"),
        Some(_) => Err("MODEL_SETTINGS_UNAVAILABLE"),
    }
}

pub(super) fn pipe_request(
    child: &mut Child,
    instance: &str,
    kind: &str,
    command: Value,
) -> Result<Value> {
    let id = random_hex::<16>()?;
    let mut frame = json!({"type":kind,"coreInstanceId":instance,"request":id});
    frame["payload"] = command;
    let paid = frame["payload"]["op"] == "practice" && frame["payload"]["confirmed"] == true;
    let encoded = serde_json::to_vec(&frame);
    if let Value::String(secret) = &mut frame["payload"]["credential"] {
        clear_string(secret);
    }
    let mut encoded = encoded.map_err(|_| "MODEL_PIPE_FAILED")?;
    encoded.push(b'\n');
    let result = if encoded.len() <= 4096 {
        child
            .input
            .as_mut()
            .ok_or("MODEL_PIPE_FAILED")
            .and_then(|pipe| pipe.write_all(&encoded).map_err(|_| "MODEL_PIPE_FAILED"))
    } else {
        Err("INVALID_SETTINGS_REQUEST")
    };
    encoded.fill(0);
    result?;

    let deadline = Instant::now() + Duration::from_secs(if paid { 135 } else { 4 });
    let max_reply = if frame["payload"]["op"] == "practice" { 65536 } else { 8192 };
    let mut bytes = Vec::new();
    while Instant::now() < deadline {
        let available = child.available().map_err(|_| "MODEL_PIPE_FAILED")?;
        for _ in 0..available.min(8193) {
            let mut byte = [0];
            child
                .output
                .read_exact(&mut byte)
                .map_err(|_| "MODEL_PIPE_FAILED")?;
            if byte[0] == b'\n' {
                let reply: Value =
                    serde_json::from_slice(&bytes).map_err(|_| "MODEL_PIPE_FAILED")?;
                if reply["request"] != id
                    || reply["coreInstanceId"] != instance
                    || reply["type"] != format!("{kind}.result")
                    || !reply["result"].is_object()
                {
                    return Err("MODEL_PIPE_FAILED");
                }
                return Ok(reply["result"].clone());
            }
            if bytes.len() >= max_reply || byte[0] == b'\r' {
                return Err("MODEL_PIPE_FAILED");
            }
            bytes.push(byte[0]);
        }
        std::thread::sleep(Duration::from_millis(10));
    }
    Err("MODEL_PIPE_FAILED")
}

fn valid_ref(reference: &str) -> bool {
    reference.len() == 32
        && reference
            .bytes()
            .all(|byte| byte.is_ascii_hexdigit() && !byte.is_ascii_uppercase())
}

fn valid_key(key: &str) -> bool {
    !key.is_empty() && key.len() <= 1024 && key.bytes().all(|byte| (b'!'..=b'~').contains(&byte))
}

fn clear_string(key: &mut String) {
    // Zero bytes are valid UTF-8.
    unsafe { key.as_mut_vec().fill(0) }
}

fn prepare(
    dir: &Path,
    plain: &[u8],
    protect: impl FnOnce(&[u8]) -> Result<Vec<u8>>,
) -> Result<String> {
    // Encrypt and validate before creating a new file. Published files are never overwritten.
    let ciphertext = protect(plain)?;
    fs::create_dir_all(dir).map_err(|_| "CREDENTIAL_WRITE_FAILED")?;
    let reference = random_hex::<16>()?;
    let path = dir.join(format!("{reference}.dpapi"));
    let mut file = OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&path)
        .map_err(|_| "CREDENTIAL_WRITE_FAILED")?;
    if file
        .write_all(&ciphertext)
        .and_then(|()| file.sync_all())
        .is_err()
    {
        drop(file);
        let _ = fs::remove_file(path);
        return Err("CREDENTIAL_WRITE_FAILED");
    }
    Ok(reference)
}

fn encrypt(plain: &[u8]) -> Result<Vec<u8>> {
    let ciphertext = dpapi(plain, true).ok_or("CREDENTIAL_PROTECTION_FAILED")?;
    let mut checked = dpapi(&ciphertext, false).ok_or("CREDENTIAL_PROTECTION_FAILED")?;
    let matches = checked == plain;
    checked.fill(0);
    if matches {
        Ok(ciphertext)
    } else {
        Err("CREDENTIAL_PROTECTION_FAILED")
    }
}

fn load_credential(dir: &Path, reference: &str) -> Result<String> {
    if !valid_ref(reference) {
        return Err("CREDENTIAL_UNAVAILABLE");
    }
    let path: PathBuf = dir.join(format!("{reference}.dpapi"));
    let file = fs::File::open(path).map_err(|_| "CREDENTIAL_UNAVAILABLE")?;
    let mut data = Vec::new();
    file.take(16385)
        .read_to_end(&mut data)
        .map_err(|_| "CREDENTIAL_UNAVAILABLE")?;
    if data.is_empty() || data.len() > 16384 {
        return Err("CREDENTIAL_UNAVAILABLE");
    }
    let mut plain = dpapi(&data, false).ok_or("CREDENTIAL_UNAVAILABLE")?;
    if std::str::from_utf8(&plain).is_ok_and(valid_key) {
        // The preceding check guarantees UTF-8.
        Ok(String::from_utf8(plain).expect("checked credential encoding"))
    } else {
        plain.fill(0);
        Err("CREDENTIAL_UNAVAILABLE")
    }
}

pub(super) fn dpapi(bytes: &[u8], protect: bool) -> Option<Vec<u8>> {
    let input = CRYPT_INTEGER_BLOB {
        cbData: bytes.len().try_into().ok()?,
        pbData: bytes.as_ptr().cast_mut(),
    };
    let mut output = CRYPT_INTEGER_BLOB {
        cbData: 0,
        pbData: null_mut(),
    };
    // DPAPI allocates the output buffer. On successful decrypt, erase it before LocalFree.
    unsafe {
        let status = if protect {
            CryptProtectData(
                &input,
                null(),
                null(),
                null(),
                null(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut output,
            )
        } else {
            CryptUnprotectData(
                &input,
                null_mut(),
                null(),
                null(),
                null(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut output,
            )
        };
        if status == 0 || output.pbData.is_null() {
            return None;
        }
        let buffer = std::slice::from_raw_parts_mut(output.pbData, output.cbData as usize);
        let value = buffer.to_vec();
        if !protect {
            buffer.fill(0);
        }
        LocalFree(output.pbData.cast());
        Some(value)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    #[ignore]
    fn deepseek_synthetic_batch() {
        use std::io::{BufRead, BufReader, Write};
        use std::process::{Command, Stdio};
        use std::sync::mpsc;
        use std::time::{Duration, Instant};

        assert_eq!(
            std::env::var("KNOWRIFT_APPROVED_BATCH").as_deref(),
            Ok("deepseek-synthetic-5cny-v1")
        );
        let backend = Path::new(env!("CARGO_MANIFEST_DIR")).join("../../backend");
        let mut child = Command::new("D:/java/jdk-17/bin/java.exe")
            .current_dir(backend)
            .args([
                "-Dloader.path=target/test-classes/",
                "-Dloader.main=app.knowrift.adapter.workspace.SyntheticBatchMain",
                "-cp",
                "target/knowrift-core.jar",
                "org.springframework.boot.loader.launch.PropertiesLauncher",
            ])
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .spawn()
            .expect("could not start synthetic batch");
        let started = Instant::now();
        let stdout = child.stdout.take().unwrap();
        let (tx, rx) = mpsc::channel();
        std::thread::spawn(move || {
            let mut reader = BufReader::new(stdout);
            let mut line = String::new();
            let ok = reader.read_line(&mut line).is_ok();
            let _ = tx.send((ok, line));
            let _ = std::io::copy(&mut reader, &mut std::io::sink());
        });
        let result = (|| -> std::result::Result<(), &'static str> {
            let (ok, line) = rx
                .recv_timeout(Duration::from_secs(180))
                .map_err(|_| "batch readiness timed out")?;
            let line = line.trim_end_matches(['\r', '\n']);
            let reference = line
                .strip_prefix("READY ")
                .filter(|r| valid_ref(r))
                .ok_or("invalid batch readiness")?;
            if !ok {
                return Err("batch readiness failed");
            }
            let dir =
                PathBuf::from(std::env::var_os("LOCALAPPDATA").ok_or("LOCALAPPDATA unavailable")?)
                    .join("KnowriftDemo/m1-local-fixture/credentials/dialogue");
            let mut key = load_credential(&dir, reference)?;
            let mut stdin = child.stdin.take().ok_or("batch input unavailable")?;
            let written = stdin
                .write_all(key.as_bytes())
                .and_then(|_| stdin.write_all(b"\n"));
            clear_string(&mut key);
            drop(stdin);
            written.map_err(|_| "batch input failed")?;
            loop {
                if let Some(status) = child.try_wait().map_err(|_| "batch wait failed")? {
                    return if status.success() {
                        Ok(())
                    } else {
                        Err("batch failed")
                    };
                }
                if started.elapsed() >= Duration::from_secs(180) {
                    return Err("batch timed out");
                }
                std::thread::sleep(Duration::from_millis(100));
            }
        })();
        if result.is_err() {
            let _ = child.kill();
            let _ = child.wait();
        }
        assert!(result.is_ok(), "{}", result.unwrap_err());
    }

    #[test]
    fn windows_round_trip_and_protection_failure_leave_existing_ciphertext() {
        let path = std::env::temp_dir().join(random_hex::<16>().unwrap());
        let fake = b"knowrift-synthetic-only";
        let reference = prepare(&path, fake, encrypt).unwrap();
        let file = path.join(format!("{reference}.dpapi"));
        let saved = fs::read(&file).unwrap();
        assert!(!saved.windows(fake.len()).any(|window| window == fake));
        assert!(load_credential(&path, &reference).unwrap().as_bytes() == fake);
        assert_eq!(
            prepare(&path, b"test-replacement", |_| Err(
                "CREDENTIAL_PROTECTION_FAILED"
            )),
            Err("CREDENTIAL_PROTECTION_FAILED")
        );
        assert_eq!(fs::read_dir(&path).unwrap().count(), 1);
        assert_eq!(fs::read(&file).unwrap(), saved);
        fs::write(&file, b"invalid synthetic DPAPI blob").unwrap();
        assert!(matches!(
            load_credential(&path, &reference),
            Err("CREDENTIAL_UNAVAILABLE")
        ));
        fs::remove_file(file).unwrap();
        fs::remove_dir(path).unwrap();
    }
}
