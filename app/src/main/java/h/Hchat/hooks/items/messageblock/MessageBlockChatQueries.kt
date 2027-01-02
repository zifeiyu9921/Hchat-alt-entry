package h.Hchat.hooks.items.messageblock

import android.database.Cursor
import android.database.CursorWrapper
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.utils.HLog
import java.lang.reflect.Method

internal object MessageBlockChatQueries {
    private const val MAX_IDS = 256
    private val chat = ThreadLocal<String>()
    private val page = Regex(
        """^\s*(?:SELECT\s+\*\s+FROM\s*\(\s*)?SELECT\s+(?:\*|createTime)\s+(FROM\s+(?:message\w*|\w+_message)\s+WHERE\s+[^?;]+?)\s+(ORDER BY createTime\s+(?:ASC|DESC))\s+LIMIT\s+(\d+)(?:\s*\)\s*ORDER BY createTime ASC)?\s*;?\s*$""",
        RegexOption.IGNORE_CASE
    )

    fun <T> inChat(talker: String?, block: () -> T): T {
        val previous = chat.get()
        chat.set(talker ?: previous.orEmpty())
        return try { block() } finally {
            if (previous == null) chat.remove() else chat.set(previous)
        }
    }

    // 仅旧聊天数据源同步执行期间进入。预查沿用微信原会话、删除边界和排序，
    // 只投影 ID，不把一个群的全部隐藏记录拼进 SQL。公共监听器会跳过嵌套查询。
    fun rewritePage(sql: String): String {
        val talker = chat.get() ?: return sql
        val match = page.matchEntire(sql) ?: return sql
        val limit = match.groupValues[3].toIntOrNull()?.takeIf { it > 0 } ?: return sql
        val from = match.groupValues[1]
        if (talker.isNotBlank() && MessageBlockRuntime.hiddenCount(talker) <= MAX_IDS) {
            val servers = MessageBlockRuntime.hiddenIds(talker).map { it.first }.filter { it > 0L }
            if (servers.isEmpty()) return sql
            val ids = servers.joinToString(",")
            return sql.replaceRange(match.groups[1]!!.range, "$from AND IFNULL(msgSvrId,0) NOT IN ($ids)")
        }
        val order = match.groupValues[2]
        val database = WeChatApis.database() ?: return sql
        var scanned = 0
        var count = 0
        val visible = ArrayList<Long>()
        while (count < limit) {
            val probe = "SELECT talker,msgSvrId,msgId $from $order LIMIT $MAX_IDS OFFSET $scanned"
            val start = scanned
            val cursor = database.rawQuery(probe, null) ?: return sql
            cursor.use {
                while (count < limit && it.moveToNext()) {
                    val local = it.getLong(2)
                    scanned++
                    if (MessageBlockRuntime.isHidden(it.getString(0), it.getLong(1), local)) continue
                    count++
                    if (count <= MAX_IDS) visible.add(local)
                }
            }
            if (scanned - start < MAX_IDS) break
        }
        if (scanned == count) return sql
        // 超长定位范围只扩展原查询上限，最终在 fill 或 sourceFinish 过滤。
        if (count > MAX_IDS) return sql.replaceRange(match.groups[3]!!.range, scanned.toString())
        val condition = if (visible.isEmpty()) "0" else "msgId IN (" + visible.joinToString(",") + ")"
        return sql.replaceRange(match.groups[1]!!.range, "$from AND $condition")
    }

    private val fts = Regex("""\bFROM\s+FTS5MetaMessage\b""", RegexOption.IGNORE_CASE)
    private val where = Regex("""\bWHERE\s+""", RegexOption.IGNORE_CASE)

    fun installSearch(method: Method) {
        HookRegistry.get().intercept(method, "message_block.chat_search") { chain ->
            val sql = chain.getArg(0) as? String ?: return@intercept chain.proceed()
            if (!isSearch(sql) || !MessageBlockRuntime.hasHidden()) return@intercept chain.proceed()
            val ids = MessageBlockRuntime.hiddenLocalIds(MAX_IDS + 1)
            // 大量屏蔽记录时，先从搜索命中集取文档 ID，再让微信对可见结果聚合、排序和分页。
            val narrowed = if (ids.size > MAX_IDS) {
                runCatching {
                    val probe = searchProbe(sql) ?: return@runCatching null
                    val rows = HookRegistry.get().invokeOrigin(method, chain.thisObject, probe, chain.getArg(1))
                    (rows as? Cursor)?.use { rewriteMatches(sql, it) }
                }.onFailure { HLog.e("[Hchat:MessageBlock] 读取搜索候选失败 $method", it) }.getOrNull()
            } else null
            val rewritten = narrowed ?: rewriteSearch(sql, ids.take(MAX_IDS))
            val result = if (rewritten == sql) chain.proceed() else {
                val args = chain.args.toTypedArray()
                args[0] = rewritten
                chain.proceed(args)
            }
            if (result !is Cursor || ids.size <= MAX_IDS || narrowed != null) return@intercept result
            filterCursor(result)
        }
    }

    internal fun searchProbe(sql: String): String? {
        val from = fts.find(sql)?.range?.first ?: return null
        val end = sql.lastIndexOf("AND status >= 0", ignoreCase = true)
        if (end <= from || sql.indexOf('?', end) >= 0) return null
        return "SELECT FTS5MetaMessage.docid,aux_index,entity_id " + sql.substring(from, end) + "AND status >= 0"
    }

    private fun rewriteMatches(sql: String, cursor: Cursor): String {
        val excluded = StringBuilder()
        while (cursor.moveToNext()) {
            if (!MessageBlockRuntime.isHidden(cursor.getString(1), 0L, cursor.getLong(2))) continue
            if (excluded.isNotEmpty()) excluded.append(',')
            excluded.append(cursor.getLong(0))
        }
        if (excluded.isEmpty()) return sql
        return filterSearch(sql) { prefix ->
            prefix.ifEmpty { "FTS5MetaMessage." } + "docid NOT IN ($excluded)"
        }
    }

    private fun filterCursor(result: Cursor): Cursor {
        val local = result.getColumnIndex("entity_id")
        val talker = result.getColumnIndex("aux_index")
        if (local < 0 || talker < 0) return result
        return object : CursorWrapper(result) {
            override fun moveToFirst(): Boolean = skipHidden(super.moveToFirst())
            override fun moveToNext(): Boolean = skipHidden(super.moveToNext())

            private fun skipHidden(moved: Boolean): Boolean {
                if (!moved) return false
                while (MessageBlockRuntime.isHidden(getString(talker), 0L, getLong(local))) {
                    if (!super.moveToNext()) return false
                }
                return true
            }
        }
    }

    private fun isSearch(sql: String): Boolean {
        val statement = sql.trimStart()
        if (!statement.startsWith("SELECT ", true) && !statement.startsWith("WITH top_conv ", true)) return false
        val table = fts.find(statement) ?: return false
        // 匹配的表名必须出现在搜索表达式之前，用户输入的文字不能改变查询结构。
        val match = statement.indexOf(" MATCH ", ignoreCase = true)
        val types = statement.indexOf(" WHERE subtype IN ", ignoreCase = true)
        return statement.contains("entity_id", true) && maxOf(match, types) > table.range.last
    }

    // FTS5 的 aux_index 是会话，entity_id 是本地 msgId。必须在聚合和 LIMIT 前排除。
    fun rewriteSearch(sql: String, ids: List<Pair<String, Long>>): String {
        if (ids.isEmpty() || !isSearch(sql)) return sql
        val groups = ids.groupBy({ it.first }, { it.second })
        fun condition(prefix: String) = groups.entries.joinToString(" AND ") { (talker, locals) ->
            val quoted = talker.replace("'", "''")
            "NOT (" + prefix + "aux_index='$quoted' AND " + prefix + "entity_id IN (" + locals.joinToString(",") + "))"
        }
        return filterSearch(sql, ::condition)
    }

    private fun filterSearch(sql: String, condition: (String) -> String): String {
        val table = fts.find(sql) ?: return sql
        val clause = where.find(sql, table.range.last + 1) ?: return sql
        var filtered = sql.replaceRange(clause.range, "WHERE " + condition("") + " AND ")
        if (sql.trimStart().startsWith("WITH top_conv ", true)) {
            // 新版按 max_ts 回查消息。同毫秒可能同时有可见和隐藏消息。
            val second = filtered.lastIndexOf("WHERE m.status >= 0", ignoreCase = true)
            if (second > clause.range.last) {
                filtered = filtered.substring(0, second) + "WHERE " + condition("m.") + " AND " + filtered.substring(second + 6)
            }
        }
        return filtered
    }
}
