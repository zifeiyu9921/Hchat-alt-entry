package h.Hchat.hooks.items.messageblock

import h.Hchat.hooks.api.model.WeChatMessage
import h.Hchat.hooks.api.model.WeChatMessageTypes
import h.Hchat.hooks.api.model.WeChatParsedMessage
import java.util.Locale

/** 配置变化时替换整个快照。收消息时只查会话、发送人和群内成员三个键。 */
internal class MessageBlockRules(private val settings: MessageBlockSettings) {
    private val templates = settings.templates().filter { it.enabled }
    private val templatesById = templates.associateBy { it.id }
    private val bindings = settings.bindings().groupBy { settings.lookupKey(it.targetId) }
    private val privateRule = settings.defaultPrivateRule()
    private val groupRule = settings.defaultGroupRule()
    private val officialRule = settings.defaultOfficialRule()

    fun matches(parsed: WeChatParsedMessage): Boolean {
        val talker = parsed.talker
        val sender = parsed.sender
        if (talker.isBlank() || sender.isBlank()) return false
        if (parsed.selfWxId.isNotBlank() && sender == parsed.selfWxId) return false

        val message = buildMessage(parsed)
        val matched = buildList {
            bindings[talker]?.let { addAll(it) }
            if (talker != sender) bindings[sender]?.let { addAll(it) }
            bindings["$talker/$sender"]?.let { addAll(it) }
        }
        if (matched.isNotEmpty()) {
            if (matched.any { it.quickBlockAll }) return true
            val activeMatched = matched.filter { it.enabled }
            if (activeMatched.isEmpty()) return false
            if (activeMatched.any(::bindingOverridesDefault)) {
                if (activeMatched.any {
                        it.action == MessageBlockSettings.ACTION_EXCLUDE &&
                            bindingScopeActive(it)
                    }) return false
                val blockBindings = activeMatched.filter { it.action == MessageBlockSettings.ACTION_BLOCK }
                if (blockBindings.any {
                        it.customRules &&
                            shouldBlockBindingType(it, parsed, message)
                    }) return true
                val boundTemplates = blockBindings
                    .filter { !it.customRules }
                    .flatMap { it.templateIds }
                    .mapNotNull { templatesById[it] }
                    .distinctBy { it.id }
                return boundTemplates.any { shouldBlockTemplateType(it, parsed, message) }
            }
            // Empty historical/list-picker rows have no rule of their own and follow the default rule.
        }
        val defaultRule = when {
            message.isOfficialAccount() -> officialRule
            message.isGroupChat() -> groupRule
            else -> privateRule
        }
        if (defaultRule.enabled) {
            return shouldBlockDefaultRule(defaultRule, parsed, message)
        }
        if (templates.isEmpty()) return false
        if (templates.any { templateExcludes(it, parsed) }) return false
        return templates.any { shouldApplyLegacyTemplate(it, parsed, message) }
    }

    private fun buildMessage(parsed: WeChatParsedMessage): WeChatMessage {
        return WeChatMessage.fromTransient(
            parsed.talker,
            parsed.sender,
            parsed.content,
            if (parsed.createTimeSeconds > 0L) parsed.createTimeSeconds * 1000L else System.currentTimeMillis(),
            false,
            parsed.type,
            parsed.msgSvrId,
            parsed.msgSource,
            parsed.selfWxId
        )
    }

    private fun templateExcludes(
        template: MessageBlockTemplate,
        parsed: WeChatParsedMessage
    ): Boolean {
        return settings.targetListMatches(template.excludes, parsed.talker, parsed.sender) ||
            settings.groupMemberListMatches(template.excludeGroupMembers, parsed.talker, parsed.sender)
    }

    private fun shouldApplyLegacyTemplate(
        template: MessageBlockTemplate,
        parsed: WeChatParsedMessage,
        message: WeChatMessage
    ): Boolean {
        val inScope = if (template.mode == MessageBlockSettings.MODE_ALL) {
            true
        } else {
            settings.targetListMatches(template.targets, parsed.talker, parsed.sender) ||
                settings.groupMemberListMatches(template.targetGroupMembers, parsed.talker, parsed.sender)
        }
        if (!inScope) return false
        return shouldBlockTemplateType(template, parsed, message)
    }

    private fun shouldBlockTemplateType(
        template: MessageBlockTemplate,
        parsed: WeChatParsedMessage,
        message: WeChatMessage
    ): Boolean {
        return shouldBlockRuleType(template.typeAll, template.types, template.textKeywords, parsed, message)
    }

    private fun shouldBlockBindingType(
        binding: MessageBlockBinding,
        parsed: WeChatParsedMessage,
        message: WeChatMessage
    ): Boolean {
        return shouldBlockRuleType(binding.typeAll, binding.types, binding.textKeywords, parsed, message)
    }

    private fun shouldBlockDefaultRule(
        rule: MessageBlockDefaultRule,
        parsed: WeChatParsedMessage,
        message: WeChatMessage
    ): Boolean {
        if (rule.customRules) {
            return shouldBlockRuleType(rule.typeAll, rule.types, rule.textKeywords, parsed, message)
        }
        return rule.templateIds
            .mapNotNull { templatesById[it] }
            .distinctBy { it.id }
            .any { shouldBlockTemplateType(it, parsed, message) }
    }

    private fun shouldBlockRuleType(
        typeAll: Boolean,
        types: Set<String>,
        textKeywords: String,
        parsed: WeChatParsedMessage,
        message: WeChatMessage
    ): Boolean {
        if (typeAll) {
            return !isTextLikeMessage(message) ||
                settings.keywordMatches(textRuleContent(parsed, message), textKeywords)
        }
        if (isTextLikeMessage(message) &&
            !settings.keywordMatches(textRuleContent(parsed, message), textKeywords)
        ) return false
        return types.any { typeTokenMatches(it.lowercase(Locale.US), message) }
    }

    private fun isTextLikeMessage(message: WeChatMessage): Boolean {
        if (WeChatMessageTypes.isChatText(message.type)) return true
        if (!message.isQuote()) return false
        return runCatching { message.getQuoteMsg()?.title?.isNotBlank() == true }
            .getOrDefault(false)
    }

    private fun textRuleContent(parsed: WeChatParsedMessage, message: WeChatMessage): String {
        if (!message.isQuote()) return parsed.content
        return runCatching { message.getQuoteMsg()?.title.orEmpty() }
            .getOrDefault("")
            .ifBlank { parsed.content }
    }

    private fun bindingScopeActive(binding: MessageBlockBinding): Boolean {
        if (binding.customRules) return true
        return binding.templateIds.any { templatesById.containsKey(it) }
    }

    private fun bindingOverridesDefault(binding: MessageBlockBinding): Boolean {
        return binding.action == MessageBlockSettings.ACTION_EXCLUDE ||
            binding.customRules ||
            binding.templateIds.isNotEmpty()
    }

    private fun typeTokenMatches(token: String, message: WeChatMessage): Boolean {
        return when {
            token == MessageBlockSettings.TYPE_TEXT || token == "文字" || token == "文本" -> isTextLikeMessage(message)
            token == MessageBlockSettings.TYPE_QUOTE || token == "引用" || token == "引用消息" -> message.isQuote()
            token == MessageBlockSettings.TYPE_IMAGE || token == "图片" -> WeChatMessageTypes.isChatImage(message.type)
            token == MessageBlockSettings.TYPE_VIDEO || token == "视频" || token == "小视频" -> WeChatMessageTypes.isChatVideo(message.type)
            token == MessageBlockSettings.TYPE_VOICE || token == "语音" -> message.isVoice()
            token == MessageBlockSettings.TYPE_LINK || token == "链接" || token == "文章" || token == "文章/链接" || token == "文件" -> message.isLink() || message.isFile() || message.isNote()
            token == MessageBlockSettings.TYPE_MUSIC || token == "音乐" -> message.isMusic()
            token == MessageBlockSettings.TYPE_MINI_PROGRAM || token == "miniprogram" || token == "小程序" -> message.isMiniProgram()
            token == MessageBlockSettings.TYPE_CARD || token == "名片" -> message.isShareCard()
            token == MessageBlockSettings.TYPE_EMOJI || token == "表情" || token == "动画表情" -> message.isEmoji()
            token == MessageBlockSettings.TYPE_RED_PACKET || token == "redpacket" || token == "红包" -> message.isRedPacket()
            token == MessageBlockSettings.TYPE_TRANSFER || token == "转账" -> message.isTransfer()
            token == MessageBlockSettings.TYPE_VOIP || token == "通话" || token == "视频/语音聊天" || token == "视频语音聊天" || token == "视频聊天" || token == "语音聊天" -> WeChatMessageTypes.isAddMsgVoip(message.type)
            token == MessageBlockSettings.TYPE_LOCATION || token == "位置" || token == "地图" || token == "地图位置" -> message.isLocation()
            token == MessageBlockSettings.TYPE_SYSTEM || token == "系统" -> message.isSystem()
            token == MessageBlockSettings.TYPE_PAT || token == "拍一拍" -> message.isPat()
            token == MessageBlockSettings.TYPE_VIDEO_NUMBER || token == "视频号" || token == "视频号链接" -> message.isVideoNumberVideo()
            token == MessageBlockSettings.TYPE_UNKNOWN || token == "未知" || token == "未知类型" || token == "其他" -> !isKnownMessageType(message)
            token == "app" || token == "appmsg" -> WeChatMessageTypes.normalize(message.type) == WeChatMessageTypes.APP
            else -> false
        }
    }

    private fun isKnownMessageType(message: WeChatMessage): Boolean {
        return isTextLikeMessage(message) ||
            message.isQuote() ||
            WeChatMessageTypes.isChatImage(message.type) ||
            WeChatMessageTypes.isChatVideo(message.type) ||
            message.isVoice() ||
            message.isLink() ||
            message.isFile() ||
            message.isNote() ||
            message.isMusic() ||
            message.isMiniProgram() ||
            message.isShareCard() ||
            message.isEmoji() ||
            message.isRedPacket() ||
            message.isTransfer() ||
            WeChatMessageTypes.isAddMsgVoip(message.type) ||
            message.isLocation() ||
            message.isSystem() ||
            message.isPat() ||
            message.isVideoNumberVideo()
    }
}
