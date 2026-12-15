mod commands;

pub fn run() {
    tauri::Builder::default()
        .invoke_handler(tauri::generate_handler![commands::host_version])
        .run(tauri::generate_context!())
        .expect("Failed to start Knowrift desktop");
}
