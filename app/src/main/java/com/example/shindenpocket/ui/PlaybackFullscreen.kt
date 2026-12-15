package com.example.shindenpocket.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.shindenpocket.ImmersiveMode

internal enum class PlaybackOrientation(val label: String, val requestedOrientation: Int) {
    Auto("Automatyczna", ActivityInfo.SCREEN_ORIENTATION_FULL_USER),
    Portrait("Pionowa", ActivityInfo.SCREEN_ORIENTATION_PORTRAIT),
    Landscape("Pozioma", ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE)
}

@Composable
internal fun PlaybackWindowEffects(window: Window?, orientation: PlaybackOrientation, keepAwake: Boolean) {
    val context = LocalContext.current
    val activity = remember(context) { context.findPlaybackActivity() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    DisposableEffect(activity) {
        val previous = activity?.requestedOrientation
        onDispose { if (previous != null) activity.requestedOrientation = previous }
    }
    SideEffect {
        if (activity != null && activity.requestedOrientation != orientation.requestedOrientation) {
            activity.requestedOrientation = orientation.requestedOrientation
        }
    }

    DisposableEffect(window) {
        if (window == null) {
            onDispose { }
        } else {
            // The fullscreen dialog owns this Window; the underlying activity is not affected.
            val decor = window.decorView
            val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
                if (hasFocus) ImmersiveMode.enable(window, useCutout = true)
            }
            decor.viewTreeObserver.addOnWindowFocusChangeListener(focusListener)
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            ImmersiveMode.enable(window, useCutout = true)
            onDispose { decor.viewTreeObserver.removeOnWindowFocusChangeListener(focusListener) }
        }
    }
    DisposableEffect(window, lifecycle, keepAwake) {
        val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (window == null || !keepAwake || (window.attributes.flags and flag) == flag) {
            onDispose { }
        } else {
            val observer = LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME -> window.addFlags(flag)
                    Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_DESTROY -> window.clearFlags(flag)
                    else -> Unit
                }
            }
            lifecycle.addObserver(observer)
            onDispose {
                lifecycle.removeObserver(observer)
                window.clearFlags(flag)
            }
        }
    }
}

internal class PlaybackCustomView {
    var view by mutableStateOf<View?>(null)
        private set
    private var callback: WebChromeClient.CustomViewCallback? = null
    private var disposed = false

    fun show(newView: View, newCallback: WebChromeClient.CustomViewCallback) {
        if (disposed) {
            runCatching { newCallback.onCustomViewHidden() }
            return
        }
        if (view === newView) return
        close()
        callback = newCallback
        view = newView
    }

    fun close(notifyWeb: Boolean = true): Boolean {
        val shown = view ?: return false
        val pendingCallback = callback
        view = null
        callback = null
        (shown.parent as? ViewGroup)?.removeView(shown)
        if (notifyWeb) runCatching { pendingCallback?.onCustomViewHidden() }
        return true
    }

    fun dispose() {
        disposed = true
        close()
    }
}

@Composable
internal fun PlaybackCustomViewSurface(view: View, modifier: Modifier = Modifier) {
    AndroidView(
        modifier = modifier,
        factory = { FrameLayout(it).apply { setBackgroundColor(android.graphics.Color.BLACK) } },
        update = { container ->
            if (view.parent !== container) {
                (view.parent as? ViewGroup)?.removeView(view)
                container.removeAllViews()
                container.addView(
                    view, FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
            }
        },
        onRelease = { it.removeAllViews() }
    )
}

private fun Context.findPlaybackActivity(): Activity? {
    var context = this
    repeat(16) {
        if (context is Activity) return context as Activity
        val base = (context as? ContextWrapper)?.baseContext ?: return null
        if (base === context) return null
        context = base
    }
    return null
}
