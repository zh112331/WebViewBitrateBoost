package io.github.vbb.webviewbitrateboost

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method

/**
 * Deep native video optimizations:
 * 1. Prioritizes hardware-accelerated video decoders in MediaCodecList.getCodecInfos()
 *    to prevent software-decode frame drops that trigger ABR bitrate downgrades.
 * 2. Tunes ExoPlayer / Media3 DefaultBandwidthMeter initial bitrate estimates when present.
 * Strictly avoids touching Bilibili IjkMediaPlayer/IjkMediaAsset so BiliPureCDN runs conflict-free.
 */
object NativeVideoBoosterHook {

    private const val INITIAL_BITRATE_BPS = 50_000_000L

    private val BILIBILI_PACKAGES = setOf("tv.danmaku.bili", "com.bilibili.app.in")

    private val BANDWIDTH_METER_BUILDERS = arrayOf(
        "androidx.media3.exoplayer.upstream.DefaultBandwidthMeter\$Builder",
        "com.google.android.exoplayer2.upstream.DefaultBandwidthMeter\$Builder"
    )

    fun install(
        module: XposedModule,
        classLoader: ClassLoader,
        packageName: String,
        hookedMethods: MutableSet<Method>,
        onLog: (String) -> Unit
    ) {
        hookHardwareCodecPriority(module, hookedMethods, onLog)

        // Do not touch Bilibili's player internals; BiliPureCDN owns Bilibili native playback.
        if (packageName !in BILIBILI_PACKAGES) {
            hookExoPlayerBandwidthMeter(module, classLoader, hookedMethods, onLog)
        }
    }

    private fun hookHardwareCodecPriority(
        module: XposedModule,
        hookedMethods: MutableSet<Method>,
        onLog: (String) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        runCatching {
            val m = MediaCodecList::class.java.getDeclaredMethod("getCodecInfos")
            if (!hookedMethods.add(m)) return
            module.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept { chain ->
                    val raw = chain.proceed() as? Array<MediaCodecInfo> ?: return@intercept null
                    if (raw.size <= 1) return@intercept raw
                    // Stable partition: hardware video decoders first, then everything else in original order.
                    val hwVideo = ArrayList<MediaCodecInfo>(raw.size)
                    val others = ArrayList<MediaCodecInfo>(raw.size)
                    for (info in raw) {
                        val isHwVideoDecoder = !info.isEncoder &&
                            info.isHardwareAccelerated &&
                            !info.isSoftwareOnly &&
                            info.supportedTypes.any { it.startsWith("video/", ignoreCase = true) }
                        if (isHwVideoDecoder) hwVideo.add(info) else others.add(info)
                    }
                    if (hwVideo.isEmpty()) return@intercept raw
                    hwVideo.addAll(others)
                    hwVideo.toTypedArray()
                }
            onLog("Hardware MediaCodecList priority hook installed")
        }
    }

    private fun hookExoPlayerBandwidthMeter(
        module: XposedModule,
        classLoader: ClassLoader,
        hookedMethods: MutableSet<Method>,
        onLog: (String) -> Unit
    ) {
        for (clsName in BANDWIDTH_METER_BUILDERS) {
            runCatching {
                val cls = classLoader.loadClass(clsName)
                val setInit = cls.getDeclaredMethod(
                    "setInitialBitrateEstimate",
                    Long::class.javaPrimitiveType
                )
                if (hookedMethods.add(setInit)) {
                    module.hook(setInit)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val requested = chain.args.getOrNull(0) as? Long ?: 0L
                            if (requested in 1L until INITIAL_BITRATE_BPS) {
                                chain.proceed(arrayOf(INITIAL_BITRATE_BPS))
                            } else {
                                chain.proceed()
                            }
                        }
                    onLog("ExoPlayer/Media3 initial bitrate boost hooked ($clsName)")
                }
            }
        }
    }
}
