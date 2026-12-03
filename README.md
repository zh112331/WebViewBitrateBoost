# WebView Bitrate Boost v3.0.0 (libxposed API 102.0.0 + AndroidX WebKit 1.18.0)

## What's New in v3.0.0
1. **Microsoft Edge Android Infinite-Flicker Fix (`EdgeFlickerFixHook.kt`)**
   - Isolates standalone Chromium browsers (`com.microsoft.emmx*`, `com.android.chrome*`, `com.kiwibrowser.browser`) from System WebView `startUpWebView` so a second Chromium engine is never loaded into Edge's process.
   - Stops LTPO 120Hz <-> 60Hz <-> 24Hz refresh-rate thrashing in `Surface.setFrameRate`, `SurfaceControl.Transaction.setFrameRate`, and `Window.setAttributes`.
   - Pairs with APatch v1.3.0 `/data/local/tmp/edge-command-line` (`--use-gl=angle --use-angle=gles --disable-features=Vulkan,DefaultANGLEVulkan,UseSkiaGraphite,AndroidSurfaceControl`).
2. **Deep Video Optimization (`NativeVideoBoosterHook.kt` + `BitrateShimJs.kt`)**
   - **HLS/DASH Manifest Low-Bitrate Stripping**: Strips sub-720p / <1.5 Mbps video tracks from `.m3u8` / `.mpd` manifests in WebView *only when* >=720p tracks exist (audio tracks untouched).
   - **Hardware Decoder Priority**: Sorts hardware-accelerated video decoders ahead of software decoders in `MediaCodecList.getCodecInfos()`.
   - **ExoPlayer / Media3 Boost**: Raises `DefaultBandwidthMeter.Builder.setInitialBitrateEstimate` floor to 50 Mbps (spares Bilibili `IjkMediaPlayer` for BiliPureCDN).
   - **Video Visibility Guard & Preload**: Keeps `document.visibilityState == 'visible'` on video domains and sets `<video preload="auto">`.
3. **WebView v158 Cold-Start, Resource Acceleration & WebRTC Policy**
   - `WebViewCompat.startUpWebView` async startup, `Profile.preferQuicFor` + `Profile.preconnect`, BFCache, embedded-app favicon suppression, `shouldInterceptRequest` 204 tracker short-circuit, and 3-tier WebRTC control.

## Build APK
```bash
gradle assembleRelease
```
