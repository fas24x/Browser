use serde::{Deserialize, Serialize};
use tauri::Manager;

#[derive(Debug, Serialize, Deserialize)]
pub struct CommandResult {
    pub ok: bool,
    pub error: Option<String>,
}

/// Dispatches a JSON-encoded browser command from the frontend UI to the native
/// platform WebView tab manager (Android multi-WebView host in `MainActivity`).
#[tauri::command]
async fn browser_command(app: tauri::AppHandle, payload: String) -> Result<String, String> {
    #[cfg(target_os = "android")]
    {
        let webview = app
            .get_webview_window("main")
            .ok_or_else(|| "Main webview window not found".to_string())?;

        let (tx, rx) = std::sync::mpsc::channel::<Result<String, String>>();

        webview
            .with_webview(move |platform_webview| {
                platform_webview
                    .jni_handle()
                    .exec(move |env, activity, _webview| {
                        let result = (|| -> Result<String, String> {
                            if activity.is_null() {
                                return Err("Android Activity is not available".to_string());
                            }

                            let j_payload = env
                                .new_string(&payload)
                                .map_err(|e| format!("JNI new_string failed: {e}"))?;

                            let j_ret = env
                                .call_method(
                                    activity,
                                    "handleBrowserCommand",
                                    "(Ljava/lang/String;)Ljava/lang/String;",
                                    &[jni::objects::JValue::Object(&j_payload)],
                                )
                                .map_err(|e| {
                                    if env.exception_check().unwrap_or(false) {
                                        let _ = env.exception_clear();
                                    }
                                    format!("JNI call_method failed: {e}")
                                })?;

                            let j_str_obj = j_ret
                                .l()
                                .map_err(|e| format!("JNI return value conversion failed: {e}"))?;
                            if j_str_obj.is_null() {
                                return Ok("{\"ok\":true}".to_string());
                            }

                            let j_str = jni::objects::JString::from(j_str_obj);
                            let rust_str = env
                                .get_string(&j_str)
                                .map_err(|e| format!("JNI get_string failed: {e}"))?;
                            Ok(rust_str.to_string_lossy().into_owned())
                        })();

                        let _ = tx.send(result);
                    });
            })
            .map_err(|e| format!("with_webview failed: {e}"))?;

        let received = tauri::async_runtime::spawn_blocking(move || {
            rx.recv_timeout(std::time::Duration::from_secs(5))
                .map_err(|e| format!("Timed out waiting for Android UI thread: {e}"))?
        })
        .await
        .map_err(|e| format!("Join error: {e}"))??;

        Ok(received)
    }

    #[cfg(not(target_os = "android"))]
    {
        let _ = (&app, &payload);
        Ok(serde_json::to_string(&CommandResult {
            ok: true,
            error: None,
        })
        .unwrap_or_else(|_| "{\"ok\":true}".to_string()))
    }
}

#[tauri::command]
fn get_platform() -> &'static str {
    if cfg!(target_os = "android") {
        "android"
    } else if cfg!(target_os = "ios") {
        "ios"
    } else {
        "desktop"
    }
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .plugin(tauri_plugin_opener::init())
        .invoke_handler(tauri::generate_handler![browser_command, get_platform])
        .run(tauri::generate_context!())
        .expect("error while running tauri application");
}
