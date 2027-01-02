package h.Hchat.hooks.items.autoreply

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.ui.miuix.VoiceForwardMiuixDialog
import h.Hchat.utils.HLog
import java.lang.ref.WeakReference
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong

internal object FriendActionPrompt {
    private const val TIMEOUT_MS = 120_000L
    private const val MAX_PENDING = 32
    private const val TAG = "[Hchat:AutoReply]"
    private val main = Handler(Looper.getMainLooper())
    private val generation = AtomicLong()
    private val pending = ArrayDeque<Request>()
    private var active: WeakReference<PromptWindow>? = null
    private val refresh = Runnable { drain() }

    fun show(
        title: String,
        summary: String,
        choices: List<String>,
        selected: Set<Int>,
        current: () -> Boolean,
        onConfirm: (Set<Int>) -> Unit
    ) {
        if (choices.isEmpty()) return
        val request = Request(title, summary, choices.map { it to "" }, selected.toSet(), current, onConfirm)
        main.post {
            if (!request.valid()) return@post
            if (pending.size >= MAX_PENDING) pending.removeFirst()
            pending.addLast(request)
            drain()
        }
    }

    fun clear() {
        generation.incrementAndGet()
        main.post(refresh)
    }

    private class Request(
        val title: String,
        val summary: String,
        val choices: List<Pair<String, String>>,
        val selected: Set<Int>,
        val current: () -> Boolean,
        val onConfirm: (Set<Int>) -> Unit
    ) {
        private val epoch = generation.get()
        private val deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS

        fun valid(): Boolean = epoch == generation.get() && SystemClock.elapsedRealtime() < deadline &&
            runCatching(current).onFailure { HLog.e("$TAG 检查好友操作状态失败", it) }.getOrDefault(false)
    }

    private fun foreground(): Activity? = WeChatApis.currentActivity()?.currentActivity()?.takeIf {
        // 微信同意成功后会先关闭权限页，部分入口还会经过好友资料中转页。
        if (FriendAcceptanceHook.isTransitionPage(it.javaClass.name)) return@takeIf false
        val decor = it.window?.peekDecorView()
        !it.isFinishing && !it.isDestroyed && decor != null && decor.isAttachedToWindow &&
            decor.isShown && decor.windowVisibility == View.VISIBLE
    }

    private fun drain() {
        main.removeCallbacks(refresh)
        while (pending.isNotEmpty() && !pending.first.valid()) pending.removeFirst()
        val window = active?.get()
        if (window == null && pending.isEmpty()) return
        main.postDelayed(refresh, 1000L)
        if (window != null) {
            val owner = window.activity
            val current = WeChatApis.currentActivity()?.currentActivity()
            if (owner.isDestroyed || owner.isFinishing || (current != null && current !== owner) ||
                !window.request.valid()
            ) window.close()
            return
        }
        val activity = foreground() ?: return
        if (!activity.hasWindowFocus()) return
        activity.window.decorView.postOnAnimation {
            if (active?.get() != null || foreground() !== activity || !activity.hasWindowFocus()) return@postOnAnimation
            val request = pending.pollFirst() ?: return@postOnAnimation
            if (!request.valid()) return@postOnAnimation
            val next = PromptWindow(activity, request)
            active = WeakReference(next)
            runCatching { next.open() }.onFailure {
                next.close()
                HLog.e("$TAG 显示好友操作失败", it)
            }
        }
    }

    // 弹窗句柄会持有 Activity，由窗口自身管理其生命周期，队列只持弱引用。
    private class PromptWindow(val activity: Activity, val request: Request) : View.OnAttachStateChangeListener {
        private val decor = activity.window.decorView
        private var handle: VoiceForwardMiuixDialog.DialogHandle? = null
        private var submitted = false

        fun open() {
            decor.addOnAttachStateChangeListener(this)
            handle = VoiceForwardMiuixDialog.showMultiChoices(
                activity = activity,
                title = request.title,
                summary = request.summary,
                choices = request.choices,
                initialSelected = request.selected,
                allowEmpty = true,
                onConfirm = { indices ->
                    // 通用弹窗在关闭后的下一帧回传结果，期间可能发生账号或页面切换。
                    if (!submitted && indices.isNotEmpty() && foreground() === activity && request.valid()) {
                        submitted = true
                        runCatching { request.onConfirm(indices) }
                            .onFailure { HLog.e("$TAG 处理好友操作失败", it) }
                    }
                },
                onDismiss = ::release
            )
            if (handle?.isShowing() != true) release()
        }

        fun close() {
            runCatching { handle?.close() }.onFailure { HLog.e("$TAG 关闭好友操作失败", it) }
            release()
        }

        private fun release() {
            if (active?.get() !== this) return
            decor.removeOnAttachStateChangeListener(this)
            handle = null
            active = null
            main.post(refresh)
        }

        override fun onViewDetachedFromWindow(view: View) = close()
        override fun onViewAttachedToWindow(view: View) = Unit
    }
}
