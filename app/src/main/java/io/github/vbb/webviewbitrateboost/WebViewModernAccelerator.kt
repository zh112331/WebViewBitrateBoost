package io.github.vbb.webviewbitrateboost

import android.app.Application
import android.webkit.WebSettings
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.WebViewOutcomeReceiver
import androidx.webkit.WebViewStartUpConfig
import androidx.webkit.WebViewStartUpResult
import androidx.webkit.WebViewStartupException
import java.util.concurrent.Executors

/**
 * Modern Android WebView (M151-M158) + Jetpack WebKit 1.18.0 startup and loading accelerator.
 * Uses official async startup, ProfileStore.getProfile(Profile.DEFAULT_PROFILE_NAME),
 * profile-level QUIC hints, profile preconnect, BFCache, and embedded-app favicon suppression.
 */
object WebViewModernAccelerator {

    // Strictly HTTPS origins verified to support HTTP/3 (avoid non-QUIC origins to prevent fallback delay).
    private val VERIFIED_QUIC_ORIGINS: Set<String> = setOf(
        "https://www.youtube.com",
        "https://m.youtube.com",
        "https://i.ytimg.com",
        "https://yt3.ggpht.com",
        "https://www.gstatic.com"
    )

    private val YOUTUBE_PRECONNECT_ORIGINS: List<String> = listOf(
        "https://m.youtube.com",
        "https://i.ytimg.com",
        "https://yt3.ggpht.com"
    )

    private val BILIBILI_PRECONNECT_ORIGINS: List<String> = listOf(
        "https://api.bilibili.com",
        "https://i0.hdslb.com",
        "https://s1.hdslb.com",
        "https://upos-sz-mirrorcos.bilivideo.com"
    )

    fun startAsyncWarmup(
        app: Application,
        packageName: String,
        onLog: (String) -> Unit
    ) {
        val executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "vbb-webview-startup").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
            }
        }
        val config = WebViewStartUpConfig.Builder(executor).build()

        runCatching {
            WebViewCompat.startUpWebView(
                app,
                config,
                object : WebViewOutcomeReceiver<WebViewStartUpResult, WebViewStartupException> {
                    override fun onResult(result: WebViewStartUpResult) {
                        executor.shutdown()
                        val uiBlocks = result.uiThreadBlockingStartUpLocations?.size ?: 0
                        onLog("Async WebView startup done (pkg=$packageName, uiBlockingSites=$uiBlocks)")
                        configureDefaultProfile(packageName)
                    }

                    override fun onError(error: WebViewStartupException) {
                        executor.shutdown()
                        onLog("Async WebView startup error: ${error.message}")
                    }
                }
            )
        }.onFailure {
            executor.shutdown()
        }
    }

    /**
     * Configures profile-level QUIC hints and preconnections on the UI thread right after startup.
     * Shared across all WebViews in the target process before the first page opens.
     */
    private fun configureDefaultProfile(packageName: String) {
        runCatching {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
            val profile = ProfileStore.getInstance().getProfile(Profile.DEFAULT_PROFILE_NAME) ?: return

            // Register HTTP/3 hints first (zero immediate traffic) so subsequent preconnects negotiate QUIC.
            if (WebViewFeature.isFeatureSupported(WebViewFeature.ADD_QUIC_HINTS_V1)) {
                runCatching {
                    profile.preferQuicFor(VERIFIED_QUIC_ORIGINS)
                }
            }

            if (WebViewFeature.isFeatureSupported(WebViewFeature.PRECONNECT)) {
                val origins = when (packageName) {
                    "com.google.android.youtube" -> YOUTUBE_PRECONNECT_ORIGINS
                    "tv.danmaku.bili", "com.bilibili.app.in" -> BILIBILI_PRECONNECT_ORIGINS
                    else -> emptyList()
                }
                for (origin in origins) {
                    runCatching { profile.preconnect(origin) }
                }
            }
        }
    }

    fun applyModernSettings(settings: WebSettings, packageName: String) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.BACK_FORWARD_CACHE)) {
            runCatching {
                WebSettingsCompat.setBackForwardCacheEnabled(settings, true)
            }
        }

        // Suppress automatic favicon downloads only in embedded video/content apps (keep intact in browsers).
        if (packageName in WebRtcPolicy.STRICT_BLOCK_PACKAGES &&
            WebViewFeature.isFeatureSupported(WebViewFeature.DOWNLOAD_FAVICONS_ENABLED)
        ) {
            runCatching {
                WebSettingsCompat.setDownloadFaviconsEnabled(settings, false)
            }
        }
    }
}
