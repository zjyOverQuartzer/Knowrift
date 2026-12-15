fn main() {
    let manifest = tauri_build::AppManifest::new().commands(&["host_version"]);
    tauri_build::try_build(tauri_build::Attributes::new().app_manifest(manifest))
        .expect("Failed to build Knowrift desktop resources");
}
