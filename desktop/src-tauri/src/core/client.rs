use reqwest::{
    StatusCode, Url,
    blocking::{Client, Response},
};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{
    collections::HashMap,
    io::{BufRead, BufReader, Read},
    time::Duration,
};

const MAX_JSON: u64 = 512 * 1024;
const MAX_LINE: u64 = 64 * 1024;

#[derive(Clone, Debug, Deserialize, serde::Serialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct Project {
    pub project_id: String,
    pub name: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct ProjectPage {
    items: Vec<Project>,
    next_cursor: Option<String>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Envelope<T> {
    request_id: String,
    success: bool,
    data: Option<T>,
    error: Option<Value>,
}

pub(super) fn random_hex<const N: usize>() -> Result<String, &'static str> {
    let mut bytes = [0u8; N];
    getrandom::fill(&mut bytes).map_err(|_| "RANDOM_UNAVAILABLE")?;
    Ok(bytes.iter().map(|value| format!("{value:02x}")).collect())
}

pub struct CoreClient {
    http: Client,
    base: Url,
    instance: String,
    token: String,
}

impl CoreClient {
    pub fn new(port: u16, instance: String, token: String) -> Result<Self, &'static str> {
        if port == 0 {
            return Err("INVALID_READY");
        }
        let http = Client::builder()
            .no_proxy()
            .redirect(reqwest::redirect::Policy::none())
            .connect_timeout(Duration::from_secs(2))
            // reqwest::blocking 0.13.5 resets this wait for each Response::read.
            // The server sends a heartbeat every second, even without events.
            .timeout(Duration::from_secs(5))
            .build()
            .map_err(|_| "CONNECT_FAILED")?;
        let base =
            Url::parse(&format!("http://127.0.0.1:{port}/v1/")).map_err(|_| "INVALID_READY")?;
        Ok(Self {
            http,
            base,
            instance,
            token,
        })
    }

    pub(super) fn identity(&self) -> (&str, &str) {
        (&self.instance, &self.token)
    }

    pub fn material_request(
        &self,
        segments: &[&str],
        params: &[(&str, &str)],
        body: Option<Value>,
    ) -> Result<Value, String> {
        let mut url = self.base.clone();
        {
            let mut path = url.path_segments_mut().map_err(|_| "INVALID_RESPONSE")?;
            path.pop_if_empty();
            for segment in segments {
                if segment.is_empty() || *segment == "." || *segment == ".." {
                    return Err("INVALID_ARGUMENT".into());
                }
                path.push(segment);
            }
        }
        if !params.is_empty() {
            url.query_pairs_mut().extend_pairs(params);
        }
        let request = random_hex::<16>()?;
        let response = if let Some(mut input) = body {
            input["requestId"] = json!(request);
            self.http.post(url).json(&input)
        } else {
            self.http.get(url).header("X-Request-Id", &request)
        }
        .timeout(Duration::from_secs(if segments.last() == Some(&"search") { 300 } else { 8 }))
        .bearer_auth(&self.token)
        .header("X-Core-Instance-Id", &self.instance)
        .send()
        .map_err(|_| "CONNECTION_INTERRUPTED")?;
        let status = response.status();
        let mut bytes = Vec::new();
        response
            .take(MAX_JSON + 1)
            .read_to_end(&mut bytes)
            .map_err(|_| "CONNECTION_INTERRUPTED")?;
        if bytes.len() as u64 > MAX_JSON {
            return Err("INVALID_RESPONSE".into());
        }
        let reply: Envelope<Value> =
            serde_json::from_slice(&bytes).map_err(|_| "INVALID_RESPONSE")?;
        if reply.request_id != request {
            return Err("INVALID_RESPONSE".into());
        }
        if status.is_success() && reply.success && reply.error.is_none() {
            return reply.data.ok_or_else(|| "INVALID_RESPONSE".into());
        }
        if !status.is_success()
            && !reply.success
            && reply.data.is_none()
            && let Some(code) = reply
                .error
                .as_ref()
                .and_then(|error| error["code"].as_str())
                .filter(|code| {
                    code.len() <= 64 && code.bytes().all(|c| c.is_ascii_uppercase() || c == b'_')
                })
        {
            return Err(code.into());
        }
        Err("INVALID_RESPONSE".into())
    }

    fn request(
        &self,
        url: Url,
        deadline: Option<Duration>,
    ) -> Result<(Response, String), &'static str> {
        let id = random_hex::<16>()?;
        let mut request = self.http.get(url);
        if let Some(timeout) = deadline {
            request = request.timeout(timeout);
        }
        let response = request
            .bearer_auth(&self.token)
            .header("X-Core-Instance-Id", &self.instance)
            .header("X-Request-Id", &id)
            .send()
            .map_err(|_| "CONNECTION_INTERRUPTED")?;
        Ok((response, id))
    }

    fn json<T: serde::de::DeserializeOwned>(&self, url: Url) -> Result<T, &'static str> {
        let (response, request) = self.request(url, Some(Duration::from_secs(3)))?;
        if response.status() != StatusCode::OK {
            return Err("CORE_REQUEST_REJECTED");
        }
        let mut bytes = Vec::new();
        response
            .take(MAX_JSON + 1)
            .read_to_end(&mut bytes)
            .map_err(|_| "CONNECTION_INTERRUPTED")?;
        if bytes.len() as u64 > MAX_JSON {
            return Err("INVALID_RESPONSE");
        }
        let reply: Envelope<T> = serde_json::from_slice(&bytes).map_err(|_| "INVALID_RESPONSE")?;
        if reply.request_id != request || !reply.success || reply.error.is_some() {
            return Err("INVALID_RESPONSE");
        }
        reply.data.ok_or("INVALID_RESPONSE")
    }

    pub fn projects(&self) -> Result<Vec<Project>, &'static str> {
        let mut url = self.base.join("projects").map_err(|_| "INVALID_RESPONSE")?;
        let mut projects = Vec::new();
        for _ in 0..10 {
            let page: ProjectPage = self.json(url.clone())?;
            if page
                .items
                .iter()
                .any(|p| p.project_id.is_empty() || p.name.is_empty())
            {
                return Err("INVALID_RESPONSE");
            }
            projects.extend(page.items);
            let Some(cursor) = page.next_cursor else {
                return Ok(projects);
            };
            url.query_pairs_mut().clear().append_pair("cursor", &cursor);
        }
        Err("INVALID_RESPONSE")
    }

    fn snapshot(&self, project: &str, session: &str) -> Result<SessionSnapshot, &'static str> {
        let mut url = self
            .base
            .join("sessions/")
            .map_err(|_| "INVALID_RESPONSE")?;
        url.path_segments_mut()
            .map_err(|_| "INVALID_RESPONSE")?
            .pop_if_empty()
            .push(session);
        url.query_pairs_mut().append_pair("projectId", project);
        let result: SessionSnapshot = self.json(url)?;
        if result.core_instance_id != self.instance
            || result.stream_id.is_empty()
            || result.session.get("sessionId").and_then(Value::as_str) != Some(session)
        {
            return Err("INVALID_RESPONSE");
        }
        Ok(result)
    }

    /// Follow an explicitly selected scope. Installation and delivery callbacks own the UI state.
    /// A break in transport returns control after bounded reconnect attempts.
    pub fn follow_session(
        &self,
        project: &str,
        session: &str,
        mut install: impl FnMut(&SessionSnapshot) -> bool,
        mut apply: impl FnMut(&SessionEvent) -> bool,
        mut cancelled: impl FnMut() -> bool,
        mut link: impl FnMut(bool) -> bool,
    ) -> Result<(), &'static str> {
        if project.is_empty() || session.is_empty() {
            return Err("INVALID_SCOPE");
        }
        let mut snapshot = self.snapshot(project, session)?;
        if !install(&snapshot) {
            return Err("SNAPSHOT_NOT_INSTALLED");
        }
        let mut revisions = HashMap::new();
        let mut failures = 0;
        while !cancelled() {
            let mut url = self.base.join("events").map_err(|_| "INVALID_RESPONSE")?;
            url.query_pairs_mut()
                .append_pair("projectId", project)
                .append_pair("sessionId", session)
                .append_pair("streamId", &snapshot.stream_id)
                .append_pair("after", &snapshot.cursor.to_string());
            // A RequestBuilder timeout is a total deadline, including the streamed body.
            // SSE only uses the blocking client's connect and per-read idle limits.
            match self.request(url, None) {
                Ok((response, _)) if response.status() == StatusCode::CONFLICT => {
                    failures += 1;
                    snapshot = self.snapshot(project, session)?;
                    if !install(&snapshot) {
                        return Err("SNAPSHOT_NOT_INSTALLED");
                    }
                    revisions.clear();
                }
                Ok((response, _)) if response.status() == StatusCode::OK => {
                    if !response
                        .headers()
                        .get(reqwest::header::CONTENT_TYPE)
                        .and_then(|v| v.to_str().ok())
                        .is_some_and(|v| v.split(';').next() == Some("text/event-stream"))
                    {
                        return Err("INVALID_RESPONSE");
                    }
                    if !link(true) {
                        return Ok(());
                    }
                    let previous = snapshot.cursor;
                    let mut reader = BufReader::new(response);
                    let mut frame = Frame::default();
                    while !cancelled() {
                        let mut line = String::new();
                        let Ok(size) = (&mut reader).take(MAX_LINE + 1).read_line(&mut line) else {
                            break;
                        };
                        if size == 0 || size as u64 > MAX_LINE || !line.ends_with('\n') {
                            break;
                        }
                        let Some(message) = frame.line(line.trim_end_matches(['\r', '\n']))? else {
                            continue;
                        };
                        match outcome(&message, &snapshot, project, session, &revisions) {
                            Outcome::Duplicate => continue,
                            Outcome::Gap => break,
                            Outcome::WrongScope => return Err("INVALID_RESPONSE"),
                            Outcome::Apply if !apply(&message) => break,
                            Outcome::Apply => {
                                revisions.insert(message.task_id.clone(), message.revision);
                            }
                            Outcome::OlderRevision => {}
                        }
                        snapshot.cursor = message.event_id;
                    }
                    if !link(false) {
                        return Ok(());
                    }
                    failures = if snapshot.cursor > previous {
                        0
                    } else {
                        failures + 1
                    };
                    if failures == 2 && !cancelled() {
                        snapshot = self.snapshot(project, session)?;
                        if !install(&snapshot) {
                            return Err("SNAPSHOT_NOT_INSTALLED");
                        }
                        revisions.clear();
                    }
                }
                Ok(_) => return Err("CORE_REQUEST_REJECTED"),
                Err(_) => {
                    if !link(false) {
                        return Ok(());
                    }
                    failures += 1;
                }
            }
            if failures >= 4 && !cancelled() {
                return Err("CONNECTION_INTERRUPTED");
            }
        }
        Ok(())
    }
}

#[derive(Deserialize, Debug)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct SessionSnapshot {
    pub core_instance_id: String,
    pub stream_id: String,
    pub cursor: u64,
    pub session: Value,
    pub tasks: Vec<Value>,
}

#[derive(Deserialize, Debug)]
#[serde(rename_all = "camelCase")]
pub struct SessionEvent {
    pub core_instance_id: String,
    pub stream_id: String,
    pub project_id: String,
    pub session_id: String,
    pub task_id: String,
    pub event_id: u64,
    pub revision: u64,
    #[serde(rename = "type")]
    pub event_type: String,
}

enum Outcome {
    Duplicate,
    Gap,
    WrongScope,
    Apply,
    OlderRevision,
}

fn outcome(
    event: &SessionEvent,
    snapshot: &SessionSnapshot,
    project: &str,
    session: &str,
    revisions: &HashMap<String, u64>,
) -> Outcome {
    if event.core_instance_id != snapshot.core_instance_id
        || event.stream_id != snapshot.stream_id
        || event.project_id != project
        || event.session_id != session
        || event.event_id == 0
        || event.task_id.is_empty()
        || event.event_type.is_empty()
    {
        return Outcome::WrongScope;
    }
    if event.event_id <= snapshot.cursor {
        return Outcome::Duplicate;
    }
    if snapshot.cursor.checked_add(1) != Some(event.event_id) {
        return Outcome::Gap;
    }
    if revisions
        .get(&event.task_id)
        .is_some_and(|revision| event.revision <= *revision)
    {
        return Outcome::OlderRevision;
    }
    Outcome::Apply
}

#[derive(Default)]
struct Frame {
    id: Option<u64>,
    data: Option<String>,
}

impl Frame {
    fn line(&mut self, line: &str) -> Result<Option<SessionEvent>, &'static str> {
        if line.starts_with(':') {
            return Ok(None);
        }
        if line.is_empty() {
            let (id, data) = (self.id.take(), self.data.take());
            return match (id, data) {
                (None, None) => Ok(None),
                (Some(id), Some(data)) => {
                    let event: SessionEvent =
                        serde_json::from_str(&data).map_err(|_| "INVALID_RESPONSE")?;
                    if event.event_id != id {
                        return Err("INVALID_RESPONSE");
                    }
                    Ok(Some(event))
                }
                _ => Err("INVALID_RESPONSE"),
            };
        }
        if let Some(value) = line.strip_prefix("id: ").filter(|_| self.id.is_none()) {
            self.id = Some(value.parse().map_err(|_| "INVALID_RESPONSE")?);
        } else if let Some(value) = line.strip_prefix("data: ").filter(|_| self.data.is_none()) {
            self.data = Some(value.to_owned());
        } else {
            return Err("INVALID_RESPONSE");
        }
        Ok(None)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{
        cell::{Cell, RefCell},
        io::Write,
        process::{Command, Stdio},
    };

    #[test]
    fn follows_real_java_stream_across_cursor_reset_when_fixture_is_available() {
        let Ok(classpath) = std::env::var("KNOWRIFT_TEST_CORE_CLASSPATH") else {
            println!("Java fixture absent. Run scripts/check.ps1 for cross-process coverage.");
            return;
        };
        let mut java = Command::new("java.exe")
            .args([
                "-cp",
                &classpath,
                "app.knowrift.transport.CoreTransportFixture",
            ])
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .spawn()
            .unwrap();
        let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            let mut port = String::new();
            BufReader::new(java.stdout.take().unwrap())
                .read_line(&mut port)
                .unwrap();
            let client = CoreClient::new(
                port.trim().parse().unwrap(),
                "fixture".into(),
                "fixture-token".into(),
            )
            .unwrap();
            let control = RefCell::new(java.stdin.take().unwrap());
            let installs = Cell::new(0);
            let applied = RefCell::new(Vec::new());
            let write = |bytes: &[u8]| {
                let mut input = control.borrow_mut();
                input.write_all(bytes).unwrap();
                input.flush().unwrap();
            };
            // Start from cursor 0, advance the server beyond retention, then install the fresh snapshot.
            client
                .follow_session(
                    "P",
                    "S",
                    |snapshot| {
                        installs.set(installs.get() + 1);
                        if snapshot.cursor == 0 {
                            write(b"ppp");
                            let deadline = std::time::Instant::now() + Duration::from_secs(3);
                            while client.snapshot("P", "S").unwrap().cursor < 3 {
                                assert!(std::time::Instant::now() < deadline);
                                std::thread::sleep(Duration::from_millis(10));
                            }
                        } else {
                            assert_eq!(snapshot.cursor, 3);
                            write(b"p");
                        }
                        true
                    },
                    |event| {
                        applied.borrow_mut().push(event.event_id);
                        true
                    },
                    || !applied.borrow().is_empty(),
                    |_| true,
                )
                .unwrap();
            assert_eq!(installs.get(), 2);
            assert_eq!(*applied.borrow(), vec![4]);
        }));
        let _ = java.kill();
        let _ = java.wait();
        result.unwrap();
    }

    #[test]
    fn only_matching_contiguous_events_advance() {
        let snapshot = SessionSnapshot {
            core_instance_id: "core".into(),
            stream_id: "stream".into(),
            cursor: 1,
            session: Value::Null,
            tasks: vec![],
        };
        let mut frame = Frame::default();
        assert!(frame.line(": ping").unwrap().is_none());
        frame.line("id: 2").unwrap();
        frame.line(r#"data: {"coreInstanceId":"core","streamId":"stream","projectId":"P","sessionId":"S","taskId":"T","eventId":2,"revision":1,"type":"Updated"}"#).unwrap();
        let mut event = frame.line("").unwrap().unwrap();
        let revisions = HashMap::new();
        assert!(matches!(
            outcome(&event, &snapshot, "P", "S", &revisions),
            Outcome::Apply
        ));
        assert!(matches!(
            outcome(
                &event,
                &snapshot,
                "P",
                "S",
                &HashMap::from([("T".into(), 1)])
            ),
            Outcome::OlderRevision
        ));
        event.event_id = 1;
        assert!(matches!(
            outcome(&event, &snapshot, "P", "S", &revisions),
            Outcome::Duplicate
        ));
        event.event_id = 3;
        assert!(matches!(
            outcome(&event, &snapshot, "P", "S", &revisions),
            Outcome::Gap
        ));
        assert!(matches!(
            outcome(&event, &snapshot, "Q", "S", &revisions),
            Outcome::WrongScope
        ));
    }

    fn read_request(stream: &mut std::net::TcpStream) -> String {
        let mut bytes = Vec::new();
        let mut byte = [0u8; 1];
        while !bytes.ends_with(b"\r\n\r\n") {
            match stream.read(&mut byte) {
                Ok(0) | Err(_) => break,
                Ok(_) => bytes.push(byte[0]),
            }
        }
        String::from_utf8_lossy(&bytes).into_owned()
    }

    fn request_header(request: &str, name: &str) -> String {
        request
            .lines()
            .skip(1)
            .find_map(|line| {
                let (key, value) = line.split_once(':')?;
                key.trim()
                    .eq_ignore_ascii_case(name)
                    .then(|| value.trim().to_owned())
            })
            .unwrap_or_default()
    }

    fn respond_snapshot(stream: &mut std::net::TcpStream, request: &str) {
        let id = request_header(request, "x-request-id");
        let body = format!(
            r#"{{"requestId":"{id}","success":true,"data":{{"coreInstanceId":"core","streamId":"stream","cursor":0,"session":{{"sessionId":"S"}},"tasks":[]}}}}"#
        );
        let reply = format!(
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
            body.len(),
            body
        );
        stream.write_all(reply.as_bytes()).unwrap();
        stream.flush().unwrap();
    }

    #[test]
    fn follow_session_exits_and_reports_link_off_when_check_is_paused() {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let server = std::thread::spawn(move || {
            let (mut socket, _) = listener.accept().unwrap();
            let request = read_request(&mut socket);
            assert!(request.starts_with("GET /v1/sessions/S?projectId=P "), "{request}");
            respond_snapshot(&mut socket, &request);
            drop(socket);

            let (mut socket, _) = listener.accept().unwrap();
            let request = read_request(&mut socket);
            assert!(request.starts_with("GET /v1/events?"), "{request}");
            socket
                .write_all(
                    b"HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: keep-alive\r\n\r\n",
                )
                .unwrap();
            socket
                .write_all(
                    b"id: 1\ndata: {\"coreInstanceId\":\"core\",\"streamId\":\"stream\",\"projectId\":\"P\",\"sessionId\":\"S\",\"taskId\":\"T\",\"eventId\":1,\"revision\":1,\"type\":\"Updated\"}\n\n",
                )
                .unwrap();
            socket.flush().unwrap();
            std::thread::sleep(Duration::from_millis(150));
        });

        let client = CoreClient::new(port, "core".into(), "token".into()).unwrap();
        let cancelled = Cell::new(false);
        let installs = Cell::new(0);
        let applied = RefCell::new(Vec::new());
        let links = RefCell::new(Vec::new());
        client
            .follow_session(
                "P",
                "S",
                |_| {
                    installs.set(installs.get() + 1);
                    true
                },
                |event| {
                    applied.borrow_mut().push(event.event_id);
                    cancelled.set(true);
                    true
                },
                || cancelled.get(),
                |online| {
                    links.borrow_mut().push(online);
                    online
                },
            )
            .unwrap();
        server.join().unwrap();
        assert_eq!(installs.get(), 1);
        assert_eq!(*applied.borrow(), vec![1]);
        assert_eq!(*links.borrow(), vec![true, false]);
        assert!(cancelled.get());
    }

    #[test]
    fn follow_session_skips_the_stream_when_already_cancelled() {
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let server = std::thread::spawn(move || {
            let (mut socket, _) = listener.accept().unwrap();
            let request = read_request(&mut socket);
            assert!(request.starts_with("GET /v1/sessions/S?projectId=P "), "{request}");
            respond_snapshot(&mut socket, &request);
            drop(socket);
            listener.set_nonblocking(true).unwrap();
            std::thread::sleep(Duration::from_millis(120));
            assert!(
                listener.accept().is_err(),
                "cancelled follow must not open the event stream"
            );
        });
        let client = CoreClient::new(port, "core".into(), "token".into()).unwrap();
        let installed = Cell::new(false);
        let links = Cell::new(0);
        client
            .follow_session(
                "P",
                "S",
                |_| {
                    installed.set(true);
                    true
                },
                |_| panic!("cancelled follow must not apply events"),
                || true,
                |_| {
                    links.set(links.get() + 1);
                    true
                },
            )
            .unwrap();
        server.join().unwrap();
        assert!(installed.get());
        assert_eq!(links.get(), 0);
    }
}
