package h.Hchat.hooks.items.messageblock

/** 服务端 ID 在 AddMsg 已可用，本地 ID 等微信确认插入后再关联。 */
internal data class BlockedId(val talker: String, val server: Long, val local: Long = 0L)

/** 由运行时串行修改。查询只在当前账号对应的会话内匹配。 */
internal class MessageBlockIndex {
    private class Conversation {
        val servers = HashMap<Long, Long>()
        val locals = HashMap<Long, Long>()
    }

    private val conversations = HashMap<String, Conversation>()

    @Synchronized fun any(): Boolean = conversations.isNotEmpty()
    @Synchronized fun contains(talker: String): Boolean = talker in conversations
    @Synchronized fun talkers(): List<String> = conversations.keys.toList()

    @Synchronized fun contains(talker: String, server: Long, local: Long): Boolean {
        val chat = conversations[talker] ?: return false
        // 本地 ID 可能复用，有服务器标识时必须按服务器标识确认。
        if (server > 0L) return server in chat.servers
        return local > 0L && local in chat.locals
    }

    @Synchronized fun put(id: BlockedId) {
        val chat = conversations.getOrPut(id.talker) { Conversation() }
        val old = chat.servers.put(id.server, id.local)
        if (old != null && old > 0L) chat.locals.remove(old)
        if (id.local > 0L) {
            val previous = chat.locals.put(id.local, id.server)
            if (previous != null && previous != id.server) chat.servers.remove(previous)
        }
    }

    @Synchronized fun remove(talker: String, server: Long): Boolean {
        val chat = conversations[talker] ?: return false
        val local = chat.servers.remove(server) ?: return false
        if (local > 0L) chat.locals.remove(local)
        if (chat.servers.isEmpty()) conversations.remove(talker)
        return true
    }

    @Synchronized fun count(talker: String): Int = conversations[talker]?.servers?.size ?: 0

    @Synchronized fun ids(talker: String): List<Pair<Long, Long>> = conversations[talker]?.servers?.toList().orEmpty()

    @Synchronized fun localIds(limit: Int): List<Pair<String, Long>> = buildList {
        for ((talker, chat) in conversations) {
            for (local in chat.locals.keys) {
                if (size >= limit) return@buildList
                add(talker to local)
            }
        }
    }
}
