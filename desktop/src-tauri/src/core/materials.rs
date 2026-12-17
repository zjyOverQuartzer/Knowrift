use super::client::{CoreClient, random_hex};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{
    ffi::OsString,
    fs::{self, File, OpenOptions},
    io::{Read, Write},
    os::windows::{ffi::OsStringExt, fs::OpenOptionsExt},
    path::{Component, Path, PathBuf, Prefix},
    ptr::{null, null_mut},
};
use windows_sys::Win32::{
    Foundation::HWND,
    Security::Cryptography::{
        BCRYPT_ALG_HANDLE_HMAC_FLAG, BCRYPT_SHA256_ALGORITHM, BCryptCloseAlgorithmProvider,
        BCryptHash, BCryptOpenAlgorithmProvider,
    },
    Storage::FileSystem::FILE_SHARE_READ,
    UI::Controls::Dialogs::{
        CommDlgExtendedError, GetOpenFileNameW, OFN_ALLOWMULTISELECT, OFN_DONTADDTORECENT, OFN_EXPLORER,
        OFN_FILEMUSTEXIST, OFN_HIDEREADONLY, OFN_NOCHANGEDIR, OFN_PATHMUSTEXIST, OPENFILENAMEW,
    },
};

const MAX_FILE_BYTES: u64 = 10_000_000;

#[derive(Default)]
pub struct PendingImports(std::collections::HashMap<String, ImportIntent>);

struct ImportIntent {
    request: Value,
    file_ref: String,
    manifest_path: PathBuf,
    content_path: PathBuf,
    receipt_path: PathBuf,
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct ImportJournal {
    project: String,
    instance: String,
    key: String,
    file_ref: String,
}

impl ImportJournal {
    fn intent(self, workspace: &Path, receipt_path: PathBuf) -> Result<ImportIntent, String> {
        let Some((id, signature)) = self.file_ref.split_once('.') else {
            return Err("IMPORT_JOURNAL_UNAVAILABLE".into());
        };
        fn hex(value: &str, size: usize) -> bool {
            value.len() == size && value.bytes().all(|byte| byte.is_ascii_hexdigit())
        }
        if !hex(id, 32) || !hex(signature, 64) || !hex(&self.instance, 32) || !hex(&self.key, 32) {
            return Err("IMPORT_JOURNAL_UNAVAILABLE".into());
        }
        let staging = workspace.join("material-inbox").join(&self.instance);
        let manifest_path = staging.join(format!("{id}.json"));
        let content_path = staging.join(format!("{id}.md"));
        let request = json!({
            "idempotencyKey": self.key, "projectId": self.project,
            "files": [{"fileRef": self.file_ref, "scope": "WHOLE_DOCUMENT"}],
            "preference": "LOCAL_MARKDOWN"
        });
        Ok(ImportIntent {
            request,
            file_ref: self.file_ref,
            manifest_path,
            content_path,
            receipt_path,
        })
    }
}

impl ImportIntent {
    fn confirm(&self, core: &CoreClient) -> Result<Imported, String> {
        let result = core.material_request(&["imports"], &[], Some(self.request.clone()))?;
        let item = &result["items"][0];
        if item["fileRef"].as_str() != Some(self.file_ref.as_str()) {
            return Err("INVALID_RESPONSE".into());
        }
        if let Some(reason) = item["reason"].as_str() {
            return Err(reason.into());
        }
        Ok(Imported {
            task_id: item["taskId"].as_str().ok_or("INVALID_RESPONSE")?.into(),
            revision_id: item["revisionId"]
                .as_str()
                .ok_or("INVALID_RESPONSE")?
                .into(),
        })
    }

    fn cleanup(&self) {
        if let Some(staging) = self.manifest_path.parent()
            && fs::canonicalize(staging).is_ok_and(|actual| actual == staging)
        {
            let _ = fs::remove_file(&self.manifest_path);
            let _ = fs::remove_file(&self.content_path);
        }
        let _ = fs::remove_file(&self.receipt_path);
    }
}

impl PendingImports {
    fn confirm(&mut self, core: &CoreClient, project: &str) -> Result<Option<Imported>, String> {
        self.confirm_with(project, |intent| intent.confirm(core))
    }

    fn confirm_with(
        &mut self,
        project: &str,
        send: impl FnOnce(&ImportIntent) -> Result<Imported, String>,
    ) -> Result<Option<Imported>, String> {
        let Some(intent) = self.0.get(project) else {
            return Ok(None);
        };
        let result = send(intent);
        if matches!(&result, Err(reason) if matches!(reason.as_str(),
            "CONNECTION_INTERRUPTED" | "INVALID_RESPONSE" | "CORE_NOT_READY" | "INSTANCE_EXPIRED"))
        {
            return Err("IMPORT_CONFIRMATION_PENDING".into());
        }
        if let Some(confirmed) = self.0.remove(project) {
            confirmed.cleanup();
        }
        result.map(Some)
    }
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Imported {
    pub task_id: String,
    pub revision_id: String,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Manifest<'a> {
    project_id: &'a str,
    display_name: &'a str,
    byte_count: usize,
    sha256: String,
}

fn picker(owner: isize) -> Result<Option<Vec<PathBuf>>, String> {
    let mut buffer = vec![0u16; 32768];
    let filter: Vec<u16> = "资料 (*.md;*.markdown;*.pdf;*.doc;*.docx)\0*.md;*.markdown;*.pdf;*.doc;*.docx\0\0"
        .encode_utf16()
        .collect();
    let title: Vec<u16> = "选择学习资料\0".encode_utf16().collect();
    let mut config: OPENFILENAMEW = unsafe { std::mem::zeroed() };
    config.lStructSize = std::mem::size_of::<OPENFILENAMEW>() as u32;
    config.hwndOwner = owner as HWND;
    config.lpstrFilter = filter.as_ptr();
    config.lpstrTitle = title.as_ptr();
    config.lpstrFile = buffer.as_mut_ptr();
    config.nMaxFile = buffer.len() as u32;
    config.Flags = OFN_EXPLORER | OFN_ALLOWMULTISELECT
        | OFN_FILEMUSTEXIST
        | OFN_PATHMUSTEXIST
        | OFN_NOCHANGEDIR
        | OFN_HIDEREADONLY
        | OFN_DONTADDTORECENT;
    if unsafe { GetOpenFileNameW(&mut config) } == 0 {
        return if unsafe { CommDlgExtendedError() } == 0 {
            Ok(None)
        } else {
            Err("FILE_PICKER_UNAVAILABLE".into())
        };
    }
    let mut parts = buffer.split(|x| *x == 0).take_while(|s| !s.is_empty())
        .map(|s| PathBuf::from(OsString::from_wide(s)));
    let first = parts.next().ok_or("FILE_PICKER_UNAVAILABLE")?;
    let mut paths = Vec::new();
    for file in parts {
        if file.components().count() != 1 || file.file_name().is_none() {
            return Err("INVALID_ARGUMENT".into());
        }
        paths.push(first.join(file));
    }
    if paths.is_empty() { paths.push(first); }
    Ok(Some(paths))
}

fn digest(bytes: &[u8], key: Option<&[u8]>) -> Result<String, String> {
    let mut provider = null_mut();
    let flags = if key.is_some() {
        BCRYPT_ALG_HANDLE_HMAC_FLAG
    } else {
        0
    };
    let mut out = [0u8; 32];
    // The slices and provider remain live during the synchronous Windows calls.
    let status = unsafe {
        let opened =
            BCryptOpenAlgorithmProvider(&mut provider, BCRYPT_SHA256_ALGORITHM, null(), flags);
        if opened < 0 {
            return Err("HASH_UNAVAILABLE".into());
        }
        let result = BCryptHash(
            provider,
            key.map_or(null(), |data| data.as_ptr()),
            key.map_or(0, |data| data.len() as u32),
            bytes.as_ptr(),
            bytes.len() as u32,
            out.as_mut_ptr(),
            out.len() as u32,
        );
        BCryptCloseAlgorithmProvider(provider, 0);
        result
    };
    if status < 0 {
        return Err("HASH_UNAVAILABLE".into());
    }
    Ok(out.iter().map(|byte| format!("{byte:02x}")).collect())
}

fn new_file(path: &Path, bytes: &[u8]) -> std::io::Result<()> {
    let mut file = File::create_new(path)?;
    file.write_all(bytes)?;
    file.sync_all()
}

pub fn pick_and_import(
    core: &CoreClient,
    directory: &Path,
    owner: isize,
    project: &str,
    pending: &mut PendingImports,
) -> Result<Option<Value>, String> {
    let workspace = fs::canonicalize(directory).map_err(|_| "MANAGED_COPY_UNAVAILABLE")?;
    let receipt_dir = workspace.join("material-intents");
    fs::create_dir_all(&receipt_dir).map_err(|_| "IMPORT_JOURNAL_UNAVAILABLE")?;
    if fs::canonicalize(&receipt_dir).map_err(|_| "IMPORT_JOURNAL_UNAVAILABLE")? != receipt_dir {
        return Err("IMPORT_JOURNAL_UNAVAILABLE".into());
    }
    let receipt_path = receipt_dir.join(format!("{}.json", digest(project.as_bytes(), None)?));
    if !pending.0.contains_key(project) && receipt_path.exists() {
        if fs::canonicalize(&receipt_path).map_err(|_| "IMPORT_JOURNAL_UNAVAILABLE")?
            != receipt_path
        {
            return Err("IMPORT_JOURNAL_UNAVAILABLE".into());
        }
        let file = File::open(&receipt_path).map_err(|_| "IMPORT_JOURNAL_UNAVAILABLE")?;
        let journal: ImportJournal =
            serde_json::from_reader(file.take(2048)).map_err(|_| "IMPORT_JOURNAL_UNAVAILABLE")?;
        if journal.project != project {
            return Err("IMPORT_JOURNAL_UNAVAILABLE".into());
        }
        let intent = journal.intent(&workspace, receipt_path.clone())?;
        pending.0.insert(project.into(), intent);
    }
    if pending.0.contains_key(project) {
        return Ok(Some(json!({"tasks":[pending.confirm(core, project)?],"failed":[]})));
    }
    // The project is checked before opening the native dialog and again by Java on import.
    core.material_request(&["projects", project, "scope"], &[], None)?;
    let Some(paths) = picker(owner)? else { return Ok(None); };
    let mut tasks = Vec::new();
    let mut failed = Vec::new();
    for path in paths {
        let name = path.file_name().unwrap_or_default().to_string_lossy().into_owned();
        if pending.0.contains_key(project) {
            failed.push(name);
            continue;
        }
        match import_path(core, &workspace, project, pending, receipt_path.clone(), path) {
            Ok(Some(task)) => tasks.push(task),
            _ => failed.push(name),
        }
    }
    Ok(Some(json!({"tasks":tasks, "failed":failed})))
}

fn import_path(core: &CoreClient, workspace: &Path, project: &str, pending: &mut PendingImports,
               receipt_path: PathBuf, path: PathBuf) -> Result<Option<Imported>, String> {
    let name = path
        .file_name()
        .and_then(|part| part.to_str())
        .ok_or("UNSUPPORTED_FILE_TYPE")?;
    if !path
        .extension()
        .and_then(|part| part.to_str())
        .is_some_and(|part| {
            matches!(part.to_ascii_lowercase().as_str(),"md"|"markdown"|"pdf"|"doc"|"docx")
        })
    {
        return Err("UNSUPPORTED_FILE_TYPE".into());
    }
    let source = fs::canonicalize(&path).map_err(|_| "SOURCE_UNAVAILABLE")?;
    if !matches!(source.components().next(),
        Some(Component::Prefix(prefix)) if matches!(prefix.kind(), Prefix::Disk(_) | Prefix::VerbatimDisk(_)))
    {
        return Err("SOURCE_UNAVAILABLE".into());
    }
    let file = OpenOptions::new()
        .read(true)
        .share_mode(FILE_SHARE_READ)
        .open(source)
        .map_err(|_| "SOURCE_UNAVAILABLE")?;
    let metadata = file.metadata().map_err(|_| "SOURCE_UNAVAILABLE")?;
    if !metadata.is_file() || metadata.len() == 0 || metadata.len() > MAX_FILE_BYTES {
        return Err("INVALID_FILE_SIZE".into());
    }
    let mut bytes = Vec::new();
    file.take(MAX_FILE_BYTES + 1)
        .read_to_end(&mut bytes)
        .map_err(|_| "SOURCE_UNAVAILABLE")?;
    if bytes.len() as u64 != metadata.len() {
        return Err("SOURCE_COPY_MISMATCH".into());
    }
    let (instance, token) = core.identity();
    let token = (0..token.len())
        .step_by(2)
        .map(|index| u8::from_str_radix(&token[index..index + 2], 16))
        .collect::<Result<Vec<_>, _>>()
        .map_err(|_| "INVALID_READY")?;
    let id = random_hex::<16>()?;
    let manifest = serde_json::to_vec(&Manifest {
        project_id: project,
        display_name: name,
        byte_count: bytes.len(),
        sha256: digest(&bytes, None)?,
    })
    .map_err(|_| "INVALID_ARGUMENT")?;
    let mut signed = id.as_bytes().to_vec();
    signed.push(0);
    signed.extend(&manifest);
    let file_ref = format!("{id}.{}", digest(&signed, Some(&token))?);
    let staging = workspace.join("material-inbox").join(instance);
    fs::create_dir_all(&staging).map_err(|_| "MANAGED_COPY_UNAVAILABLE")?;
    if fs::canonicalize(&staging).map_err(|_| "MANAGED_COPY_UNAVAILABLE")?
        != workspace.join("material-inbox").join(instance)
    {
        return Err("MANAGED_COPY_UNAVAILABLE".into());
    }
    let journal = ImportJournal {
        project: project.into(),
        instance: instance.into(),
        key: random_hex::<16>()?,
        file_ref,
    };
    let journal_data = serde_json::to_vec(&journal).map_err(|_| "IMPORT_JOURNAL_UNAVAILABLE")?;
    let intent = journal.intent(&workspace, receipt_path)?;
    let temporary_receipt = intent.receipt_path.with_extension(format!("{id}.tmp"));
    if new_file(&intent.content_path, &bytes)
        .and_then(|_| new_file(&intent.manifest_path, &manifest))
        .and_then(|_| new_file(&temporary_receipt, &journal_data))
        .and_then(|_| fs::rename(&temporary_receipt, &intent.receipt_path))
        .is_err()
    {
        let _ = fs::remove_file(temporary_receipt);
        intent.cleanup();
        return Err("MANAGED_COPY_UNAVAILABLE".into());
    }
    pending.0.insert(project.into(), intent);
    pending.confirm(core, project)
}
pub fn create(core: &CoreClient, name: String, key: String) -> Result<Value, String> {
    core.material_request(
        &["projects"],
        &[],
        Some(json!({"name": name, "idempotencyKey": key})),
    )
}

pub fn view(core: &CoreClient, project: &str) -> Result<Value, String> {
    let scope = core.material_request(&["projects", project, "scope"], &[], None)?;
    let materials = core.material_request(&["projects", project, "materials"], &[], None)?;
    Ok(json!({"scope": scope, "materials": materials}))
}

pub fn select(
    core: &CoreClient,
    project: &str,
    current: u64,
    keys: Vec<String>,
    graph_edit: Option<Value>,
    key: String,
) -> Result<Value, String> {
    let mut body = json!({
        "projectId": project, "expectedScopeVersion": current,
        "materialRevisionIds": keys, "idempotencyKey": key
    });
    if let Some(edit) = graph_edit { body["graphEdit"] = edit; }
    core.material_request(&["projects", project, "scope"], &[], Some(body))
}

pub fn task(core: &CoreClient, project: &str, task: &str) -> Result<Value, String> {
    core.material_request(&["tasks", task], &[("projectId", project)], None)
}

pub fn original(
    core: &CoreClient,
    project: &str,
    revision: &str,
    current: u64,
    fragment: Option<&str>,
    page: Option<&str>,
) -> Result<Value, String> {
    let version = current.to_string();
    let mut query = vec![("scopeVersion", version.as_str())];
    if let Some(fragment) = fragment {
        query.push(("fragmentId", fragment));
    }
    if let Some(page) = page {
        query.push(("page", page));
    }
    core.material_request(&["projects", project, "materials", revision], &query, None)
}

pub fn search(core: &CoreClient, project: &str, version: u64, text: String) -> Result<Value, String> {
    let version = version.to_string();
    core.material_request(&["projects", project, "search"],
        &[("scopeVersion", version.as_str()), ("q", text.as_str()), ("limit", "8")], None)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn missing_receipt_replays_the_same_import_from_its_journal() {
        let root =
            std::env::temp_dir().join(format!("knowrift-intent-{}", random_hex::<16>().unwrap()));
        fs::create_dir_all(&root).unwrap();
        let receipt = root.join("intent.json");
        let journal = ImportJournal {
            project: "project-a".into(),
            instance: "a".repeat(32),
            key: "b".repeat(32),
            file_ref: format!("{}.{}", "c".repeat(32), "d".repeat(64)),
        };
        new_file(&receipt, &serde_json::to_vec(&journal).unwrap()).unwrap();
        let new_pending = || {
            let restored: ImportJournal =
                serde_json::from_reader(File::open(&receipt).unwrap()).unwrap();
            PendingImports(std::collections::HashMap::from([(
                "project-a".into(),
                restored.intent(&root, receipt.clone()).unwrap(),
            )]))
        };
        let mut initial = new_pending();
        let mut sent = None;
        assert_eq!(
            initial
                .confirm_with("project-a", |intent| {
                    sent = Some(intent.request.clone());
                    Err("CONNECTION_INTERRUPTED".into())
                })
                .err()
                .as_deref(),
            Some("IMPORT_CONFIRMATION_PENDING")
        );
        assert!(receipt.is_file());
        let mut restarted = new_pending();
        assert!(
            restarted
                .confirm_with("project-b", |_| panic!("cross-project replay"))
                .unwrap()
                .is_none()
        );
        let checked = restarted
            .confirm_with("project-a", |intent| {
                assert_eq!(Some(&intent.request), sent.as_ref());
                Ok(Imported {
                    task_id: "existing-task".into(),
                    revision_id: "existing-revision".into(),
                })
            })
            .unwrap()
            .unwrap();
        assert_eq!(checked.task_id, "existing-task");
        assert!(!receipt.exists());
        fs::remove_dir(root).unwrap();
    }
}
