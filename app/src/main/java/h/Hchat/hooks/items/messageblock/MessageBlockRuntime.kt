package h.Hchat.hooks.items.messageblock

import android.content.Context
import android.content.SharedPreferences
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.api.model.DatabaseChange
import h.Hchat.hooks.api.model.WeChatMessage
import h.Hchat.hooks.api.model.WeChatParsedMessage
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.preferences.HchatStorage
import h.Hchat.utils.HLog
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal object MessageBlockRuntime {
    @Volatile private var state: State? = null

    @Synchronized
    fun install(context: FeatureContext): Boolean {
        if (state != null) return true
        val owner = WeChatApis.account()?.selfWxId()?.takeIf { it.isNotBlank() } ?: return false
        val host = context.hostContext()
        val prefs = HchatStorage.preferences(host, MessageBlockSettings.PREFS_NAME)
        val next = State(host, prefs, owner)
        state = next
        try {
            next.start()
        } catch (error: Throwable) {
            destroy()
            throw error
        }
        return true
    }

    @Synchronized
    fun destroy() {
        val previous = state
        state = null
        previous?.close()
    }

    fun rules(): MessageBlockRules? = state?.rules

    fun begin(parsed: WeChatParsedMessage, rules: MessageBlockRules): Boolean =
        state?.begin(parsed, rules) == true

    fun finish(parsed: WeChatParsedMessage) {
        state?.finish(parsed)
    }

    @JvmStatic fun hasPending(): Boolean = state?.hasPending() == true

    fun confirm(talker: String, server: Long, local: Long) {
        state?.confirm(BlockedId(talker, server), local, "")
    }

    fun confirmed(parsed: WeChatParsedMessage): Boolean = state?.confirmed(parsed) == true

    @JvmStatic fun hasSuppressed(): Boolean = state?.hasSuppressed() == true

    @JvmStatic fun hasHidden(): Boolean = state?.hidden()?.any() == true

    fun hasHidden(talker: String): Boolean = state?.hidden()?.contains(talker) == true

    @JvmStatic fun isHidden(talker: String?, msgSvrId: Long, msgId: Long): Boolean =
        !talker.isNullOrBlank() && state?.hidden()?.contains(talker, msgSvrId, msgId) == true

    fun hiddenCount(talker: String): Int = state?.hidden()?.count(talker) ?: 0

    fun hiddenIds(talker: String): List<Pair<Long, Long>> = state?.hidden()?.ids(talker).orEmpty()

    fun hiddenLocalIds(limit: Int): List<Pair<String, Long>> = state?.hidden()?.localIds(limit).orEmpty()

    @JvmStatic fun shouldSuppress(parsed: WeChatParsedMessage): Boolean =
        shouldSuppress(parsed.talker, parsed.msgSvrId, 0L)

    @JvmStatic fun shouldSuppress(talker: String?, msgSvrId: Long, msgId: Long): Boolean =
        !talker.isNullOrBlank() && state?.suppressed(talker, msgSvrId, msgId) == true

    @JvmStatic fun onMessageChange(change: DatabaseChange, message: WeChatMessage?) {
        state?.onChange(change, message)
    }
}

private class State(
    context: Context,
    private val prefs: SharedPreferences,
    private val account: String
) {
    private val store = MessageBlockStore(context)
    private val settings = MessageBlockSettings(context)
    private val worker = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "Hchat-MessageBlock").apply { isDaemon = true }
    }.apply {
        setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
        setKeepAliveTime(10, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
    }
    private val changes = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        runCatching { reload() }.onFailure { HLog.e("[Hchat:MessageBlock] 更新屏蔽规则失败", it) }
    }
    private data class Pending(val message: WeChatParsedMessage, val index: MessageBlockIndex, val rules: MessageBlockRules)
    private val pending = HashMap<BlockedId, Pending>()
    private val writes = ArrayList<MessageBlockStore.Row>()
    private val deletes = HashSet<String>()
    @Volatile private var active = MessageBlockIndex()
    private val history = MessageBlockIndex()
    // 整体解除时先交换可见性索引，后台批量转移 ID。期间旧的异步事件仍然需要抑制。
    private val releasing = CopyOnWriteArrayList<MessageBlockIndex>()
    private val exists = MessageBlockStore.file(context).isFile
    @Volatile private var closed = false
    @Volatile var rules: MessageBlockRules? = null
        private set

    fun start() {
        if (exists) store.load(account, active, history)
        prefs.registerOnSharedPreferenceChangeListener(changes)
        reload()
    }

    fun hidden(): MessageBlockIndex? = if (rules != null && isCurrent()) active else null

    fun hasSuppressed(): Boolean = (active.any() || history.any() || releasing.isNotEmpty()) && isCurrent()

    private fun isCurrent(): Boolean = !closed && account.isNotEmpty() && account == WeChatApis.account()?.selfWxId()

    fun suppressed(talker: String, server: Long, local: Long): Boolean {
        if (!active.contains(talker, server, local) && !history.contains(talker, server, local) &&
            releasing.none { it.contains(talker, server, local) }
        ) return false
        return isCurrent()
    }

    @Synchronized fun begin(parsed: WeChatParsedMessage, snapshot: MessageBlockRules): Boolean {
        if (closed || snapshot !== rules || parsed.selfWxId != account || parsed.msgSvrId <= 0L) return false
        val key = BlockedId(parsed.talker, parsed.msgSvrId)
        if (suppressed(key.talker, key.server, 0L)) return false
        pending[key] = Pending(parsed, active, snapshot)
        active.put(key)
        return true
    }

    @Synchronized fun finish(parsed: WeChatParsedMessage) {
        val key = BlockedId(parsed.talker, parsed.msgSvrId)
        // 重复投递、下游异常、微信主动忽略时都可能没有插入。不能据此隐藏已有记录。
        if (pending[key]?.message !== parsed) return
        pending.remove(key)?.index?.remove(key.talker, key.server)
    }

    @Synchronized fun hasPending(): Boolean = pending.isNotEmpty()

    @Synchronized fun confirmed(parsed: WeChatParsedMessage): Boolean =
        BlockedId(parsed.talker, parsed.msgSvrId) !in pending && suppressed(parsed.talker, parsed.msgSvrId, 0L)

    @Synchronized fun onChange(change: DatabaseChange, message: WeChatMessage?) {
        if (closed) return
        val table = change.table ?: return
        if (change.isDelete()) {
            if (hasSuppressed() && deletes.add(table)) {
                schedule(1000) {
                    synchronized(this) { deletes.remove(table) }
                    flush()
                    if (isCurrent()) reconcile(active, null, table)
                }
            }
            return
        }
        if (pending.isEmpty() || !change.isInsert() || message == null || !message.isIncoming()) return
        if (message.msgId <= 0L || message.msgSvrId <= 0L) return
        confirm(BlockedId(message.talker, message.msgSvrId), message.msgId, table)
    }

    @Synchronized fun confirm(key: BlockedId, local: Long, table: String) {
        if (closed || local <= 0L || !isCurrent()) return
        val entry = pending.remove(key) ?: return
        val id = key.copy(local = local)
        val parsed = entry.message
        val current = rules
        val hidden = entry.index === active && current != null && (current === entry.rules || current.matches(parsed))
        if (!hidden) entry.index.remove(key.talker, key.server)
        if (hidden) active.put(id) else history.put(id)
        val sender = parsed.sender
        val type = parsed.type
        // 所有写入和配置变更按接收顺序排队，快速关闭再开启也不会释放新一轮消息。
        schedule(0) {
            val source = table.ifBlank {
                WeChatApis.database()?.messageTableForTalker(id.talker).orEmpty().ifBlank { "message" }
            }
            writes.add(MessageBlockStore.Row(id, sender, type, source, hidden))
            if (writes.size >= 128) flush()
            else if (writes.size == 1) schedule(30) { flush() }
        }
    }

    @Synchronized private fun reload() {
        if (closed) return
        val next = if (settings.isEnabled()) MessageBlockRules(settings) else null
        rules = next
        val previous = active
        if (!previous.any()) return
        if (next == null) {
            releasing.add(previous)
            active = MessageBlockIndex()
        }
        schedule(0) {
            flush()
            if (next == null) {
                val talkers = previous.talkers()
                try {
                    store.restoreAll(account)
                } finally {
                    for (talker in talkers) {
                        for ((server, local) in previous.ids(talker)) {
                            if (local > 0L) history.put(BlockedId(talker, server, local))
                        }
                    }
                    releasing.remove(previous)
                    refresh(talkers)
                }
            } else if (previous === active && isCurrent()) {
                reconcile(previous, next, null)
            }
        }
    }

    private fun reconcile(index: MessageBlockIndex, snapshot: MessageBlockRules?, table: String?) {
        val released = linkedSetOf<String>()
        store.reconcile(account, snapshot, table) { id, deleted ->
            if (deleted) {
                history.remove(id.talker, id.server)
            } else {
                history.put(id)
                released += id.talker
            }
            index.remove(id.talker, id.server)
        }
        if (released.isNotEmpty()) refresh(released)
    }

    private fun refresh(talkers: Collection<String>) {
        if (!isCurrent()) return
        MessageBlockChat.refresh()
        MessageBlockConversation.refresh(talkers)
    }

    @Synchronized private fun schedule(delay: Long, task: () -> Unit) {
        if (closed) return
        worker.schedule({
            runCatching(task).onFailure { HLog.e("[Hchat:MessageBlock] 同步屏蔽索引失败", it) }
        }, delay, TimeUnit.MILLISECONDS)
    }

    private fun flush() {
        if (writes.isEmpty()) return
        try {
            store.save(account, writes)
        } catch (error: Exception) {
            // 私有存储暂时不可写时只保留有限批次，避免新消息持续堆积。
            if (writes.size > 512) writes.subList(0, writes.size - 512).clear()
            throw error
        }
        writes.clear()
    }

    @Synchronized fun close() {
        closed = true
        prefs.unregisterOnSharedPreferenceChangeListener(changes)
        worker.execute {
            runCatching { flush() }.onFailure { HLog.e("[Hchat:MessageBlock] 卸载时保存索引失败", it) }
            store.close()
        }
        worker.shutdown()
    }
}
