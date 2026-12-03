package io.github.vbb.webviewbitrateboost

import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream

/** Per-app WebRTC control policy. */
object WebRtcPolicy {

    enum class Mode(val jsValue: String) {
        STRICT_BLOCK("strict"),
        VIDEO_DOMAINS_ONLY("video_domains"),
        ALLOW("allow")
    }

    val STRICT_BLOCK_PACKAGES: Set<String> = setOf(
        "tv.danmaku.bili",
        "com.bilibili.app.in",
        "com.google.android.youtube",
        "com.ss.android.ugc.aweme",
        "com.smile.gifmaker",
        "com.qiyi.video",
        "com.tencent.qqlive",
        "com.youku.phone",
        "com.zhihu.android",
        "com.sina.weibo",
        "com.xingin.xhs",
        "com.reddit.frontpage",
        "com.twitter.android"
    )

    val NEVER_BLOCK_PACKAGES: Set<String> = setOf(
        "com.tencent.mm",
        "com.tencent.mobileqq",
        "org.telegram.messenger",
        "com.discord",
        "us.zoom.videomeetings",
        "com.tencent.wemeet.app",
        "com.microsoft.teams",
        "com.ss.android.lark",
        "com.alibaba.android.rimet",
        "com.whatsapp",
        "com.google.android.apps.tachyon"
    )

    fun modeFor(packageName: String): Mode = when (packageName) {
        in NEVER_BLOCK_PACKAGES -> Mode.ALLOW
        in STRICT_BLOCK_PACKAGES -> Mode.STRICT_BLOCK
        else -> Mode.VIDEO_DOMAINS_ONLY
    }
}

/** Short-circuits known analytics/ad subresources with an instant 204 response. */
object ResourceFastPath {

    private val BLOCKED_EXACT: Set<String> = setOf(
        "data.bilibili.com",
        "cm.bilibili.com",
        "www.google-analytics.com",
        "ssl.google-analytics.com",
        "www.googletagmanager.com",
        "hm.baidu.com",
        "stats.g.doubleclick.net"
    )

    private val BLOCKED_SUFFIXES: Array<String> = arrayOf(
        ".doubleclick.net",
        ".googlesyndication.com",
        ".googleadservices.com",
        ".google-analytics.com",
        ".cnzz.com",
        ".umeng.com",
        ".umengcloud.com",
        ".pangolin-sdk-toutiao.com",
        ".snssdk.com",
        ".sentry.io"
    )

    private val PROTECTED_SUFFIXES: Array<String> = arrayOf(
        "bilivideo.com",
        "hdslb.com",
        "api.bilibili.com",
        "passport.bilibili.com",
        "googlevideo.com",
        "ytimg.com",
        "ggpht.com",
        "accounts.google.com",
        "recaptcha.net",
        "geetest.com",
        "hcaptcha.com"
    )

    fun shouldShortCircuit(request: WebResourceRequest?): Boolean {
        if (request == null || request.isForMainFrame) return false
        val uri: Uri = request.url ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host?.lowercase() ?: return false
        if (host.isEmpty() || host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "[::1]") {
            return false
        }
        if (PROTECTED_SUFFIXES.any { host == it || host.endsWith(".$it") }) return false
        if (host in BLOCKED_EXACT) return true
        return BLOCKED_SUFFIXES.any { host.endsWith(it) || host == it.substring(1) }
    }

    fun emptyResponse(): WebResourceResponse = WebResourceResponse(
        "text/plain",
        "utf-8",
        204,
        "No Content",
        mapOf("Cache-Control" to "max-age=3600"),
        ByteArrayInputStream(ByteArray(0))
    )
}

/** Loads readable JS shims directly from module classpath resources (zero build step). */
object BitrateShimJs {

    private val EARLY_BODY: String by lazy { loadResource("vbb_early.js") }
    val PAGE_SCRIPT: String by lazy { loadResource("vbb_page.js") }

    fun buildEarlyScript(mode: WebRtcPolicy.Mode): String {
        val body = EARLY_BODY
        if (body.isEmpty()) return ""
        return "window.__VBB_WEBRTC_MODE__=\"${mode.jsValue}\";\n$body"
    }

    private fun loadResource(name: String): String =
        runCatching {
            BitrateShimJs::class.java.classLoader
                ?.getResourceAsStream(name)
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }
                .orEmpty()
        }.getOrDefault("")
}
