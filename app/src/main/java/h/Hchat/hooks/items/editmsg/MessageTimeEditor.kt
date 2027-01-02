package h.Hchat.hooks.items.editmsg

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.view.View
import android.widget.TextView
import h.Hchat.dexkit.DexMethodCache
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.preferences.HchatStorage
import h.Hchat.ui.miuix.VoiceForwardMiuixDialog
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.text.DateFormat
import java.util.Date

/** 只保存本机时间标签的覆盖值，消息本身仍由微信管理。 */
internal class MessageTimeEditor(
    private val context: FeatureContext,
    private val refresh: () -> Unit
) {
    private val settings = HchatStorage.preferences(context.hostContext(), EditMessageSettings.PREFS_NAME)
    private val overrides by lazy {
        HchatStorage.preferences(context.hostContext(), "Hchat_edit_message_times")
    }
    private val changes = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == EditMessageSettings.KEY_ENABLE || key == EditMessageSettings.KEY_EDIT_TIME) {
            enabled = readEnabled()
            if (enabled) prepareFormatter() else dialog?.close()
            refresh()
        }
    }
    @Volatile
    var enabled = readEnabled()
        private set
    @Volatile private var formatter: Method? = null
    private var dialog: VoiceForwardMiuixDialog.DialogHandle? = null
    private var dialogActivity: Activity? = null

    fun start() {
        settings.registerOnSharedPreferenceChangeListener(changes)
        if (enabled) prepareFormatter()
    }

    fun destroy() {
        settings.unregisterOnSharedPreferenceChangeListener(changes)
        enabled = false
        DexInstallScheduler.cancel(FORMATTER_TASK)
        dialog?.close()
    }

    fun closeDialogFor(activity: Activity) {
        if (dialogActivity === activity) dialog?.close()
    }

    private fun readEnabled(): Boolean =
        settings.getBoolean(EditMessageSettings.KEY_ENABLE, EditMessageSettings.DEFAULT_ENABLE) &&
            settings.getBoolean(EditMessageSettings.KEY_EDIT_TIME, EditMessageSettings.DEFAULT_EDIT_TIME)

    // 旧监听由控件上的包装器持有；弱键行缓存不通过监听器反向持有页面。
    inner class Binding(
        private val account: String,
        private val talker: String,
        msgId: Long,
        private val original: Long
    ) {
        private val key = "${account.length}:$account:$talker:$msgId:$original"
        private var listener: WeakReference<TimeLongClick>? = null

        fun attach(view: TextView) {
            if (listener?.get() != null) return
            val hook = TimeLongClick(view.isLongClickable, currentListener(view)) { target ->
                if (target is TextView && active(target)) show(target) else false
            }
            listener = WeakReference(hook)
            view.setOnLongClickListener(hook)
        }

        fun detach(view: TextView) {
            val hook = listener?.get() ?: return
            listener = null
            val current = currentListener(view)
            if (current != null && current !== hook) return
            view.setOnLongClickListener(hook.original)
            view.isLongClickable = hook.longClickable
        }

        fun editedTime(): Long? = overrides.getLong(key, 0L).takeIf { it > 0L }

        private fun active(view: TextView): Boolean {
            if (!enabled || listener?.get() == null || !view.isShown || !view.isAttachedToWindow) return false
            if (WeChatApis.account()?.selfWxId() != account) return false
            val current = WeChatApis.chatPage()?.currentTalker()
            return current.isNullOrBlank() || current == talker
        }

        private fun show(view: TextView): Boolean {
            val activity = WeChatApis.currentActivity()?.currentActivity()
                ?.takeUnless { it.isFinishing || it.isDestroyed } ?: return false
            if (dialog?.isShowing() == true) return true
            val edited = editedTime()
            fun save(value: Long?) {
                if (!active(view) || WeChatApis.currentActivity()?.currentActivity() !== activity) return
                val editor = overrides.edit()
                if (value == null || value / 1000L == original / 1000L) editor.remove(key)
                else editor.putLong(key, value)
                editor.apply()
                refresh()
            }
            val handle = runCatching {
                VoiceForwardMiuixDialog.showDateTimeInput(
                    activity = activity,
                    title = "修改消息时间",
                    initialTimeMillis = edited ?: original,
                    onConfirm = { save(it) },
                    onDismiss = {
                        dialog = null
                        dialogActivity = null
                    },
                    onRestore = if (edited != null) ({ save(null) }) else null,
                    limitToIntSeconds = false
                )
            }.onFailure { HLog.e("$TAG 打开时间编辑失败", it) }.getOrNull() ?: return false
            if (!handle.isShowing()) return false
            dialogActivity = activity
            dialog = handle
            return true
        }
    }

    fun bind(talker: String, id: Long, original: Long): Binding? {
        if (!enabled || talker.isBlank() || id <= 0L) return null
        val account = WeChatApis.account()?.selfWxId()?.takeIf { it.isNotBlank() } ?: return null
        return Binding(account, talker, id, original)
    }

    private class TimeLongClick(
        val longClickable: Boolean,
        val original: View.OnLongClickListener?,
        val edit: (View) -> Boolean
    ) : View.OnLongClickListener {
        override fun onLongClick(view: View): Boolean = edit(view) || original?.onLongClick(view) == true
    }

    private fun currentListener(view: View): View.OnLongClickListener? {
        val info = KavaReflector.readField(view, "mListenerInfo") ?: return null
        return KavaReflector.readField(info, "mOnLongClickListener") as? View.OnLongClickListener
    }

    fun nativeText(host: Context, millis: Long): CharSequence {
        val method = formatter
        if (method != null) {
            val result = runCatching {
                if (method.parameterCount == 3) KavaReflector.invokeOrThrow(method, null, host, millis, false)
                else KavaReflector.invokeOrThrow(method, null, host, millis, false, false)
            }.onFailure {
                HLog.e("$TAG 微信=${WeChatApis.config()?.wechatVersionName()} 时间格式化失败 $method", it)
            }.getOrNull() as? CharSequence
            if (!result.isNullOrBlank()) return result
        }
        return DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(millis))
    }

    private fun prepareFormatter() {
        DexInstallScheduler.schedule(FORMATTER_TASK, "消息时间格式", stage = DexInstallScheduler.Stage.WARMUP) {
            val loader = context.hostClassLoader()
            val prefs = DexMethodCache.prefs(context.hostContext(), "Hchat_edit_message_time_cache")
            val key = DexMethodCache.runtimeKey(context.hostContext(), loader)
            val cached = DexMethodCache.load(prefs, key, loader, FORMATTER_TASK)?.takeIf(::isFormatter)
            // TimeUtil 日志在同类的 24 小时制判断方法内，时间格式化方法从 8.0.68 起多一个布尔参数。
            formatter = cached ?: context.dexBridgeHolder().findClassesByStrings("MicroMsg.TimeUtil")
                .flatMap { KavaReflector.declaredMethods(KavaReflector.loadClass(it, loader)) }
                .singleOrNull(::isFormatter)?.also { DexMethodCache.save(prefs, key, FORMATTER_TASK, it) }
            if (formatter == null) return@schedule false
            if (enabled) refresh()
            true
        }
    }

    private fun isFormatter(method: Method): Boolean {
        val args = method.parameterTypes
        return KavaReflector.isStatic(method) && !KavaReflector.isAbstract(method) &&
            method.returnType == CharSequence::class.java && args.size in 3..4 &&
            args[0] == Context::class.java && args[1] == java.lang.Long.TYPE &&
            args.drop(2).all { it == java.lang.Boolean.TYPE }
    }

    private companion object {
        const val FORMATTER_TASK = "edit_message.time_formatter"
        const val TAG = "[Hchat:EditMessage]"
    }
}
