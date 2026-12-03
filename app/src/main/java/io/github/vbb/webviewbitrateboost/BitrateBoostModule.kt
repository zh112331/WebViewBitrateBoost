package io.github.vbb.webviewbitrateboost

import android.app.Application
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.util.Log
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Method
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class BitrateBoostModule : XposedModule() {

    companion object {
        private const val TAG = "WebViewBitrateBoost"
        // 300 Mbps floor (Kbps) when connected, avoiding conservative 360p/480p ABR ramp-up.
        private const val MIN_DOWNSTREAM_KBPS = 300_000

        private val SKIP_PROCESS_SUFFIXES = arrayOf(
            ":push",
            ":pushservice",
            ":channel",
            ":crash",
            ":widget",
            ":sandboxed_process",
            ":privileged_process"
        )

        private val SKIP_PACKAGES = setOf(
            "android",
            "io.github.bilipurecdn"
        )
    }

    private val hookedMethods: MutableSet<Method> =
        Collections.newSetFromMap(ConcurrentHashMap())
    private val warmupScheduled = AtomicBoolean(false)
    private val nativeLoaded = AtomicBoolean(false)

    @Volatile
    private var currentPackageName: String = ""

    @Volatile
    private var webrtcMode: WebRtcPolicy.Mode = WebRtcPolicy.Mode.VIDEO_DOMAINS_ONLY

    @Volatile
    private var earlyScript: String = BitrateShimJs.buildEarlyScript(WebRtcPolicy.Mode.VIDEO_DOMAINS_ONLY)

    override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        val proc = param.processName
        if (SKIP_PROCESS_SUFFIXES.any { proc.endsWith(it) || proc.contains("$it:") }) {
            detach()
            return
        }
        log(Log.INFO, TAG, "Loaded in process=$proc")
    }

    override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        if (!param.isFirstPackage || param.packageName in SKIP_PACKAGES) return
        currentPackageName = param.packageName
        webrtcMode = WebRtcPolicy.modeFor(param.packageName)
        earlyScript = BitrateShimJs.buildEarlyScript(webrtcMode)
        log(Log.INFO, TAG, "Active pkg=$currentPackageName webrtcMode=${webrtcMode.jsValue}")

        // Load Rust native hook library (gracefully skipped if built without jniLibs).
        if (nativeLoaded.compareAndSet(false, true)) {
            runCatching {
                System.loadLibrary("vbb_native")
                log(Log.INFO, TAG, "Loaded Rust native hook libvbb_native.so")
            }.onFailure { t ->
                log(Log.INFO, TAG, "libvbb_native.so not loaded (Java-only fallback): ${t.message}")
            }
        }

        hookNetworkLayer()
        NativeVideoBoosterHook.install(this, param.classLoader, currentPackageName, hookedMethods) { msg ->
            log(Log.INFO, TAG, msg)
        }

        // Edge Android infinite-flicker mitigation.
        if (currentPackageName in EdgeFlickerFixHook.EDGE_PACKAGES) {
            EdgeFlickerFixHook.install(this, hookedMethods) { msg ->
                log(Log.INFO, TAG, msg)
            }
        }

        // Never initialize System WebView inside standalone Chromium browsers (Edge/Chrome/Kiwi):
        // loading a second Chromium binary into a Chromium browser process causes GPU/Surface instability.
        if (currentPackageName !in EdgeFlickerFixHook.STANDALONE_CHROMIUM_BROWSERS) {
            hookApplicationWarmup()
            hookWebViewLayer()
        }
    }

    private fun hookApplicationWarmup() {
        runCatching {
            val onCreateMethod = Application::class.java.getDeclaredMethod("onCreate")
            if (!hookedMethods.add(onCreateMethod)) return
            hook(onCreateMethod)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val result = chain.proceed()
                    val app = chain.thisObject as? Application
                    if (app != null && warmupScheduled.compareAndSet(false, true)) {
                        WebViewModernAccelerator.startAsyncWarmup(app, currentPackageName) { msg ->
                            log(Log.INFO, TAG, msg)
                        }
                    }
                    result
                }
        }.onFailure { t ->
            log(Log.WARN, TAG, "Failed to hook Application.onCreate for async WebView startup", t)
        }
    }

    private fun hookNetworkLayer() {
        runCatching {
            val meteredMethod = ConnectivityManager::class.java
                .getDeclaredMethod("isActiveNetworkMetered")
            if (hookedMethods.add(meteredMethod)) {
                hook(meteredMethod)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { false }
            }
        }.onFailure { t ->
            log(Log.WARN, TAG, "Failed to hook isActiveNetworkMetered", t)
        }

        runCatching {
            val bwMethod = NetworkCapabilities::class.java
                .getDeclaredMethod("getLinkDownstreamBandwidthKbps")
            if (hookedMethods.add(bwMethod)) {
                hook(bwMethod)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val current = chain.proceed() as? Int ?: return@intercept null
                        if (current in 1 until MIN_DOWNSTREAM_KBPS) MIN_DOWNSTREAM_KBPS else current
                    }
            }
        }.onFailure { t ->
            log(Log.WARN, TAG, "Failed to hook getLinkDownstreamBandwidthKbps", t)
        }
    }

    private fun hookWebViewLayer() {
        hookWebViewClientClass(WebViewClient::class.java)

        if (webrtcMode == WebRtcPolicy.Mode.STRICT_BLOCK) {
            hookWebChromeClientClass(WebChromeClient::class.java)
            runCatching {
                val setChromeMethod = WebView::class.java
                    .getDeclaredMethod("setWebChromeClient", WebChromeClient::class.java)
                if (hookedMethods.add(setChromeMethod)) {
                    hook(setChromeMethod)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val client = chain.args.getOrNull(0) as? WebChromeClient
                            if (client != null) {
                                hookWebChromeClientClass(client.javaClass)
                            }
                            chain.proceed()
                        }
                }
            }.onFailure { t ->
                log(Log.WARN, TAG, "Failed to hook WebView.setWebChromeClient", t)
            }
        }

        runCatching {
            val setClientMethod = WebView::class.java
                .getDeclaredMethod("setWebViewClient", WebViewClient::class.java)
            if (hookedMethods.add(setClientMethod)) {
                hook(setClientMethod)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val client = chain.args.getOrNull(0) as? WebViewClient
                        if (client != null) {
                            hookWebViewClientClass(client.javaClass)
                        }
                        chain.proceed()
                    }
            }
        }.onFailure { t ->
            log(Log.WARN, TAG, "Failed to hook WebView.setWebViewClient", t)
        }

        // Only strip Save-Data on external HTTP(S) URLs; never touch Referer/User-Agent or loopback.
        runCatching {
            val loadUrlMethod = WebView::class.java
                .getDeclaredMethod("loadUrl", String::class.java, Map::class.java)
            if (hookedMethods.add(loadUrlMethod)) {
                hook(loadUrlMethod)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val args = chain.args
                        val url = args.getOrNull(0) as? String
                        @Suppress("UNCHECKED_CAST")
                        val headers = args.getOrNull(1) as? Map<String, String>
                        if (isExternalHttpUrl(url) &&
                            headers != null &&
                            headers.keys.any { it.equals("Save-Data", ignoreCase = true) }
                        ) {
                            val filtered = headers.filterKeys { !it.equals("Save-Data", ignoreCase = true) }
                            chain.proceed(arrayOf(url, filtered))
                        } else {
                            chain.proceed()
                        }
                    }
            }
        }.onFailure { t ->
            log(Log.WARN, TAG, "Failed to hook WebView.loadUrl(headers)", t)
        }

        runCatching {
            val getSettingsMethod = WebView::class.java.getDeclaredMethod("getSettings")
            if (hookedMethods.add(getSettingsMethod)) {
                hook(getSettingsMethod)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val settings = chain.proceed() as? WebSettings
                        if (settings != null) {
                            runCatching {
                                if (settings.cacheMode == WebSettings.LOAD_CACHE_ONLY) {
                                    settings.cacheMode = WebSettings.LOAD_DEFAULT
                                }
                                settings.domStorageEnabled = true
                                settings.offscreenPreRaster = true
                                WebViewModernAccelerator.applyModernSettings(settings, currentPackageName)
                            }
                        }
                        settings
                    }
            }
        }.onFailure { t ->
            log(Log.WARN, TAG, "Failed to hook WebView.getSettings", t)
        }
    }

    private fun hookWebChromeClientClass(clientClass: Class<*>) {
        runCatching {
            val onPerm = clientClass.getMethod("onPermissionRequest", PermissionRequest::class.java)
            if (!hookedMethods.add(onPerm)) return
            hook(onPerm)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val req = chain.args.getOrNull(0) as? PermissionRequest
                    val resources = req?.resources
                    val isRtcCapture = resources != null && resources.any {
                        it == PermissionRequest.RESOURCE_AUDIO_CAPTURE ||
                            it == PermissionRequest.RESOURCE_VIDEO_CAPTURE
                    }
                    if (isRtcCapture) {
                        runCatching { req.deny() }
                        null
                    } else {
                        chain.proceed()
                    }
                }
        }
    }

    private fun hookWebViewClientClass(clientClass: Class<*>) {
        runCatching {
            val shouldIntercept = clientClass.getMethod(
                "shouldInterceptRequest",
                WebView::class.java,
                WebResourceRequest::class.java
            )
            if (hookedMethods.add(shouldIntercept)) {
                hook(shouldIntercept)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val req = chain.args.getOrNull(1) as? WebResourceRequest
                        if (ResourceFastPath.shouldShortCircuit(req)) {
                            ResourceFastPath.emptyResponse()
                        } else {
                            chain.proceed()
                        }
                    }
            }
        }

        runCatching {
            val onPageStarted = clientClass.getMethod(
                "onPageStarted",
                WebView::class.java,
                String::class.java,
                Bitmap::class.java
            )
            if (hookedMethods.add(onPageStarted)) {
                hook(onPageStarted)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val result = chain.proceed()
                        val view = chain.args.getOrNull(0) as? WebView
                        val url = chain.args.getOrNull(1) as? String
                        if (view != null && isExternalHttpUrl(url)) {
                            runCatching {
                                view.evaluateJavascript(earlyScript, null)
                            }
                        }
                        result
                    }
            }
        }

        runCatching {
            val onPageFinished = clientClass.getMethod(
                "onPageFinished",
                WebView::class.java,
                String::class.java
            )
            if (hookedMethods.add(onPageFinished)) {
                hook(onPageFinished)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val result = chain.proceed()
                        val view = chain.args.getOrNull(0) as? WebView
                        val url = chain.args.getOrNull(1) as? String
                        if (view != null && isExternalHttpUrl(url)) {
                            runCatching {
                                view.evaluateJavascript(earlyScript, null)
                                view.evaluateJavascript(BitrateShimJs.PAGE_SCRIPT, null)
                            }
                        }
                        result
                    }
            }
        }
    }

    private fun isExternalHttpUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull() ?: return false
        return host != "127.0.0.1" && host != "localhost" && host != "::1" && host != "[::1]"
    }
}
