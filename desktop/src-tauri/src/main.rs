#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

use tauri::Manager;

fn main() {
    tauri::Builder::default()
        .setup(|app| {
            if let Some(window) = app.get_webview_window("main") {
                let _ = window.set_title("SecureDrop LAN v3.0 Apex");
            }
            Ok(())
        })
        .run(tauri::generate_context!())
        .expect("error while running SecureDrop LAN desktop wrapper");
}
