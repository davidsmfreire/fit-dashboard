#![cfg_attr(all(not(debug_assertions), target_os = "windows"), windows_subsystem = "windows")]

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    #[cfg(feature = "tauri-app")]
    return fit_dashboard_core_lib::run_tauri();

    #[cfg(all(feature = "web", not(feature = "tauri-app")))]
    return fit_dashboard_core_lib::run_web().await;

    #[allow(unreachable_code)]
    Ok(())
}
