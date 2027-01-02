package h.Hchat.hooks.items.voicepanel

import android.app.Activity
import android.view.HapticFeedbackConstants
import android.view.View
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.items.script.ScriptSendButtonHook
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector
import java.lang.ref.WeakReference

internal class VoiceDraft(val text: String, val clearIfUnchanged: () -> Unit)

internal class VoicePanelTrigger(
    private val context: FeatureContext,
    private val open: (Activity, VoiceDraft?) -> Boolean
) {
    @Volatile private var subscription: ScriptSendButtonHook.Subscription? = null
    private var destroyed = false

    @Synchronized
    fun install(): Boolean {
        if (destroyed) return false
        if (subscription != null) return true
        val footerClass = KavaReflector.loadClass(
            "com.tencent.mm.pluginsdk.ui.chat.ChatFooter", context.hostClassLoader()
        )
        // 8.0.49–81 的左键在语音和键盘图标间切换，录音区是另一个 Button。
        val button = KavaReflector.findDeclaredField(footerClass, "q")
        val username = KavaReflector.findDeclaredField(footerClass, "d")
        val mode = KavaReflector.findDeclaredMethod(footerClass, "getMode")
        if (footerClass == null || button?.type?.name != "com.tencent.mm.ui.widget.imageview.WeImageButton" ||
            username?.type != String::class.java || mode?.returnType != Integer.TYPE
        ) {
            HLog.e("[Hchat:VoicePanel] 微信 ${WeChatApis.version()?.versionName()} 定位 ChatFooter.q/d/getMode()I 失败")
            return false
        }

        fun voiceFooter(view: View): View? {
            if (!button.type.isInstance(view) || !VoicePanelSettings.enabled(context.hostContext())) return null
            var footer = view.parent as? View ?: return null
            while (!footerClass.isInstance(footer)) footer = footer.parent as? View ?: return null
            if (KavaReflector.readField(button, footer) !== view || KavaReflector.invoke(mode, footer) != 1) return null
            return footer
        }

        subscription = ScriptSendButtonHook.registerVoiceButtonHold { view ->
            val footer = voiceFooter(view) ?: return@registerVoiceButtonHold null
            val talker = (KavaReflector.readField(username, footer) as? String)
                ?.takeIf { it.isNotBlank() } ?: return@registerVoiceButtonHold null
            val owner = WeakReference(footer)
            ScriptSendButtonHook.ButtonHold(VoicePanelSettings.holdMs(context.hostContext()).toLong()) { target ->
                val activity = WeChatApis.currentActivity()?.currentActivity() ?: return@ButtonHold false
                val current = owner.get() ?: return@ButtonHold false
                if (subscription == null || activity.isFinishing || activity.isDestroyed ||
                    target.rootView !== activity.window?.decorView || !target.isClickable ||
                    voiceFooter(target) !== current || KavaReflector.readField(username, current) != talker ||
                    WeChatApis.chatPage()?.currentTalker() != talker
                ) return@ButtonHold false
                val haptic = VoicePanelSettings.haptic(context.hostContext())
                val draft = runCatching {
                    val input = ScriptSendButtonHook.findInputView(current) ?: return@runCatching null
                    val text = ScriptSendButtonHook.readInputText(current)
                    if (text.isBlank()) return@runCatching null
                    val inputRef = WeakReference(input)
                    VoiceDraft(text) {
                        val original = owner.get()
                        if (original != null && original.isAttachedToWindow && original.isShown &&
                            KavaReflector.readField(username, original) == talker &&
                            WeChatApis.chatPage()?.currentTalker() == talker
                        ) {
                            ScriptSendButtonHook.clearMatchingDraft(original, inputRef.get(), text)
                        }
                    }
                }.onFailure { HLog.e("[Hchat:VoicePanel] 读取聊天草稿失败", it) }.getOrNull()
                if (!open(activity, draft)) return@ButtonHold false
                if (haptic) {
                    runCatching { target.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) }
                        .onFailure { HLog.e("[Hchat:VoicePanel] 长按震动失败", it) }
                }
                true
            }
        }
        return subscription != null
    }

    @Synchronized
    fun destroy() {
        destroyed = true
        subscription?.unsubscribe()
        subscription = null
    }
}
