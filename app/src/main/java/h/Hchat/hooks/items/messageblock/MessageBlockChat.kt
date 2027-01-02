package h.Hchat.hooks.items.messageblock

import android.os.Handler
import android.os.Looper
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.api.runtime.WeChatDatabaseListenerApi
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.LinkedList
import java.util.concurrent.ConcurrentHashMap

internal object MessageBlockChat {
    private const val TAG = "[Hchat:MessageBlockChat]"
    private val fields = ConcurrentHashMap<Class<*>, MessageFields>()
    private val adapters = mutableListOf<Pair<WeakReference<Any>, Method>>()
    private var queries: WeChatDatabaseListenerApi.QuerySubscription? = null

    private class MessageFields(type: Class<*>) {
        val talker = KavaReflector.findFieldRecursive(type, "field_talker")
        val server = KavaReflector.findFieldRecursive(type, "field_msgSvrId")
        val local = KavaReflector.findFieldRecursive(type, "field_msgId")
        val time = KavaReflector.findFieldRecursive(type, "field_createTime")
    }

    fun install(context: FeatureContext): Boolean {
        val hooks = HookRegistry.get()
        val targets = MessageBlockChatLocator.locate(context)
        if (!MessageBlockChatLocator.complete(targets)) {
            val version = WeChatApis.version()?.versionName()
            HLog.e("$TAG 聊天数据源定位不完整，微信 $version " + targets.mapValues { it.value.size })
            return false
        }
        val resultType = targets["result"]?.singleOrNull()?.declaringClass
        for (method in targets["finish"].orEmpty()) {
            val resultField = KavaReflector.declaredFields(method.declaringClass).singleOrNull {
                it.type == resultType && !KavaReflector.isStatic(it)
            } ?: return false
            val listField = KavaReflector.findDeclaredField(resultType, "c") ?: return false
            hooks.intercept(method, "message_block.chat_finish") { chain ->
                if (MessageBlockRuntime.hasHidden()) {
                    val result = KavaReflector.readField(resultField, chain.thisObject)
                    filterLoaded(KavaReflector.readField(listField, result))
                }
                chain.proceed()
            }
        }
        for (method in targets["fill"].orEmpty()) {
            hooks.intercept(method, "message_block.chat_fill") { chain ->
                val rows = chain.getArg(0)
                chain.proceed().also { if (MessageBlockRuntime.hasHidden()) filterLoaded(rows) }
            }
        }
        for (key in listOf("older", "newer", "mass")) {
            for (method in targets[key].orEmpty()) {
                hooks.intercept(method, "message_block.chat_page") { chain ->
                    val talker = chain.getArg(0) as? String
                    if (talker.isNullOrEmpty() || !MessageBlockRuntime.hasHidden(talker)) return@intercept chain.proceed()
                    val page = chain.proceed() as? List<*> ?: return@intercept null
                    val args = chain.args.toTypedArray()
                    visiblePage(page, args[1] as Int, args[3] as Long, key != "newer") { size, boundary ->
                        args[1] = size
                        args[3] = boundary
                        runCatching {
                            hooks.invokeOrigin(method, chain.thisObject, *args) as? List<*>
                        }.onFailure { HLog.e("$TAG 补读聊天分页失败 $method", it) }.getOrNull().orEmpty()
                    }
                }
            }
        }
        if (queries == null) queries = WeChatApis.databaseChanges()?.subscribeQuery(MessageBlockChatQueries::rewritePage)
        for (method in targets.getValue("scope")) {
            val talkerField = KavaReflector.declaredFields(method.declaringClass).singleOrNull {
                it.type == String::class.java && !KavaReflector.isStatic(it)
            }
            hooks.intercept(method, "message_block.chat_scope") { chain ->
                if (!MessageBlockRuntime.hasHidden()) return@intercept chain.proceed()
                val talker = KavaReflector.readField(talkerField, chain.thisObject) as? String
                if (talker != null && !MessageBlockRuntime.hasHidden(talker)) return@intercept chain.proceed()
                MessageBlockChatQueries.inChat(talker) { chain.proceed() }
            }
        }
        for (method in targets.getValue("fts")) MessageBlockChatQueries.installSearch(method)
        for (method in targets.getValue("refresh")) {
            hooks.interceptAllConstructors(method.declaringClass, "message_block.chat_adapter") { chain ->
                chain.proceed().also { chain.thisObject?.let { remember(it, method) } }
            }
            hooks.intercept(method, "message_block.chat_change") { chain ->
                chain.thisObject?.let { remember(it, method) }
                chain.proceed()
            }
        }
        return queries != null
    }

    private fun hidden(message: Any?): Boolean {
        if (message == null) return false
        val ids = fields.getOrPut(message.javaClass) { MessageFields(message.javaClass) }
        val talker = KavaReflector.readField(ids.talker, message) as? String ?: return false
        val server = KavaReflector.readField(ids.server, message) as? Long ?: 0L
        val local = KavaReflector.readField(ids.local, message) as? Long ?: 0L
        return MessageBlockRuntime.isHidden(talker, server, local)
    }

    private fun filterLoaded(value: Any?) {
        // LoadedResult.c 是宿主本次加载创建的 LinkedList。在构造 UI 模型和计算 diff 前过滤。
        val rows = value as? LinkedList<*> ?: return
        val iterator = rows.iterator()
        while (iterator.hasNext()) if (hidden(iterator.next())) iterator.remove()
    }

    // 前后两种查询均返回按时间升序排列的 ArrayList，翻页边界均包含指定时间。
    // 以最后实际扫描的消息为界继续取数，避免连续多页全被屏蔽时误报已无历史记录。
    internal fun visiblePage(
        first: List<*>, count: Int, start: Long, older: Boolean, fetch: (Int, Long) -> List<*>
    ): List<*> {
        if (count <= 0 || first.none(::hidden)) return first
        val visible = first.filterNotTo(ArrayList(), ::hidden)
        var page = first
        var boundary = start
        var requested = count
        while (visible.size < count && page.size >= requested) {
            val edge = (if (older) page.firstOrNull() else page.lastOrNull()) ?: break
            val time = KavaReflector.readField(fields[edge.javaClass]?.time, edge) as? Long ?: break
            if (time <= 1L || time == Long.MAX_VALUE) break
            val next = if (older) time - 1 else time + 1
            if (boundary > 0L && (if (older) next >= boundary else next <= boundary)) break
            boundary = next
            requested = (count - visible.size).coerceIn(64, 256)
            page = fetch(requested, boundary)
            val more = page.filterNot(::hidden)
            val remaining = count - visible.size
            if (older) visible.addAll(0, more.takeLast(remaining)) else visible.addAll(more.take(remaining))
        }
        return visible
    }

    private fun remember(adapter: Any, refresh: Method) = synchronized(adapters) {
        adapters.removeAll { it.first.get() == null }
        if (adapters.none { it.first.get() === adapter }) adapters.add(WeakReference(adapter) to refresh)
    }

    fun refresh() {
        Handler(Looper.getMainLooper()).post {
            val active = synchronized(adapters) { adapters.toList() }
            for ((ref, method) in active) {
                val adapter = ref.get() ?: continue
                runCatching { KavaReflector.invokeOrThrow(method, adapter) }
                    .onFailure { HLog.e("$TAG 重新加载聊天记录失败 $method", it) }
            }
        }
    }

    fun destroy() {
        queries?.unsubscribe()
        queries = null
        synchronized(adapters) { adapters.clear() }
        fields.clear()
    }
}
