mod commands;
pub mod core;
use tauri::Manager;

pub fn run() {
    tauri::Builder::default()
        .setup(|app| {
            let exe = std::env::current_exe()?;
            let directory = app
                .path()
                .app_local_data_dir()?
                .join("workspaces")
                .join("default");
            let directory = match std::env::var_os("KNOWRIFT_DEV_WORKSPACE") {
                Some(path) if exe.with_file_name("dev-java.txt").is_file() => {
                    let path = std::path::PathBuf::from(path);
                    if !path.is_absolute() {
                        return Err(std::io::Error::other(
                            "Developer workspace path must be absolute",
                        )
                        .into());
                    }
                    path
                }
                _ => directory,
            };
            app.manage(core::Workspace::start(exe, directory));
            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            commands::host_version,
            commands::workspace_state,
            commands::retry_core,
            commands::create_project,
            commands::pick_project_folder,
            commands::project_output_folder,
            commands::project_materials,
            commands::pick_material,
            commands::read_import_task,
            commands::select_material_scope,
            commands::read_material_original,
            commands::read_file_detail,
            commands::read_markdown_images,
            commands::cancel_material_import,
            commands::read_file_parsed,
            commands::read_file_markdown_source,
            commands::open_file_source,
            commands::render_material_pdf_page,
            commands::search_materials,
            commands::start_check,
            commands::read_check,
            commands::present_check,
            commands::edit_check,
            commands::check_hint,
            commands::follow_check,
            commands::check_items,
            commands::check_clock,
            commands::retry_evaluation,
            commands::progress_check,
            commands::review_check,
            commands::retry_receipt,
            commands::list_session_history,
            commands::read_session_savepoint,
            commands::update_session_summary,
            commands::close_session_draft,
            commands::restore_session_draft,
            commands::continue_session,
            commands::read_session_operation_receipt,
            commands::submit_answer,
            commands::answer_receipt,
            commands::pending_answer,
            commands::pause_check_clock,
            commands::manage_model_profiles,
            commands::read_model_settings,
            commands::live_practice,
            commands::save_model_settings,
            commands::enable_model_probe,
            commands::test_model_connection,
            commands::read_model_probe_receipt,
        ])
        .build(tauri::generate_context!())
        .expect("Failed to start Knowrift desktop")
        .run(|app, event| {
            if matches!(event, tauri::RunEvent::Exit)
                && let Some(workspace) = app.try_state::<core::Workspace>()
            {
                workspace.stop();
            }
        });
}
