pub mod answers;
pub mod checks;
pub mod client;
pub mod lifecycle;
pub mod materials;
pub mod model_settings;
pub mod project_outputs;
mod windows;

use client::{CoreClient, Project, random_hex};
use serde::{Deserialize, Serialize};
use std::{
    io::{Read, Write},
    path::{Path, PathBuf},
    sync::{Arc, Mutex, mpsc},
    time::{Duration, Instant},
};

#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WorkspaceState {
    phase: &'static str,
    code: Option<&'static str>,
    projects: Vec<Project>,
}

impl WorkspaceState {
    fn phase(phase: &'static str, code: Option<&'static str>) -> Self {
        Self {
            phase,
            code,
            projects: Vec::new(),
        }
    }
}

enum Message {
    Retry,
    Check(
        String,
        serde_json::Value,
        Instant,
        mpsc::Sender<Result<serde_json::Value, &'static str>>,
    ),
    PauseCheck,
    PrimeCheck(String, serde_json::Value, Instant),
    Model(
        model_settings::Operation,
        mpsc::Sender<Result<serde_json::Value, &'static str>>,
    ),
    Stop(mpsc::Sender<()>),
}

struct PresentationTick {
    instance: String,
    key: String,
    millis: u64,
    observed: Instant,
}

pub struct Workspace {
    pub answers: Arc<answers::Journal>,
    state: Arc<Mutex<WorkspaceState>>,
    send: mpsc::SyncSender<Message>,
    client: Arc<Mutex<Option<Arc<CoreClient>>>>,
    directory: PathBuf,
    check_generation: Arc<std::sync::atomic::AtomicU64>,
    check_presentation: Mutex<Option<PresentationTick>>,
    pending_imports: Arc<Mutex<materials::PendingImports>>,
    pub(crate) output_selection: Arc<Mutex<Option<project_outputs::Selection>>>,
}

impl Workspace {
    pub fn start(executable: PathBuf, directory: PathBuf) -> Self {
        let state = Arc::new(Mutex::new(WorkspaceState::phase("starting", None)));
        let (send, recv) = mpsc::sync_channel(4);
        let shared = state.clone();
        let client = Arc::new(Mutex::new(None));
        let active = client.clone();
        let root = directory.clone();
        std::thread::spawn(move || manage(executable, root, shared, active, recv));
        Self {
            answers: Arc::new(answers::Journal::new(&directory)),
            state,
            send,
            client,
            directory,
            check_generation: Arc::default(),
            check_presentation: Mutex::default(),
            pending_imports: Arc::new(Mutex::new(materials::PendingImports::default())),
            output_selection: Arc::default(),
        }
    }

    pub fn state(&self) -> WorkspaceState {
        self.state.lock().expect("workspace state").clone()
    }

    pub fn client(&self) -> Result<Arc<CoreClient>, &'static str> {
        self.client
            .lock()
            .expect("workspace client")
            .clone()
            .ok_or("CORE_NOT_READY")
    }

    pub fn pending_imports(&self) -> Arc<Mutex<materials::PendingImports>> {
        self.pending_imports.clone()
    }

    pub fn directory(&self) -> &Path {
        &self.directory
    }

    pub fn model_settings_sender(
        &self,
    ) -> impl FnOnce(model_settings::Operation) -> Result<serde_json::Value, String> + Send + 'static
    {
        let sender = self.send.clone();
        move |op| {
            let (done, wait) = mpsc::channel();
            sender
                .try_send(Message::Model(op, done))
                .map_err(|_| "CORE_BUSY")?;
            wait.recv()
                .map_err(|_| "CORE_NOT_READY")?
                .map_err(str::to_owned)
        }
    }

    pub fn check_sender(
        &self,
    ) -> impl Fn(String, serde_json::Value) -> Result<serde_json::Value, String> + Send + 'static + use<>
    {
        let sender = self.send.clone();
        move |instance, payload| {
            let (done, wait) = mpsc::channel();
            sender
                .try_send(Message::Check(instance, payload, Instant::now(), done))
                .map_err(|_| "CORE_BUSY")?;
            let result = wait
                .recv_timeout(Duration::from_secs(5))
                .map_err(|_| "CORE_NOT_READY")??;
            if let Some(code) = result["code"].as_str() {
                return Err(code.into());
            }
            Ok(result)
        }
    }

    pub fn presentation_tick(&self, instance: &str, key: &str) -> (u64, Instant) {
        let mut saved = self.check_presentation.lock().expect("presentation tick");
        if let Some(tick) = saved
            .as_ref()
            .filter(|tick| tick.instance == instance && tick.key == key)
        {
            return (tick.millis, tick.observed);
        }
        let observed = Instant::now();
        let millis = unsafe { windows_sys::Win32::System::SystemInformation::GetTickCount64() };
        *saved = Some(PresentationTick {
            instance: instance.into(),
            key: key.into(),
            millis,
            observed,
        });
        (millis, observed)
    }

    pub fn check_prime_sender(
        &self,
    ) -> impl FnOnce(String, serde_json::Value, Instant) + Send + 'static + use<> {
        let sender = self.send.clone();
        let generation = self.check_generation.clone();
        let current = generation.load(std::sync::atomic::Ordering::SeqCst);
        move |instance, scope, observed| {
            if generation.load(std::sync::atomic::Ordering::SeqCst) == current {
                let _ = sender.try_send(Message::PrimeCheck(instance, scope, observed));
            }
        }
    }

    pub fn begin_check_stream(&self) -> impl Fn() -> bool + Send + 'static + use<> {
        use std::sync::atomic::Ordering::SeqCst;
        let current = self.check_generation.clone();
        let generation = current.fetch_add(1, SeqCst).wrapping_add(1);
        move || current.load(SeqCst) != generation
    }

    pub fn pause_check(&self) {
        self.check_generation
            .fetch_add(1, std::sync::atomic::Ordering::SeqCst);
        let _ = self.send.try_send(Message::PauseCheck);
    }

    pub fn retry(&self) {
        let _ = self.send.try_send(Message::Retry);
    }

    pub fn stop(&self) {
        let (done, wait) = mpsc::channel();
        if self.send.send(Message::Stop(done)).is_ok() {
            let _ = wait.recv_timeout(Duration::from_secs(26));
        }
    }
}

fn update(state: &Mutex<WorkspaceState>, view: WorkspaceState) {
    *state.lock().expect("workspace state") = view;
}

fn manage(
    exe: PathBuf,
    directory: PathBuf,
    state: Arc<Mutex<WorkspaceState>>,
    active: Arc<Mutex<Option<Arc<CoreClient>>>>,
    messages: mpsc::Receiver<Message>,
) {
    let mut lock = None;
    let mut child = None;
    let mut client = None;
    let mut start = true;
    let mut last_check: Option<(String, serde_json::Value, Instant)> = None;
    loop {
        if start {
            last_check = None;
            start = false;
            if let Some(previous) = child.as_mut() {
                if !reap(previous) {
                    update(
                        &state,
                        WorkspaceState::phase("blocked", Some("RECLAIM_FAILED")),
                    );
                } else {
                    child = None;
                }
            }
            if child.is_none() {
                update(&state, WorkspaceState::phase("starting", None));
                let result = (|| {
                    if lock.is_none() {
                        std::fs::create_dir_all(&directory).map_err(|_| "DATABASE_UNAVAILABLE")?;
                        lock = Some(windows::lock(&directory.join("workspace.lock")).map_err(
                            |error| {
                                if error.raw_os_error() == Some(32) {
                                    "INSTANCE_IN_USE"
                                } else {
                                    "DATABASE_UNAVAILABLE"
                                }
                            },
                        )?);
                    }
                    let (java, jar) = runtime(&exe)?;
                    child = Some(windows::Child::start(&java, &jar).map_err(|_| "SPAWN_FAILED")?);
                    handshake(
                        child.as_mut().expect("spawned core"),
                        &directory.join("knowrift.sqlite3"),
                    )
                })();
                match result {
                    Ok(connection) => {
                        let connection = Arc::new(connection);
                        *active.lock().expect("workspace client") = Some(connection.clone());
                        client = Some(connection);
                    }
                    Err(code) => {
                        if child.as_mut().is_some_and(|process| !reap(process)) {
                            update(
                                &state,
                                WorkspaceState::phase("blocked", Some("RECLAIM_FAILED")),
                            );
                        } else {
                            child = None;
                            update(&state, WorkspaceState::phase("blocked", Some(code)));
                        }
                    }
                }
                if let Some(connection) = client.as_ref() {
                    refresh(connection, &state);
                }
            }
        }

        match messages.recv_timeout(Duration::from_millis(200)) {
            Ok(Message::Stop(done)) => {
                if let Some(process) = &mut child {
                    let _ = process.reclaim(Duration::from_secs(5));
                }
                *active.lock().expect("workspace client") = None;
                drop(child);
                drop(lock);
                let _ = done.send(());
                return;
            }
            Ok(Message::PauseCheck) => last_check = None,
            Ok(Message::PrimeCheck(instance, scope, observed)) => {
                if client
                    .as_ref()
                    .is_some_and(|core| core.identity().0 == instance)
                    && observed.elapsed() < Duration::from_millis(1350)
                {
                    last_check = Some((instance, scope, observed));
                }
            }
            Ok(Message::Check(instance, mut scope, observed, reply)) => {
                let result = if let (Some(process), Some(connection)) = (&mut child, &client) {
                    if connection.identity().0 != instance {
                        Err("INSTANCE_EXPIRED")
                    } else if observed.elapsed() > Duration::from_millis(300) {
                        last_check = None;
                        Err("CORE_BUSY")
                    } else {
                        let is_clock = scope["action"] == "clock";
                        if is_clock {
                            let delta = clock_delta(&mut last_check, &instance, &scope, observed);
                            scope["deltaMs"] = serde_json::json!(delta);
                        }
                        let result =
                            model_settings::pipe_request(process, &instance, "check.host", scope);
                        if result.is_err() {
                            let _ = reap(process);
                        }
                        if is_clock
                            && result
                                .as_ref()
                                .map_or(true, |data| data.get("code").is_some())
                        {
                            last_check = None;
                        }
                        result
                    }
                } else {
                    Err("CORE_NOT_READY")
                };
                let _ = reply.send(result);
            }
            Ok(Message::Model(op, reply)) => {
                let result = if let (Some(process), Some(connection)) = (&mut child, &client) {
                    let result =
                        model_settings::execute(process, connection.identity().0, &directory, op);
                    if result == Err("MODEL_PIPE_FAILED") {
                        let _ = reap(process);
                    }
                    result
                } else {
                    Err("CORE_NOT_READY")
                };
                let _ = reply.send(result);
            }
            Ok(Message::Retry) => {
                if let Some(connection) = client.as_ref() {
                    refresh(connection, &state);
                } else {
                    start = true;
                }
            }
            Err(mpsc::RecvTimeoutError::Disconnected) => return,
            Err(mpsc::RecvTimeoutError::Timeout) => {}
        }

        if client.is_some()
            && child
                .as_ref()
                .is_some_and(|process| process.exited().unwrap_or(true))
        {
            client = None;
            last_check = None;
            *active.lock().expect("workspace client") = None;
            if child.as_mut().is_some_and(reap) {
                child = None;
                update(
                    &state,
                    WorkspaceState::phase("interrupted", Some("CORE_EXITED")),
                );
            } else {
                update(
                    &state,
                    WorkspaceState::phase("blocked", Some("RECLAIM_FAILED")),
                );
            }
        }
    }
}

fn clock_delta(
    last_check: &mut Option<(String, serde_json::Value, Instant)>,
    instance: &str,
    scope: &serde_json::Value,
    observed: Instant,
) -> u64 {
    let delta = last_check
        .take()
        .filter(|(old_instance, old_scope, _)| old_instance == instance && old_scope == scope)
        .map(|(_, _, before)| observed.saturating_duration_since(before).as_millis())
        .filter(|delta| *delta <= 1350)
        .unwrap_or(0);
    *last_check = Some((instance.to_owned(), scope.clone(), observed));
    delta as u64
}

fn reap(child: &mut windows::Child) -> bool {
    child.reclaim(Duration::ZERO).is_ok()
}

fn refresh(client: &CoreClient, state: &Mutex<WorkspaceState>) {
    match client.projects() {
        Ok(projects) => update(
            state,
            WorkspaceState {
                phase: "ready",
                code: None,
                projects,
            },
        ),
        Err(code) => update(state, WorkspaceState::phase("disconnected", Some(code))),
    }
}

fn runtime(exe: &Path) -> Result<(PathBuf, PathBuf), &'static str> {
    let directory = exe.parent().ok_or("CORE_FILES_MISSING")?;
    let jar = directory.join("knowrift-core.jar");
    let bundled = directory.join("runtime").join("bin").join("java.exe");
    let java = if bundled.is_file() {
        bundled
    } else {
        // The developer build writes this file beside the executable using its validated JDK.
        let config = std::fs::read_to_string(directory.join("dev-java.txt"))
            .map_err(|_| "CORE_FILES_MISSING")?;
        PathBuf::from(config.trim())
    };
    if !java.is_absolute() || !java.is_file() || !jar.is_file() {
        return Err("CORE_FILES_MISSING");
    }
    Ok((java, jar))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Reply {
    #[serde(rename = "type")]
    kind: String,
    core_instance_id: String,
    major: u32,
    minor: u32,
    capabilities: Vec<String>,
    host: Option<String>,
    port: Option<u16>,
    code: Option<String>,
}

fn handshake(child: &mut windows::Child, database: &Path) -> Result<CoreClient, &'static str> {
    let instance = random_hex::<16>()?;
    let token = random_hex::<32>()?;
    let database = database.to_str().ok_or("DATABASE_UNAVAILABLE")?;
    let hello = serde_json::json!({"type":"hello","major":1,"minor":0,"coreInstanceId":instance,
        "token":token,"databasePath":database,"capabilities":["projects.read","session.events","model.settings","check.host"]});
    let mut bytes = serde_json::to_vec(&hello).map_err(|_| "INVALID_HANDSHAKE")?;
    if bytes.len() > 4095 {
        return Err("INVALID_HANDSHAKE");
    }
    bytes.push(b'\n');
    child
        .input
        .as_mut()
        .ok_or("SPAWN_FAILED")?
        .write_all(&bytes)
        .map_err(|_| "CORE_EXITED")?;
    bytes.fill(0);
    let deadline = Instant::now() + Duration::from_secs(15);
    let mut frame = Vec::new();
    while Instant::now() < deadline {
        let count = child.available().map_err(|_| "CORE_EXITED")?;
        if count > 0 {
            for _ in 0..count.min(8193) {
                let mut byte = [0];
                child
                    .output
                    .read_exact(&mut byte)
                    .map_err(|_| "CORE_EXITED")?;
                if byte[0] == b'\n' {
                    let reply: Reply =
                        serde_json::from_slice(&frame).map_err(|_| "INVALID_HANDSHAKE")?;
                    if reply.core_instance_id != instance || reply.major != 1 || reply.minor != 0 {
                        return Err("INVALID_HANDSHAKE");
                    }
                    if reply.kind == "failed" {
                        return Err(match reply.code.as_deref() {
                            Some("DATABASE_UNAVAILABLE") => "DATABASE_UNAVAILABLE",
                            Some("LISTEN_FAILED") => "LISTEN_FAILED",
                            _ => "INVALID_HANDSHAKE",
                        });
                    }
                    if reply.kind != "ready"
                        || reply.code.is_some()
                        || reply.host.as_deref() != Some("127.0.0.1")
                        || !reply
                            .capabilities
                            .iter()
                            .any(|name| name == "projects.read")
                        || reply.capabilities.iter().any(|name| {
                            !matches!(
                                name.as_str(),
                                "projects.read"
                                    | "session.events"
                                    | "model.settings"
                                    | "check.host"
                            )
                        })
                    {
                        return Err("INVALID_HANDSHAKE");
                    }
                    return CoreClient::new(
                        reply.port.ok_or("INVALID_HANDSHAKE")?,
                        instance,
                        token,
                    );
                }
                if frame.len() >= 8192 || byte[0] == b'\r' {
                    return Err("INVALID_HANDSHAKE");
                }
                frame.push(byte[0]);
            }
        } else if child.exited().map_err(|_| "CORE_EXITED")? {
            return Err("CORE_EXITED");
        }
        std::thread::sleep(Duration::from_millis(20));
    }
    Err("START_TIMEOUT")
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn temp_dir(label: &str) -> PathBuf {
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!(
            "knowrift-rust-{label}-{}-{nanos}",
            std::process::id()
        ));
        std::fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn wait_blocked(workspace: &Workspace, code: &str) {
        let deadline = Instant::now() + Duration::from_secs(8);
        loop {
            let state = workspace.state();
            if state.phase == "blocked" && state.code == Some(code) {
                return;
            }
            assert!(Instant::now() < deadline, "core never reported {code}: {}", state.phase);
            std::thread::sleep(Duration::from_millis(10));
        }
    }

    #[test]
    fn pause_check_invalidates_stream_generation() {
        let dir = temp_dir("generation");
        let workspace = Workspace::start(dir.join("missing.exe"), dir.clone());
        let first = workspace.begin_check_stream();
        assert!(!first());
        let second = workspace.begin_check_stream();
        assert!(first(), "a newer check stream must cancel the earlier one");
        assert!(!second());
        workspace.pause_check();
        assert!(second(), "leaving the page must cancel the live check stream");
        let third = workspace.begin_check_stream();
        assert!(!third());
        workspace.stop();
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn stop_releases_workspace_lock_and_clears_client() {
        let dir = temp_dir("stop");
        let lock_path = dir.join("workspace.lock");
        let workspace = Workspace::start(dir.join("missing.exe"), dir.clone());
        wait_blocked(&workspace, "CORE_FILES_MISSING");
        assert_eq!(workspace.client().err(), Some("CORE_NOT_READY"));
        assert!(
            windows::lock(&lock_path).is_err(),
            "workspace lock must stay held while the workspace is active"
        );
        let sender = workspace.check_sender();
        assert_eq!(
            sender("instance".into(), json!({"action": "clock"})).unwrap_err(),
            "CORE_NOT_READY"
        );
        workspace.stop();
        let released = windows::lock(&lock_path).expect("stop must release the workspace lock");
        drop(released);
        assert_eq!(workspace.client().err(), Some("CORE_NOT_READY"));
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn clock_delta_resets_after_pause_and_ignores_stale_runs() {
        let scope = json!({"action": "clock", "segmentId": "one"});
        let other = json!({"action": "clock", "segmentId": "two"});
        let start = Instant::now();
        let mut last_check = None;
        assert_eq!(clock_delta(&mut last_check, "core", &scope, start), 0);
        assert!(last_check.is_some());

        // PauseCheck clears last_check, so the next tick starts from zero.
        last_check = None;
        assert_eq!(
            clock_delta(&mut last_check, "core", &scope, start + Duration::from_millis(40)),
            0
        );
        let counted = clock_delta(&mut last_check, "core", &scope, start + Duration::from_millis(140));
        assert_eq!(counted, 100);

        // A gap beyond the bound is not charged.
        let stale = clock_delta(&mut last_check, "core", &scope, start + Duration::from_millis(1540));
        assert_eq!(stale, 0);

        // A different clock scope cannot inherit the previous baseline.
        let mismatch = clock_delta(&mut last_check, "core", &other, start + Duration::from_millis(1560));
        assert_eq!(mismatch, 0);

        // A restarted core instance cannot inherit the previous baseline either.
        let restarted = clock_delta(&mut last_check, "new-core", &other, start + Duration::from_millis(1580));
        assert_eq!(restarted, 0);
        assert!(last_check.is_some());
    }
}
