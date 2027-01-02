package h.Hchat.hooks.items.voicepanel

import android.content.Context
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.LiveHookFeature
import h.Hchat.preferences.HchatStorage
import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider
import h.Hchat.ui.miuix.VoicePanelDialog
import h.Hchat.ui.miuix.VoicePanelDocuments

class VoicePanelFeature : LiveHookFeature(VoicePanelSettings.PREFS_NAME, VoicePanelSettings.ENABLE) {
    private var trigger: VoicePanelTrigger? = null

    override fun featureId() = ID
    override fun name() = "语音面板"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(object : SimpleFeatureSettingsProvider(
            ID, name(), "长按聊天语音键打开语音包、收藏和录音工具", FeatureSettingsProvider.CATEGORY_PRACTICAL
        ) {})
    }

    override fun enabled(context: FeatureContext) = VoicePanelSettings.enabled(context.hostContext())

    override fun installHooks(context: FeatureContext): Boolean {
        val current = trigger ?: VoicePanelTrigger(context) { activity, draft ->
            VoicePanelDialog.show(activity, draft = draft)
        }
        trigger = current
        return current.install()
    }

    override fun onHooksDisabled(context: FeatureContext) {
        trigger?.destroy()
        trigger = null
        VoicePanelDialog.close()
        VoicePanelDocuments.clear()
    }

    companion object {
        const val ID = "voice_panel"
    }
}

internal object VoicePanelSettings {
    const val PREFS_NAME = "Hchat_voice_panel_config"
    const val ENABLE = "enable"
    const val HOLD = "hold_ms"
    const val HAPTIC = "haptic"
    const val DIRECT = "direct_send"
    const val CLOSE = "close_after_send"
    const val REMEMBER = "remember_tab"
    const val TAB = "last_tab"
    const val HEIGHT = "height"
    const val GLASS = "glass"
    const val DURATION = "duration"
    const val WAVEFORM = "waveform"
    const val TOOLS = "tools"
    const val HIDDEN = "hidden_tools"
    const val LAYOUT = "layout"
    const val COLUMNS = "columns"
    const val ICON_ONLY = "icon_only"
    const val FOLLOW_GLASS = "follow_glass"
    const val RECENT_ENABLED = "recent_enabled"
    const val RECENT_DAYS = "recent_days"
    const val RECORD_TEMP = "record_temp"
    const val CLEAR_DRAFT = "clear_draft"
    const val EXPANDED = "expanded"

    fun preferences(context: Context) = HchatStorage.preferences(context, PREFS_NAME)
    fun enabled(context: Context) = preferences(context).getBoolean(ENABLE, false)
    fun holdMs(context: Context) = preferences(context).getInt(HOLD, 400).coerceIn(300, 1000)
    fun haptic(context: Context) = preferences(context).getBoolean(HAPTIC, true)
}
