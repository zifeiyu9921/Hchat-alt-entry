package h.Hchat.hooks.items.messageblock

import io.github.libxposed.api.XposedInterface
import h.Hchat.dexkit.DexMethodCache
import h.Hchat.event.Events
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.api.model.WeChatParsedMessage
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.hooks.items.customnotify.CustomNotificationRuntime
import h.Hchat.hooks.items.keywordnotify.KeywordNotificationRuntime
import h.Hchat.utils.KavaReflector
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.lang.reflect.Method

class MessageBlockFeature : BaseFeature() {
    @Volatile private var installed = false

    override fun featureId(): String = ID

    override fun name(): String = "屏蔽消息"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(MessageBlockSettingsProvider())
    }

    override fun onFeatureInstall(context: FeatureContext) {
        CustomNotificationRuntime.install(context)
        DexInstallScheduler.schedule("$ID.conversation", "屏蔽会话提醒", stage = DexInstallScheduler.Stage.WARMUP, priority = -2) {
            MessageBlockConversation.install(context)
        }
        DexInstallScheduler.schedule("$ID.chat", "屏蔽聊天记录", stage = DexInstallScheduler.Stage.WARMUP, priority = -1) {
            MessageBlockChat.install(context)
        }
        DexInstallScheduler.schedule(ID, name(), stage = DexInstallScheduler.Stage.WARMUP) {
            MessageBlockRuntime.install(context) && installBlockHook(context)
        }
    }

    override fun onFeatureDestroy(context: FeatureContext) {
        MessageBlockRuntime.destroy()
        MessageBlockChat.destroy()
        MessageBlockConversation.destroy()
        installed = false
    }

    private fun installBlockHook(context: FeatureContext): Boolean {
        if (installed) return true
        val parser = WeChatApis.messageParser() ?: return false
        val classes = context.dexFinder().addMsgClasses
        if (classes.isNullOrEmpty()) return false

        runCatching { installStorageHook(context) }.onFailure {
            logError("微信 ${WeChatApis.version()?.versionName()} 安装 MsgInfoStorage.insert 失败", it)
        }.getOrElse { return false }
        var count = 0
        for (clazz in classes) {
            for (method in KavaReflector.declaredMethods(clazz)) {
                if (method.returnType != Void.TYPE) continue
                val addMsgArgIndexes = addMsgArgIndexes(method, parser)
                if (addMsgArgIndexes.isEmpty()) continue
                HookRegistry.get().intercept(
                    method,
                    "${MessageBlockFeature.ID}.add_message",
                    XposedInterface.PRIORITY_HIGHEST
                ) { chain ->
                    val rules = MessageBlockRuntime.rules() ?: return@intercept chain.proceed()
                    val pending = mutableListOf<WeChatParsedMessage>()
                    try {
                        val self = WeChatApis.account()?.selfWxId().orEmpty()
                        for (index in addMsgArgIndexes) {
                            val arg = chain.args.getOrNull(index) ?: continue
                            val parsed = parser.parseAddMsg(arg, self) ?: continue
                            if (parsed.msgSvrId <= 0 || self.isBlank() || !rules.matches(parsed)) continue
                            if (KeywordNotificationRuntime.shouldBypassMessageBlock(context.hostContext(), parsed)) continue
                            if (MessageBlockRuntime.begin(parsed, rules)) pending.add(parsed)
                        }
                    } catch (error: Throwable) {
                        logError("屏蔽消息预判失败", error)
                    }
                    // 只标记命中项。无论是否命中，微信都必须收到原参数并且只执行一次。
                    try {
                        chain.proceed().also {
                            for (parsed in pending) {
                                if (MessageBlockRuntime.confirmed(parsed)) postBlockedMessage(context, parsed)
                            }
                        }
                    } finally {
                        for (parsed in pending) MessageBlockRuntime.finish(parsed)
                    }
                }
                count++
            }
        }
        installed = count > 0
        if (!installed) logError("AddMsg 屏蔽入口未找到", null)
        return installed
    }

    // 旧版 insertOrThrow 和高版本 WCDB ORM 都可能绕开 ContentValues 监听。
    // 此入口返回微信已分配的本地 ID，两条回调共用同一个待确认标记。
    private fun installStorageHook(context: FeatureContext) {
        val loader = context.hostClassLoader()
        val prefs = DexMethodCache.prefs(context.hostContext(), "Hchat_message_block_storage_cache")
        val key = DexMethodCache.runtimeKey(context.hostContext(), loader)
        val method = DexMethodCache.load(prefs, key, loader, "insert") ?: context.dexKitBridge()
            .findMethod(FindMethod().apply {
                matcher(MethodMatcher().apply {
                    usingEqStrings("MicroMsg.MsgInfoStorage", "insert failed svrid:%d ret:%d")
                    returnType("long")
                })
            }).single().getMethodInstance(loader).also { DexMethodCache.save(prefs, key, "insert", it) }
        val args = method.parameterTypes
        require(args.size in 2..3 && args.drop(1).all { it == Boolean::class.javaPrimitiveType } &&
            method.returnType == Long::class.javaPrimitiveType && !KavaReflector.isAbstract(method)) {
            "微信 ${WeChatApis.version()?.versionName()} 消息入库签名不匹配 $method"
        }
        val talker = requireNotNull(KavaReflector.findFieldRecursive(args[0], "field_talker"))
        val server = requireNotNull(KavaReflector.findFieldRecursive(args[0], "field_msgSvrId"))
        val direction = requireNotNull(KavaReflector.findFieldRecursive(args[0], "field_isSend"))
        HookRegistry.get().intercept(method, "$ID.storage") { chain ->
            val result = chain.proceed()
            if (result is Long && result > 0L && MessageBlockRuntime.hasPending()) {
                val message = chain.getArg(0)
                val chat = KavaReflector.readField(talker, message) as? String
                val svrId = KavaReflector.readField(server, message) as? Long
                if (chat != null && svrId != null && KavaReflector.readField(direction, message) == 0) {
                    MessageBlockRuntime.confirm(chat, svrId, result)
                }
            }
            result
        }
    }

    private fun postBlockedMessage(context: FeatureContext, parsed: WeChatParsedMessage) {
        runCatching {
            context.eventBus().post(
                Events.MessageBlocked(
                    parsed.xml,
                    parsed.sender,
                    parsed.talker,
                    parsed.content,
                    parsed.type.toString(),
                    parsed.createTimeSeconds,
                    parsed.msgSvrId,
                    parsed.msgSource,
                    parsed.selfWxId,
                    parsed.nativeUrl
                )
            )
        }.onFailure {
            logError("屏蔽消息派发内部事件失败", it)
        }
    }

    private fun addMsgArgIndexes(method: Method, parser: h.Hchat.hooks.api.message.WeChatMessageParseApi): List<Int> {
        val types = method.parameterTypes ?: return emptyList()
        val result = ArrayList<Int>()
        for (i in types.indices) {
            if (parser.isLikelyAddMsgClass(types[i])) result += i
        }
        return result
    }

    companion object {
        const val ID = "message_block"
    }
}
