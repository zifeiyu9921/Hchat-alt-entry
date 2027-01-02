package h.Hchat.hooks.items.autoreply

import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider

class AutoReplySettingsProvider : SimpleFeatureSettingsProvider(
    AutoReplyFeature.ID,
    "自动回复",
    "设置消息回复规则和 AI 回复",
    FeatureSettingsProvider.CATEGORY_PRACTICAL
)

internal class FriendRequestSettingsProvider : SimpleFeatureSettingsProvider(
    ID,
    "好友请求",
    "设置好友申请的通过方式、欢迎语、标签和备注",
    FeatureSettingsProvider.CATEGORY_ENHANCE
) {
    companion object {
        const val ID = "friend_request"
    }
}
