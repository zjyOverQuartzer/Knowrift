#[tauri::command]
pub fn host_version() -> &'static str {
    env!("CARGO_PKG_VERSION")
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
        assert_eq!(grant["permissions"], json!(["allow-host-version"]));
        assert!(grant.get("remote").is_none());
    }
}
