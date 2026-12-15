use super::CoreClient;
use serde_json::Value;

pub fn request(
    core: &CoreClient,
    segments: Vec<String>,
    params: Vec<(String, String)>,
    body: Option<Value>,
) -> Result<Value, String> {
    let path: Vec<&str> = segments.iter().map(String::as_str).collect();
    let query: Vec<(&str, &str)> = params
        .iter()
        .map(|(key, value)| (key.as_str(), value.as_str()))
        .collect();
    core.material_request(&path, &query, body)
}
