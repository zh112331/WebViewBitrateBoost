package io.github.vbb.webviewbitrateboost

import android.os.Build
import android.view.Surface
import android.view.SurfaceControl
import android.view.Window
import android.view.WindowManager
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.reflect.Method

/**
 * Mitigates infinite screen flickering on Microsoft Edge Android (Android 15-17 / LTPO displays):
 * 1. Prevents standalone Chromium browsers from loading a second System WebView engine.
 * 2. Stops LTPO 120Hz <-> 60Hz <-> 24Hz refresh-rate oscillation in Surface.setFrameRate,
 *    SurfaceControl.Transaction.setFrameRate, and Window.setAttributes.
 */
object EdgeFlickerFixHook {

    val EDGE_PACKAGES: Set<String> = setOf(
        "com.microsoft.emmx",
        "com.microsoft.emmx.beta",
        "com.microsoft.emmx.dev",
        "com.microsoft.emmx.canary"
    )

    val STANDALONE_CHROMIUM_BROWSERS: Set<String> = EDGE_PACKAGES + setOf(
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
        "com.kiwibrowser.browser",
        "com.brave.browser",
        "com.vivaldi.browser"
    )

    private const val MIN_STABLE_HZ = 60f

    fun install(
        module: XposedModule,
        hookedMethods: MutableSet<Method>,
        onLog: (String) -> Unit
    ) {
        var count = 0

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Surface.setFrameRate(float frameRate, int compatibility)
            runCatching {
                val m = Surface::class.java.getDeclaredMethod(
                    "setFrameRate",
                    Float::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
                if (hookedMethods.add(m)) {
                    module.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val rate = chain.args.getOrNull(0) as? Float ?: 0f
                            if (rate > 0f && rate < MIN_STABLE_HZ) {
                                // Drop sub-60Hz requests that trigger LTPO panel flicker loops.
                                null
                            } else {
                                chain.proceed()
                            }
                        }
                    count++
                }
            }

            // SurfaceControl.Transaction.setFrameRate(SurfaceControl, float, int)
            runCatching {
                val m = SurfaceControl.Transaction::class.java.getDeclaredMethod(
                    "setFrameRate",
                    SurfaceControl::class.java,
                    Float::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
                if (hookedMethods.add(m)) {
                    module.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val rate = chain.args.getOrNull(1) as? Float ?: 0f
                            if (rate > 0f && rate < MIN_STABLE_HZ) {
                                chain.thisObject
                            } else {
                                chain.proceed()
                            }
                        }
                    count++
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Surface.setFrameRate(float frameRate, int compatibility, int changeFrameRateStrategy)
            runCatching {
                val m = Surface::class.java.getDeclaredMethod(
                    "setFrameRate",
                    Float::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
                if (hookedMethods.add(m)) {
                    module.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val rate = chain.args.getOrNull(0) as? Float ?: 0f
                            if (rate > 0f && rate < MIN_STABLE_HZ) {
                                null
                            } else {
                                chain.proceed()
                            }
                        }
                    count++
                }
            }

            // SurfaceControl.Transaction.setFrameRate(SurfaceControl, float, int, int)
            runCatching {
                val m = SurfaceControl.Transaction::class.java.getDeclaredMethod(
                    "setFrameRate",
                    SurfaceControl::class.java,
                    Float::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
                if (hookedMethods.add(m)) {
                    module.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept { chain ->
                            val rate = chain.args.getOrNull(1) as? Float ?: 0f
                            if (rate > 0f && rate < MIN_STABLE_HZ) {
                                chain.thisObject
                            } else {
                                chain.proceed()
                            }
                        }
                    count++
                }
            }
        }

        // Stabilize Window.setAttributes against sub-60Hz preferredRefreshRate / mode oscillation.
        runCatching {
            val m = Window::class.java.getDeclaredMethod("setAttributes", WindowManager.LayoutParams::class.java)
            if (hookedMethods.add(m)) {
                module.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept { chain ->
                        val lp = chain.args.getOrNull(0) as? WindowManager.LayoutParams
                        if (lp != null) {
                            if (lp.preferredRefreshRate > 0f && lp.preferredRefreshRate < MIN_STABLE_HZ) {
                                lp.preferredRefreshRate = 0f
                            }
                            if (lp.preferredDisplayModeId != 0) {
                                lp.preferredDisplayModeId = 0
                            }
                        }
                        chain.proceed()
                    }
                count++
            }
        }

        onLog("EdgeFlickerFixHook active ($count surface/window refresh-rate guards installed)")
    }
}
