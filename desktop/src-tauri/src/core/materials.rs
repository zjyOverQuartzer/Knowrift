use super::client::{CoreClient, random_hex};
use serde::{Deserialize, Serialize};
use base64::{Engine, engine::general_purpose::STANDARD};
use serde_json::{Value, json};
use std::{
    ffi::OsString,
    fs::{self, File, OpenOptions},
    io::{Read, Write},
    os::windows::{ffi::{OsStrExt, OsStringExt}, fs::{MetadataExt, OpenOptionsExt}},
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
            let _ = fs::remove_file(self.content_path.with_extension("images"));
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
    #[serde(skip_serializing_if = "Option::is_none")]
    images_hash: Option<String>,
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


// Only import raster files under the directory of the Markdown selected in the native dialog.
fn collect_markdown_images(source: &Path, bytes: &[u8]) -> Result<Option<Vec<u8>>, String> {
    let Ok(text) = std::str::from_utf8(bytes) else { return Ok(None) };
    let Some(root) = source.parent() else { return Ok(None) };
    let refs = regex::Regex::new(r#"(?i)!\s*\[\[([^\]\n|]+)(?:\|[^\]\n]*)?\]\]|!\s*\[([^\]\n]*)\](?:\(\s*(?:<([^>\n]+)>|([^\s)]+))|[ \t]*\[([^\]\n]*)\])?|<img\b[^>\n]*?\bsrc\s*=\s*["']([^"'\n]+)["']"#).unwrap();
    let definitions = regex::Regex::new(r#"^ {0,3}\[([^\]]+)\]:[ \t]*(?:<([^>]+)>|(\S+))"#).unwrap();
    let fence = regex::Regex::new(r"^ {0,3}(`{3,}|~{3,})(.*)$").unwrap();
    let mut active: Option<(u8,usize)> = None;
    let mut lines = Vec::new();
    let mut links = std::collections::HashMap::new();
    let normalized = text.trim_start_matches('\u{feff}').replace("\r\n","\n").replace('\r',"\n");
    for (i,line) in normalized.split('\n').enumerate() {
        if let Some(m) = fence.captures(line) {
            let mark = m[1].as_bytes();
            match active {
                None => active=Some((mark[0],mark.len())),
                Some((kind,len)) if mark[0]==kind && mark.len()>=len && m[2].trim().is_empty() => active=None,
                _ => {}
            }
            continue;
        }
        if active.is_some() { continue; }
        if let Some(m) = definitions.captures(line) {
            if let Some(target) = m.get(2).or_else(||m.get(3)) {
                links.entry(m[1].trim().to_lowercase()).or_insert(target.as_str());
            }
        }
        if lines.len()<50 && refs.is_match(line) { lines.push((i+1,line)); }
    }
    let mut result=Vec::new();
    let mut total=0;
    for (line_no,line) in lines {
        for (index,m) in refs.captures_iter(line).enumerate() {
            if result.len()>=50 { break; }
            let mark=m.get(0).unwrap();
            let escaped=line[..mark.start()].bytes().rev().take_while(|c|*c==b'\\').count()%2!=0;
            if escaped { continue; }
            let target=m.get(1).or_else(||m.get(3)).or_else(||m.get(4)).or_else(||m.get(6)).map(|m|m.as_str())
                .or_else(|| {
                    let label=m.get(5).filter(|x|!x.as_str().is_empty()).or_else(||m.get(2))?;
                    links.get(&label.as_str().trim().to_lowercase()).copied()
                });
            let (state,data)=target.map(|target|read_markdown_image(root,target,&mut total)).unwrap_or(("MISSING",None));
            result.push(json!({"line":line_no,"index":index+1,"state":state,"data":data}));
        }
    }
    if result.is_empty() { Ok(None) }
    else { serde_json::to_vec(&result).map(Some).map_err(|_|"MANAGED_COPY_UNAVAILABLE".into()) }
}

fn read_markdown_image(root: &Path, target: &str, total: &mut usize) -> (&'static str,Option<String>) {
    let Ok(target)=percent_encoding::percent_decode_str(target).decode_utf8() else { return ("UNSUPPORTED",None) };
    if target.contains([':', '?', '#', '\0']) || target.starts_with(['/', '\\']) {
        return ("UNSUPPORTED",None);
    }
    let relative=Path::new(target.as_ref());
    // Reject alternate streams, Windows device names, and parent traversal before opening anything.
    if !relative.components().all(|part| match part {
        Component::CurDir => true,
        Component::Normal(name) => {
            let name=name.to_string_lossy();
            let stem=name.split('.').next().unwrap_or("").trim_end().to_ascii_uppercase();
            !name.ends_with([' ', '.']) && !matches!(stem.as_str(),"CON"|"PRN"|"AUX"|"NUL"|"CONIN$"|"CONOUT$")
                && !["COM","LPT"].iter().any(|prefix|stem.starts_with(prefix) && stem.chars().count()==4)
        }
        _ => false
    }) { return ("UNSUPPORTED",None); }
    if !relative.extension().and_then(|x|x.to_str()).is_some_and(|ext|matches!(ext.to_ascii_lowercase().as_str(),"png"|"jpg"|"jpeg"|"bmp"|"gif")) {
        return ("UNSUPPORTED",None);
    }
    let mut candidate=root.to_path_buf();
    for part in relative.components() {
        if let Component::Normal(name)=part {
            candidate.push(name);
            let Ok(meta)=fs::symlink_metadata(&candidate) else { return ("MISSING",None) };
            if meta.file_attributes() & 0x400 != 0 { return ("UNSUPPORTED",None); }
        }
    }
    let Ok(path)=fs::canonicalize(candidate) else { return ("MISSING",None) };
    if !path.starts_with(root) { return ("UNSUPPORTED",None); }
    let Ok(file)=OpenOptions::new().read(true).share_mode(FILE_SHARE_READ).open(path) else { return ("MISSING",None) };
    let Ok(meta)=file.metadata() else { return ("MISSING",None) };
    const IMAGE_LIMIT: usize=4_000_000;
    if !meta.is_file() || meta.len()==0 || meta.len()>IMAGE_LIMIT as u64 || *total+meta.len() as usize>12_000_000 {
        return ("UNSUPPORTED",None);
    }
    let mut bytes=Vec::new();
    if file.take(IMAGE_LIMIT as u64+1).read_to_end(&mut bytes).is_err() || bytes.len() as u64!=meta.len() {
        return ("MISSING",None);
    }
    *total+=bytes.len();
    ("LOCAL",Some(STANDARD.encode(bytes)))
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
        .open(&source)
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
    let images = if name.to_ascii_lowercase().ends_with(".md") || name.to_ascii_lowercase().ends_with(".markdown") {
        collect_markdown_images(&source, &bytes)?
    } else { None };
    let manifest = serde_json::to_vec(&Manifest {
        project_id: project,
        display_name: name,
        byte_count: bytes.len(),
        sha256: digest(&bytes, None)?,
        images_hash: images.as_ref().map(|data| digest(data,None)).transpose()?,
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
        .and_then(|_| {
            if let Some(images) = &images { new_file(&intent.content_path.with_extension("images"),images) }
            else { Ok(()) }
        })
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

fn file_part(core: &CoreClient, project: &str, revision: &str, part: &str, query: &[(&str,&str)]) -> Result<Value,String> {
    core.material_request(&["projects",project,"materials",revision,part],query,None)
}

pub fn markdown_images(core: &CoreClient, project: &str, revision: &str, image: Option<&str>) -> Result<Value,String> {
    let query = image.map(|id| [("image",id)]);
    file_part(core,project,revision,"markdown-images",query.as_ref().map(|fields| fields.as_slice()).unwrap_or(&[]))
}

pub fn file_detail(core: &CoreClient, project: &str, revision: &str) -> Result<Value,String> {
    let mut detail = file_part(core,project,revision,"detail",&[])?;
    detail.as_object_mut().ok_or("INVALID_RESPONSE")?.remove("sourceHash");
    Ok(detail)
}

pub fn parsed(core: &CoreClient, project: &str, revision: &str, page: Option<&str>) -> Result<Value,String> {
    let query = page.map(|p| [("page",p)]);
    file_part(core,project,revision,"parsed",query.as_ref().map(|p|p.as_slice()).unwrap_or(&[]))
}

pub fn markdown_source(core: &CoreClient, project: &str, revision: &str, offset: u32) -> Result<Value,String> {
    let offset = offset.to_string();
    file_part(core,project,revision,"markdown-source",&[("offset",&offset)])
}

fn verified_document_bytes(workspace: &Path, revision: &str, detail: &Value) -> Result<Vec<u8>, String> {
    if revision.len()!=36 || !revision.bytes().all(|c| c.is_ascii_hexdigit() || c==b'-') {
        return Err("RESOURCE_NOT_FOUND".into());
    }
    let size=detail["byteCount"].as_u64().filter(|n| *n>0 && *n<=MAX_FILE_BYTES).ok_or("INVALID_FILE_SIZE")?;
    let expected=detail["sourceHash"].as_str().ok_or("MANAGED_COPY_MISMATCH")?;
    let workspace=fs::canonicalize(workspace).map_err(|_| "MANAGED_COPY_MISMATCH")?;
    let original=workspace.join("materials").join(format!("{revision}.md"));
    if fs::canonicalize(&original).map_err(|_| "MANAGED_COPY_MISMATCH")? != original {
        return Err("MANAGED_COPY_MISMATCH".into());
    }
    let file=OpenOptions::new().read(true).share_mode(FILE_SHARE_READ).open(original).map_err(|_| "MANAGED_COPY_MISMATCH")?;
    if !file.metadata().is_ok_and(|m| m.is_file() && m.len()==size) { return Err("MANAGED_COPY_MISMATCH".into()); }
    let mut bytes=Vec::new();
    file.take(size+1).read_to_end(&mut bytes).map_err(|_| "MANAGED_COPY_MISMATCH")?;
    if bytes.len() as u64!=size || digest(&bytes,None)?!=expected { return Err("MANAGED_COPY_MISMATCH".into()); }
    Ok(bytes)
}

pub fn open_document(core: &CoreClient, workspace: &Path, project: &str, revision: &str) -> Result<(),String> {
    let detail = file_part(core,project,revision,"detail",&[])?;
    let ext = detail["extension"].as_str().filter(|ext| matches!(*ext,"pdf"|"doc"|"docx")).ok_or("UNSUPPORTED_FILE_TYPE")?;
    let bytes = verified_document_bytes(workspace, revision, &detail)?;
    let temp=std::env::temp_dir().join(format!("Knowrift-{}",random_hex::<16>()?));
    fs::create_dir(&temp).map_err(|_| "ORIGINAL_OPEN_FAILED")?;
    let display=detail["displayName"].as_str().unwrap_or("");
    let stem=display.rsplit_once('.').map(|(stem,_)|stem).unwrap_or("");
    let clean:String=stem.chars().filter(|c| c.is_alphanumeric() || matches!(c,'-'|'_'|' ')).take(60).collect();
    let copy=temp.join(format!("Knowrift-{}.{ext}",clean.trim()));
    let launch = (|| -> Result<(), String> {
        OpenOptions::new().write(true).create_new(true).open(&copy)
            .and_then(|mut f| f.write_all(&bytes)).map_err(|_| "ORIGINAL_OPEN_FAILED")?;
        open_default_document(&copy)
    })();
    if launch.is_err() {
        let _ = fs::remove_file(&copy);
        let _ = fs::remove_dir(&temp);
    }
    launch
}

pub fn render_pdf_page(core: &CoreClient, workspace: &Path, project: &str, revision: &str, page: u32) -> Result<Vec<u8>, String> {
    let detail = file_part(core, project, revision, "detail", &[])?;
    if detail["extension"].as_str() != Some("pdf") {
        return Err("UNSUPPORTED_FILE_TYPE".into());
    }
    let bytes = verified_document_bytes(workspace, revision, &detail)?;
    pdf_page_png(&bytes, page)
}

fn pdf_page_png(bytes: &[u8], page: u32) -> Result<Vec<u8>, String> {
    use windows::{
        Data::Pdf::{PdfDocument, PdfPageRenderOptions},
        Graphics::Imaging::BitmapEncoder,
        Security::Cryptography::CryptographicBuffer,
        Storage::Streams::{Buffer, DataReader, InMemoryRandomAccessStream, InputStreamOptions},
        Win32::System::WinRT::{RO_INIT_MULTITHREADED, RoInitialize, RoUninitialize},
    };
    struct Apartment;
    impl Drop for Apartment {
        fn drop(&mut self) { unsafe { RoUninitialize() }; }
    }
    const FAILED: &str = "PDF_PAGE_UNAVAILABLE";
    let index = page.checked_sub(1).ok_or(FAILED)?;
    unsafe { RoInitialize(RO_INIT_MULTITHREADED) }.map_err(|_| FAILED)?;
    let _apartment = Apartment;
    let render = || -> windows::core::Result<Vec<u8>> {
        let input = InMemoryRandomAccessStream::new()?;
        let buffer = CryptographicBuffer::CreateFromByteArray(bytes)?;
        input.WriteAsync(&buffer)?.join()?;
        input.Seek(0)?;
        let document = PdfDocument::LoadFromStreamAsync(&input)?.join()?;
        let page = document.GetPage(index)?;
        let size = page.Size()?;
        let longest = size.Width.max(size.Height);
        if !longest.is_finite() || longest <= 0.0 || size.Width <= 0.0 || size.Height <= 0.0 {
            return Ok(Vec::new());
        }
        let options = PdfPageRenderOptions::new()?;
        options.SetDestinationWidth((size.Width / longest * 1800.0).ceil() as u32)?;
        options.SetDestinationHeight((size.Height / longest * 1800.0).ceil() as u32)?;
        options.SetBitmapEncoderId(BitmapEncoder::PngEncoderId()?)?;
        let output = InMemoryRandomAccessStream::new()?;
        page.RenderWithOptionsToStreamAsync(&output, &options)?.join()?;
        let length = output.Size()?;
        if length == 0 || length > 16_000_000 {
            return Ok(Vec::new());
        }
        let length = length as u32;
        output.Seek(0)?;
        let buffer = output.ReadAsync(&Buffer::Create(length)?, length, InputStreamOptions::None)?.join()?;
        let reader = DataReader::FromBuffer(&buffer)?;
        let mut result = vec![0; length as usize];
        reader.ReadBytes(&mut result)?;
        Ok(result)
    };
    render().ok().filter(|image| image.starts_with(b"\x89PNG\r\n\x1a\n")).ok_or_else(|| FAILED.into())
}

pub(super) fn open_default_document(copy: &Path) -> Result<(),String> {
    use windows_sys::Win32::UI::Shell::{SEE_MASK_FLAG_NO_UI, SHELLEXECUTEINFOW, ShellExecuteExW};
    let name: Vec<u16> = copy.as_os_str().encode_wide().chain(Some(0)).collect();
    let verb = [111u16,112,101,110,0];
    let mut info = SHELLEXECUTEINFOW {
        cbSize: std::mem::size_of::<SHELLEXECUTEINFOW>() as u32,
        fMask: SEE_MASK_FLAG_NO_UI,
        lpVerb: verb.as_ptr(), lpFile: name.as_ptr(), nShow: 1,
        ..unsafe { std::mem::zeroed() }
    };
    if unsafe { ShellExecuteExW(&mut info) } != 0 { return Ok(()); }
    match (info.hInstApp as isize, std::io::Error::last_os_error().raw_os_error()) {
        (31,_) | (_,Some(1155)) => Err("ORIGINAL_NO_DEFAULT_APP".into()),
        _ => Err("ORIGINAL_OPEN_FAILED".into()),
    }
}

pub fn search(core: &CoreClient, project: &str, version: u64, text: String, mode: String) -> Result<Value, String> {
    let version = version.to_string();
    core.material_request(&["projects", project, "search"],
        &[("scopeVersion", version.as_str()), ("q", text.as_str()), ("limit", "8"), ("mode", mode.as_str())], None)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pdf_renderer_targets_the_requested_one_based_page() {
        let mut pdf = b"%PDF-1.4\n".to_vec();
        let mut offsets = Vec::new();
        for (index, object) in [
            "<< /Type /Catalog /Pages 2 0 R >>",
            "<< /Type /Pages /Count 2 /Kids [3 0 R 4 0 R] >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 200] /Resources <<>> /Contents 5 0 R >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 100] /Resources <<>> /Contents 5 0 R >>",
            "<< /Length 0 >>\nstream\nendstream",
        ].iter().enumerate() {
            offsets.push(pdf.len());
            pdf.extend_from_slice(format!("{} 0 obj\n{object}\nendobj\n", index + 1).as_bytes());
        }
        let xref = pdf.len();
        pdf.extend_from_slice(b"xref\n0 6\n0000000000 65535 f \n");
        for offset in offsets {
            pdf.extend_from_slice(format!("{offset:010} 00000 n \n").as_bytes());
        }
        pdf.extend_from_slice(format!("trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF\n").as_bytes());
        let first = pdf_page_png(&pdf, 1).unwrap();
        let second = pdf_page_png(&pdf, 2).unwrap();
        let width = |png: &[u8]| u32::from_be_bytes(png[16..20].try_into().unwrap());
        assert!(width(&first) < width(&second));
        assert_eq!(pdf_page_png(&pdf, 0), Err("PDF_PAGE_UNAVAILABLE".into()));
        assert_eq!(pdf_page_png(&pdf, 3), Err("PDF_PAGE_UNAVAILABLE".into()));
    }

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
