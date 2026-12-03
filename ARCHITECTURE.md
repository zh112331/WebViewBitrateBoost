# Architecture & Rollback Map (1-Page Overview)

Read this entire project in 5 minutes. Every file has one job and a clean 1-line rollback.

| File | Responsibility | How to Disable / Rollback |
| :--- | :--- | :--- |
| `BitrateBoostModule.kt` | Entrypoint (`XposedModule`, API 102): detaches satellite processes, skips `io.github.bilipurecdn`, isolates standalone Chromium browsers, wires hooks | Entry registered in `META-INF/xposed/java_init.list` |
| `EdgeFlickerFixHook.kt` | Stops Edge Android LTPO refresh-rate flicker (`Surface`/`SurfaceControl.Transaction.setFrameRate`, `Window.setAttributes`) | Delete its 3-line call in `BitrateBoostModule.onPackageReady` |
| `NativeVideoBoosterHook.kt` | Sorts hardware video decoders first in `MediaCodecList`; lifts ExoPlayer initial bitrate (spares Bilibili `IjkMediaPlayer` for BiliPureCDN) | Delete its 3-line call in `BitrateBoostModule.onPackageReady` |
| `WebViewModernAccelerator.kt` | Jetpack WebKit 1.18.0 async `startUpWebView`, `ProfileStore.getProfile(DEFAULT_PROFILE_NAME)` `preferQuicFor`/`preconnect`, BFCache, favicon suppression | Delete `hookApplicationWarmup()` / `applyModernSettings()` call |
| `WebViewFilters.kt` | `WebRtcPolicy` (3-tier app list), `ResourceFastPath` (204 tracker short-circuit), `BitrateShimJs` (loads `vbb_early.js` & `vbb_page.js`) | Edit lists directly; no codegen |
| `resources/vbb_early.js` & `vbb_page.js` | Readable ES2022 WebView shims (WebRTC block, HLS/DASH sub-720p strip, preconnect, viewport priority, YouTube/Bilibili nudges). Zero build step; tested by `node --test test/shim.test.mjs` | Edit `.js` directly; empty file = no-op |
| `rust-native/src/lib.rs` | Zero-crate Rust `cdylib` (`libvbb_native.so`): hooks `socket()` (4 MiB buffers + `TCP_NODELAY`) and `connect()` (`TCP_QUICKACK`, skips `127.0.0.1`) | Remove `native_init.list` + `System.loadLibrary` for pure-Kotlin mode |

## Local Fast Dev Loop
- Edit JS -> `node --test test/shim.test.mjs` (< 0.2s)
- Edit Rust -> `cargo test` (< 1s, zero crates)
- Edit Kotlin -> `gradle assembleDebug` (Gradle build + config cache enabled; R8 runs only on CI `assembleRelease`)
