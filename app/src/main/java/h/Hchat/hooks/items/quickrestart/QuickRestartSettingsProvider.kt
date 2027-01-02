package h.Hchat.hooks.items.quickrestart

import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider

class QuickRestartSettingsProvider : SimpleFeatureSettingsProvider(
    QuickRestartFeature.ID,
    "快捷重启",
    "从微信右上角加号菜单退出并重新打开微信",
    FeatureSettingsProvider.CATEGORY_PRACTICAL
)
