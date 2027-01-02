package h.Hchat.hooks.items.messageblock

import h.Hchat.dexkit.DexFinder
import h.Hchat.dexkit.DexMethodCache
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.api.media.WeChatInternalServices
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.lang.reflect.Constructor
import java.lang.reflect.Method

/** 只处理微信生成会话摘要的批次，原消息和其他消息存储监听器仍收到完整数据。 */
internal object MessageBlockConversation {
    private const val TAG = "[Hchat:MessageBlock]"
    private const val CACHE = "conversation_v1"
    private const val ANCHOR = "updateConversation talker[%s] msgseq[%d],newConv[%b],newMsgInsertCount[%d], deleteCount[%d], ParentRef[%s], func@count[%s@%d]"
    @Volatile private var active: Binding? = null

    fun install(context: FeatureContext): Boolean {
        if (active != null) return true
        return runCatching {
            val binding = locate(context)
            binding.install()
            active = binding
            true
        }.getOrElse {
            logFailure("定位或安装 updateConversation(List)", it)
            false
        }
    }

    fun destroy() {
        active = null
    }

    fun refresh(talkers: Collection<String>) {
        val binding = active ?: return
        if (talkers.isEmpty()) return
        val account = WeChatApis.account()?.selfWxId()?.takeIf { it.isNotBlank() } ?: return
        runCatching {
            val receiver = binding.dispatcher()
            for (talker in talkers) {
                if (binding !== active || account != WeChatApis.account()?.selfWxId()) break
                if (talker.isBlank()) continue
                runCatching { binding.refresh(receiver, talker) }
                    .onFailure { logFailure("恢复会话 ${binding.batch}", it) }
            }
        }.onFailure { logFailure("获取会话更新对象 ${binding.batch}", it) }
    }

    private fun logFailure(stage: String, error: Throwable) {
        HLog.e("$TAG 微信 ${WeChatApis.version()?.versionName()} $stage 失败", error)
    }

    private class Binding(
        private val finder: DexFinder,
        val batch: Method,
        private val latest: Method,
        private val count: Method,
        private val storageGetter: Method,
        private val precheck: Method,
        private val eventConstructor: Constructor<*>
    ) {
        private val restoring = ThreadLocal<String>()
        private val messageType = latest.returnType
        private val localId = requireNotNull(KavaReflector.findFieldRecursive(messageType, "field_msgId"))
        private val serverId = requireNotNull(KavaReflector.findFieldRecursive(messageType, "field_msgSvrId"))
        private val isSend = requireNotNull(KavaReflector.findFieldRecursive(messageType, "field_isSend"))
        private val status = requireNotNull(KavaReflector.findFieldRecursive(messageType, "field_status"))
        private val eventType = eventConstructor.declaringClass
        private val eventTalker = requireNotNull(KavaReflector.findDeclaredField(eventType, "a"))
        private val eventOperation = requireNotNull(KavaReflector.findDeclaredField(eventType, "b"))
        private val eventRows = requireNotNull(KavaReflector.findDeclaredField(eventType, "c"))
        private val eventUnread = requireNotNull(KavaReflector.findDeclaredField(eventType, "d"))
        private val eventInserted = requireNotNull(KavaReflector.findDeclaredField(eventType, "e"))

        fun methods() = listOf(batch, latest, count, storageGetter, precheck)

        fun install() {
            val registry = HookRegistry.get()
            registry.intercept(latest, "message_block.conversation_latest") { chain ->
                val row = chain.proceed() ?: return@intercept null
                val talker = chain.getArg(1) as? String ?: return@intercept row
                if (active !== this || chain.getArg(2) != 0 || !MessageBlockRuntime.hasHidden(talker) ||
                    !hidden(talker, row)
                ) return@intercept row
                runCatching {
                    visibleLatest(chain.thisObject, chain.getArg(0), talker)
                }.onFailure { logFailure("读取可见末条 $latest", it) }.getOrNull()
            }
            registry.intercept(count, "message_block.conversation_count") { chain ->
                val talker = restoring.get() ?: return@intercept chain.proceed()
                val conversation = chain.getArg(0)
                if (KavaReflector.readField(conversation, "field_username") != talker) return@intercept chain.proceed()
                // 新增被整批跳过时 msgCount 没有递增。恢复时让微信自行从消息表重计。
                val old = KavaReflector.readField(conversation, "field_msgCount") as? Int
                if (old == null || old <= 0 || !KavaReflector.writeField(conversation, "field_msgCount", 0)) {
                    return@intercept chain.proceed()
                }
                try {
                    chain.proceed()
                } finally {
                    if (KavaReflector.readField(conversation, "field_msgCount") == 0) {
                        KavaReflector.writeField(conversation, "field_msgCount", old)
                    }
                }
            }
            registry.intercept(batch, "message_block.conversation_batch") { chain ->
                val changes = chain.getArg(0) as? List<*> ?: return@intercept chain.proceed()
                if (active !== this || !MessageBlockRuntime.hasHidden()) return@intercept chain.proceed()
                val visible = runCatching { changes.mapNotNull(::filterEvent) }
                    .onFailure { logFailure("过滤会话批次 $batch", it) }
                    .getOrNull() ?: return@intercept chain.proceed()
                if (visible.isEmpty()) return@intercept null
                chain.proceed(arrayOf(visible))
            }
        }

        private fun hidden(talker: String, message: Any): Boolean {
            val svrId = KavaReflector.readField(serverId, message) as? Long ?: return false
            val id = KavaReflector.readField(localId, message) as? Long ?: return false
            return MessageBlockRuntime.isHidden(talker, svrId, id)
        }

        private fun filterEvent(event: Any?): Any? {
            if (!eventType.isInstance(event)) return event
            val talker = KavaReflector.readField(eventTalker, event) as? String ?: return event
            if (!MessageBlockRuntime.hasHidden(talker)) return event
            val operation = KavaReflector.readField(eventOperation, event)
            if (operation != "insert" && operation != "update") return event
            val messages = KavaReflector.readField(eventRows, event) as? List<*> ?: return event
            if (messages.isEmpty()) return event
            if (messages.size == 1) {
                val message = messages.first() ?: return event
                return if (hidden(talker, message)) null else event
            }
            val visible = messages.filterNot { it != null && hidden(talker, it) }
            if (visible.size == messages.size) return event
            if (visible.isEmpty()) return null
            // 8.0.49–81 的 d 为未读增量，e 为插入数。微信可能已经将 d 清零，不能重新累加。
            val unread = KavaReflector.readField(eventUnread, event) as? Int ?: return event
            val inserted = KavaReflector.readField(eventInserted, event) as? Int ?: return event
            val remaining = visible.count {
                KavaReflector.readField(isSend, it) == 0 && KavaReflector.readField(status, it) == 3
            }
            val copy = KavaReflector.newInstance(
                eventConstructor, talker, operation, visible.first(), minOf(unread, remaining)
            ) ?: return event
            // c 是 final。构造函数已加入第一条，其余追加到副本自己的列表。
            @Suppress("UNCHECKED_CAST")
            val rows = KavaReflector.readField(eventRows, copy) as? ArrayList<Any?> ?: return event
            for (index in 1 until visible.size) rows.add(visible[index])
            if (!KavaReflector.writeField(eventInserted, copy, minOf(inserted, visible.size))) return event
            return copy
        }

        // 混合批次、状态更新、删除末条都可能让微信重新查询到隐藏消息。
        // 只在这一刻读取连续隐藏的 ID，再用微信自己的偏移查询保留分表和清空边界。
        private fun visibleLatest(receiver: Any?, storage: Any?, talker: String): Any? {
            val db = WeChatApis.database()
            val limit = MessageBlockRuntime.hiddenCount(talker) + 1
            var offset = 1
            if (db != null) {
                val table = db.quoteTable(db.messageTableForTalker(talker)).ifEmpty { "message" }
                val sql = "SELECT msgId,msgSvrId FROM $table WHERE talker=? ORDER BY createTime DESC LIMIT $limit"
                db.rawQuery(sql, arrayOf(talker))?.use { cursor ->
                    while (cursor.moveToNext() && MessageBlockRuntime.isHidden(talker, cursor.getLong(1), cursor.getLong(0))) {
                        offset = cursor.position + 1
                    }
                }
            }
            while (offset <= limit) {
                val row = KavaReflector.invokeOrThrow(latest, receiver, storage, talker, offset++) ?: return null
                if (!hidden(talker, row)) return row
            }
            return null
        }

        fun dispatcher(): Any {
            val service = WeChatInternalServices.getService(finder, storageGetter.declaringClass)
            val storage = KavaReflector.invoke(storageGetter, service)
            val owner = KavaReflector.readField(storage, "u") ?: WeChatApis.database()?.storageObjectForMethod(batch)
            return requireNotNull(owner?.takeIf { batch.declaringClass.isInstance(it) })
        }

        fun refresh(receiver: Any, talker: String) {
            // 只调会话摘要的批处理方法，不重播存储事件。空列表的 update 不产生未读和 @ 标志。
            val event = requireNotNull(KavaReflector.newInstance(eventConstructor, talker, "update", null, 0))
            restoring.set(talker)
            try {
                KavaReflector.invokeOrThrow(batch, receiver, listOf(event))
            } finally {
                restoring.remove()
            }
        }
    }

    private fun locate(context: FeatureContext): Binding {
        val loader = context.hostClassLoader()
        val prefs = DexMethodCache.prefs(context.hostContext(), "Hchat_message_block_conversation_cache")
        val key = DexMethodCache.runtimeKey(context.hostContext(), loader)
        val cached = DexMethodCache.loadList(prefs, key, loader, CACHE)
        if (cached.size == 5) {
            runCatching { resolve(context.dexFinder(), cached.first(), cached.drop(1)) }.getOrNull()?.let { return it }
        }
        val data = context.dexKitBridge().findMethod(FindMethod().apply {
            matcher(MethodMatcher().apply {
                usingEqStrings(ANCHOR, "skip conversation notify!")
                paramTypes("java.util.List")
            })
        }).single()
        val batch = data.getMethodInstance(loader)
        val invoked = data.invokes.distinctBy { it.descriptor }.filter {
            it.declaredClassName.startsWith("com.tencent.mm.storage.") ||
                it.declaredClassName.startsWith("com.tencent.mm.plugin.messenger.foundation.")
        }.mapNotNull { runCatching { it.getMethodInstance(loader) }.getOrNull() }
        val binding = resolve(context.dexFinder(), batch, invoked)
        DexMethodCache.saveList(prefs, key, CACHE, binding.methods())
        return binding
    }

    private fun resolve(finder: DexFinder, batch: Method, invoked: List<Method>): Binding {
        require(!KavaReflector.isStatic(batch) && batch.returnType == Void.TYPE &&
            batch.parameterTypes.contentEquals(arrayOf(List::class.java)))
        val storage = KavaReflector.declaredConstructors(batch.declaringClass).single().parameterTypes.single()
        val latest = invoked.single {
            val args = it.parameterTypes
            args.size == 3 && args[0].isAssignableFrom(storage) && args[1] == String::class.java &&
                args[2] == Integer.TYPE && it.returnType.name.startsWith("com.tencent.mm.storage.")
        }
        val precheck = invoked.single {
            val args = it.parameterTypes
            args.size == 3 && args[0] == latest.returnType && args[2] == BooleanArray::class.java
        }
        val count = invoked.single {
            val args = it.parameterTypes
            it.declaringClass == latest.declaringClass && args.size == 3 && args[1] == Integer.TYPE && args[2] == Integer.TYPE
        }
        val getter = invoked.single { it.parameterTypes.isEmpty() && it.returnType == storage }
        val constructor = requireNotNull(KavaReflector.findConstructor(
            precheck.parameterTypes[1], String::class.java, String::class.java, latest.returnType, Integer.TYPE
        ))
        return Binding(finder, batch, latest, count, getter, precheck, constructor)
    }
}
