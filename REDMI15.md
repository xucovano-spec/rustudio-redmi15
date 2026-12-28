# Gemini Studio — Xiaomi Redmi 15 Edition (Rustudio Fork)

Custom ultra-light build of [rustudio-org/rustudio](https://github.com/rustudio-org/rustudio) tuned exclusively for **Xiaomi Redmi 15** hardware with the **Gemini Signature Palette** and **Animated New Year 2027 Theme**.

## Redmi 15 Hardware Targets Applied

| Area | Redmi 15 4G (Baseline) | Redmi 15 5G (Upper Target) | Optimization Applied |
| --- | --- | --- | --- |
| **SoC / CPU** | Snapdragon 685 (4x A73 + 4x A53) | Snapdragon 6s Gen 3 (2x A78 + 6x A55) | `[profile.release-android]` uses `opt-level = "s"`, `lto = "thin"`, `strip = "symbols"` for smaller I-cache/APK footprint |
| **GPU & API** | Adreno 610 | Adreno 619 | Defaults to **OpenGL ES 3.2** (`WGPU_BACKEND=gl`, `glEsVersion=0x00030002`) for driver stability; Vulkan 1.1 optional |
| **RAM Ceiling** | 4/6/8 GB LPDDR4X (~1.5–2 GB free) | 4/6/8 GB LPDDR4X | `largeHeap="false"`, `RUSTUDIO_PERF_DETAIL=low`, `RUSTUDIO_PERF_GRASS=off`, `RUSTUDIO_PERF_SSAO=off`, `RUSTUDIO_PERF_BLOOM=off` (strictly < 1.2 GB) |
| **Display** | 6.9" IPS LCD 1080×2340 (19.5:9) | 6.9" IPS LCD 1080×2340 (19.5:9) | `RUSTUDIO_PERF_RESOLUTION=75` (~720p internal render scale), punch-hole safe-area (`SHORT_EDGES`) |
| **Refresh Rate** | 144 Hz AdaptiveSync (capped by HyperOS) | 144 Hz AdaptiveSync | Locked to **60 Hz** (`preferredRefreshRate = 60.0f`), `fifo` vsync pacing, **30 FPS** hot fallback |
| **Sensors** | Accelerometer, Compass (**No Gyroscope**) | No Gyroscope | `android.hardware.sensor.gyroscope` explicitly `required="false"`; touch-first input |
| **Audio** | Single mono bottom speaker, no 3.5mm | Single mono speaker | Clear visual cues paired with audio; low-power sound defaults |
| **OS** | Android 15 (HyperOS 2/3) | Android 15 (HyperOS 2/3) | `minSdkVersion="34"`, `targetSdkVersion="35"`, `API_LEVEL=34` |
| **Theme** | — | — | Gemini Dark (`#080B14`, `#4285F4`, `#9B72CB`, `#D96570`) + Animated New Year 2027 garland fairy lights, ambient snow, and `✦ Gemini Studio · 2027 · Redmi 15` watermark (zero per-frame heap allocations!) |

## Universal Remote MCP Bridge
- **Live Cloud Run MCP:** `https://universal-3d-mcp-852540749475.europe-west2.run.app/mcp`
- **ChatGPT OpenAPI 3.1:** `https://universal-3d-mcp-852540749475.europe-west2.run.app/openapi.json`
- **Prebuilt Blender Android (`dshawshank/APP-android_arm64` v0.0.5):** https://github.com/dshawshank/APP-android_arm64/releases/tag/v0.0.5

## Building the APK
Triggered via **Actions → Android APK → Run workflow (`arm64-v8a`)**.
