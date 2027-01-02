package h.Hchat.hooks.items.editmsg

import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider

class EditMessageSettingsProvider : SimpleFeatureSettingsProvider(
    EditMessageFeature.ID,
    "修改聊天记录",
    "长按修改本机显示的文字、引用、转账或消息时间",
    FeatureSettingsProvider.CATEGORY_ENTERTAINMENT
)
