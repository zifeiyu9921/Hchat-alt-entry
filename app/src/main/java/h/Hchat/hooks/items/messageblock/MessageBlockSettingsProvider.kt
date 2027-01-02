package h.Hchat.hooks.items.messageblock

import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider

class MessageBlockSettingsProvider : SimpleFeatureSettingsProvider(
    MessageBlockFeature.ID,
    "屏蔽消息",
    "隐藏匹配的新消息并静音，解除屏蔽后恢复显示",
    FeatureSettingsProvider.CATEGORY_PRACTICAL
)
