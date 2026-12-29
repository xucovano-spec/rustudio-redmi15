//! Shared library (`cdylib`) entry point for the Android `.apk` bundle (`tools/android/`).
//!
//! `android-activity`'s `native-activity` backend exports `ANativeActivity_onCreate`,
//! spawns the Rust thread, and calls `android_main(app)`. We initialize the JNI
//! bridge (`rustudio_core::android_ffi`), diagnostic logging (teed to both
//! `logcat` and external `Logs/`), and early-release telemetry before handing
//! `app` to `rustudio::run_android`.

#![cfg(target_os = "android")]

use std::path::PathBuf;

use android_activity::AndroidApp;

#[global_allocator]
static ALLOC: rustudio_core::profiler::alloc::CountingAlloc =
    rustudio_core::profiler::alloc::CountingAlloc;

#[no_mangle]
pub fn android_main(app: AndroidApp) {
    rustudio_core::profiler::alloc::CountingAlloc::mark_installed();
    rustudio_core::profiler::set_build(option_env!("RUSTUDIO_GIT_SHA").unwrap_or(""));

    let files_dir = app
        .internal_data_path()
        .unwrap_or_else(|| PathBuf::from("/data/local/tmp/rustudio"));
    let cache_dir = files_dir
        .parent()
        .map(|p| p.join("cache"))
        .unwrap_or_else(|| files_dir.join("cache"));
    let resource_dir = files_dir.join("resources");

    let _ = std::fs::create_dir_all(&files_dir);
    let _ = std::fs::create_dir_all(&cache_dir);

    // Ensure `HOME` / XDG fallbacks point to app-private writable storage.
    // SAFETY: called once on the single startup thread before worker threads spawn.
    unsafe {
        std::env::set_var("HOME", &files_dir);
        std::env::set_var("TMPDIR", &cache_dir);
    }

    // SAFETY: `vm_as_ptr` and `activity_as_ptr` are valid for the lifetime of `AndroidApp`.
    unsafe {
        rustudio_core::android_ffi::init(
            app.vm_as_ptr(),
            app.activity_as_ptr(),
            files_dir,
            cache_dir,
            resource_dir,
        );
    }

    // On Android 11 the x86 ARM translator aborts in vkGetPhysicalDeviceProperties2
    // on VkPhysicalDeviceSubgroupSizeControlProperties (1000225000), before
    // wgpu can return an error. Select GLES in the guest before any GPU probe.
    #[cfg(target_arch = "arm")]
    if std::env::var_os("WGPU_BACKEND").is_none()
        && rustudio_core::android_ffi::primary_abi().starts_with("x86")
    {
        // SAFETY: still on the startup thread, before spawning workers as above.
        unsafe { std::env::set_var("WGPU_BACKEND", "gl") };
    }

    // Xiaomi Redmi 15 4G (`creek`: 25062RN2DE/DA/DY/DL — Snapdragon 685 SM6225-AD, Adreno 610
    // 1-pipeline / 128-shader, 17 GB/s shared LPDDR4X, <= 400-600 MB target RAM on 4 GB HyperOS).
    // Strictly tuned for maximum FPS & zero memory-bandwidth bottlenecks on the 4G baseline.
    // Users can still override any key via environment variables or Settings.
    unsafe {
        if std::env::var_os("WGPU_BACKEND").is_none() {
            // OpenGL ES 3.2 is faster and more stable than Vulkan 1.1 on Adreno 610.
            std::env::set_var("WGPU_BACKEND", "gl");
        }
        let defaults: &[(&str, &str)] = &[
            ("RUSTUDIO_PERF_RESOLUTION", "65"),   // ~700p 3D scale (cuts 1080x2340 fillrate by ~58%)
            ("RUSTUDIO_PERF_DETAIL", "low"),      // Keep RAM <= 400-600 MB on 4 GB HyperOS
            ("RUSTUDIO_PERF_SSAO", "off"),        // Skip screen-space AO pass (17 GB/s bus)
            ("RUSTUDIO_PERF_SHADOWS", "off"),     // Skip real-time shadow maps on Adreno 610
            ("RUSTUDIO_PERF_GRASS", "off"),       // Save vertex/fillrate & VRAM
            ("RUSTUDIO_PERF_BLOOM", "off"),       // Skip HDR bloom post-process pass
            ("RUSTUDIO_PERF_FPS", "60"),          // 16.6 ms frame budget (HyperOS sweet spot)
            ("RUSTUDIO_PERF_FPS_WHEN_HOT", "30"), // Thermal fallback for heavy scenes
            ("RUSTUDIO_PERF_PRESENT", "fifo"),    // Power-efficient vsync pacing
            ("RUSTUDIO_PERF_IDLE", "pause"),      // Zero wasted idle draws
            ("RUSTUDIO_PERF_BACKGROUND", "run"),  // Keep MCP & sessions alive in background
            ("RUSTUDIO_CHRISTMAS", "1"),          // Ultra-light Festive Burgundy-Gold 2027 theme
        ];
        for (key, value) in defaults {
            if std::env::var_os(key).is_none() {
                std::env::set_var(key, value);
            }
        }
    }

    // Initialize diagnostics first so `DiagnosticLogger` owns the global logger
    // and tees every record to Android `logcat`, `Android/data/.../files/Logs/`,
    // and early-release auto-telemetry.
    rustudio_core::diagnostics::init();
    rustudio_core::android_telemetry::init(
        env!("CARGO_PKG_VERSION"),
        option_env!("RUSTUDIO_GIT_SHA").or(option_env!("RUSTUDIO_GIT")),
    );
    rustudio_core::thermal::init();

    log::info!(
        target: "rustudio::android",
        "Starting Gemini Studio — Redmi 15 Edition (GLES 3.2, 75% scale, 60 FPS cap, sid={}, test_loop={})",
        rustudio_core::android_telemetry::session_id(),
        rustudio_core::android_ffi::is_test_loop(),
    );

    match rustudio::run_android(app) {
        Ok(()) => {
            log::info!(target: "rustudio::android", "Rustudio Android exited cleanly");
            rustudio_core::android_telemetry::flush_now();
        }
        Err(error) => {
            log::error!(target: "rustudio::android", "Rustudio Android startup or event loop failed: {error}");
            rustudio_core::android_telemetry::flush_now();
            let mut body = format!("Rustudio could not start:\n\n{error}");
            if let Some(log_path) = rustudio_core::diagnostics::path() {
                body.push_str(&format!("\n\nDiagnostic log:\n{}", log_path.display()));
            }
            rustudio_core::android_ffi::alert("Rustudio failed to start", &body);
        }
    }
}

#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "C" fn Java_io_github_rippelz_rustudio_RustudioActivity_nativeMouseCapture(
    _env: *mut std::ffi::c_void,
    _class: *mut std::ffi::c_void,
    action: i32,
    dx: f32,
    dy: f32,
    button_state: i32,
    action_button: i32,
    scroll_x: f32,
    scroll_y: f32,
    abs_x: f32,
    abs_y: f32,
    is_captured: u8,
) {
    rustudio::virtual_mouse::on_mouse_capture(
        action,
        dx,
        dy,
        button_state,
        action_button,
        scroll_x,
        scroll_y,
        abs_x,
        abs_y,
        is_captured != 0,
    );
}

#[no_mangle]
pub extern "C" fn Java_io_github_rippelz_rustudio_RustudioActivity_nativeHardwareMouseDetected(
    _env: *mut std::ffi::c_void,
    _class: *mut std::ffi::c_void,
    active: u8,
) {
    rustudio::virtual_mouse::on_hardware_mouse_detected(active != 0);
}

#[no_mangle]
pub extern "C" fn Java_io_github_rippelz_rustudio_RustudioActivity_nativePointerCaptureChanged(
    _env: *mut std::ffi::c_void,
    _class: *mut std::ffi::c_void,
    has_capture: u8,
) {
    rustudio::virtual_mouse::on_pointer_capture_changed(has_capture != 0);
}

#[no_mangle]
pub extern "C" fn Java_io_github_rippelz_rustudio_RustudioActivity_nativeWindowMetrics(
    _env: *mut std::ffi::c_void,
    _class: *mut std::ffi::c_void,
    l: f32,
    t: f32,
    r: f32,
    b: f32,
    ime_h: f32,
) {
    rustudio_core::android_ffi::on_window_metrics(l, t, r, b, ime_h);
}

#[no_mangle]
pub extern "C" fn Java_io_github_rippelz_rustudio_RustudioActivity_nativeInputBlurred(
    _env: *mut std::ffi::c_void,
    _class: *mut std::ffi::c_void,
) {
    rustudio_core::android_ffi::on_input_blurred();
}

#[no_mangle]
pub extern "C" fn Java_io_github_rippelz_rustudio_RustudioActivity_nativeImeEventsDirty(
    _env: *mut std::ffi::c_void,
    _class: *mut std::ffi::c_void,
) {
    rustudio_core::android_ffi::on_ime_events_dirty();
}

#[no_mangle]
pub extern "C" fn Java_io_github_rippelz_rustudio_RustudioActivity_nativePendingOpenDirty(
    _env: *mut std::ffi::c_void,
    _class: *mut std::ffi::c_void,
) {
    rustudio_core::android_ffi::on_pending_open_dirty();
}

#[no_mangle]
pub extern "C" fn Java_io_github_rippelz_rustudio_RustudioActivity_nativeExportOutcome(
    env: *mut std::ffi::c_void,
    _class: *mut std::ffi::c_void,
    id: *mut std::ffi::c_void,
    code: i32,
    detail: *mut std::ffi::c_void,
) {
    // SAFETY: the JVM passes this thread's `JNIEnv` and valid local references.
    unsafe { rustudio_core::android_ffi::on_export_outcome(env, id, code, detail) };
}

#[no_mangle]
pub extern "C" fn Java_io_github_rippelz_rustudio_RustudioActivity_nativeHardwareKeyboardChanged(
    _env: *mut std::ffi::c_void,
    _class: *mut std::ffi::c_void,
    active: u8,
) {
    rustudio_core::android_ffi::on_hardware_keyboard_changed(active != 0);
}

#[no_mangle]
pub extern "C" fn Java_io_github_rippelz_rustudio_RustudioActivity_nativeLowMemory(
    _env: *mut std::ffi::c_void,
    _class: *mut std::ffi::c_void,
) {
    rustudio_core::android_ffi::set_low_memory(true);
}

#[no_mangle]
pub extern "C" fn Java_io_github_rippelz_rustudio_RustudioActivity_nativeHasClipboardText(
    _env: *mut std::ffi::c_void,
    _class: *mut std::ffi::c_void,
    has_text: u8,
) {
    rustudio_core::android_ffi::on_has_clipboard_text(has_text != 0);
}

#[no_mangle]
pub extern "C" fn Java_io_github_rippelz_rustudio_RustudioActivity_nativeThermalStatusChanged(
    _env: *mut std::ffi::c_void,
    _class: *mut std::ffi::c_void,
    status: i32,
) {
    rustudio_core::thermal::on_platform_status_changed(status);
}

#[no_mangle]
pub extern "C" fn Java_io_github_rippelz_rustudio_RustudioActivity_nativeDisplayRefreshHz(
    _env: *mut std::ffi::c_void,
    _class: *mut std::ffi::c_void,
    hz: f32,
) {
    rustudio_core::android_ffi::on_display_refresh_hz(hz);
}
