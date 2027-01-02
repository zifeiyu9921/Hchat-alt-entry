package h.Hchat.hooks.items.messageblock

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.api.model.WeChatParsedMessage
import java.io.File

/** 微信存正文和媒体，模块的私有数据库只保留重判所需的标识和入站类型。 */
internal class MessageBlockStore(context: Context) : SQLiteOpenHelper(
    context, file(context).absolutePath, null, 1
) {
    companion object {
        fun file(context: Context) = File(context.noBackupFilesDir, "Hchat-block.db")
    }

    data class Row(val id: BlockedId, val sender: String, val type: Int, val source: String, val hidden: Boolean = true)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE blocked (
            account TEXT NOT NULL, talker TEXT NOT NULL, server INTEGER NOT NULL,
            local INTEGER NOT NULL, sender TEXT NOT NULL, type INTEGER NOT NULL,
            source TEXT NOT NULL, hidden INTEGER NOT NULL,
            PRIMARY KEY(account, talker, server)) WITHOUT ROWID""")
        db.execSQL("CREATE INDEX by_source ON blocked(account, source, local)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun load(account: String, hidden: MessageBlockIndex, history: MessageBlockIndex) {
        readableDatabase.rawQuery(
            "SELECT talker,server,local,hidden FROM blocked WHERE account=? ORDER BY talker",
            arrayOf(account)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val id = BlockedId(cursor.getString(0), cursor.getLong(1), cursor.getLong(2))
                if (cursor.getInt(3) == 1) hidden.put(id) else history.put(id)
            }
        }
    }

    fun save(account: String, rows: Collection<Row>) {
        if (rows.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.compileStatement("INSERT OR IGNORE INTO blocked VALUES(?,?,?,?,?,?,?,?)").use { statement ->
                statement.bindString(1, account)
                for ((id, sender, type, source, hidden) in rows) {
                    statement.bindString(2, id.talker)
                    statement.bindLong(3, id.server)
                    statement.bindLong(4, id.local)
                    statement.bindString(5, sender)
                    statement.bindLong(6, type.toLong())
                    statement.bindString(7, source)
                    statement.bindLong(8, if (hidden) 1L else 0L)
                    statement.executeInsert()
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun restoreAll(account: String) {
        writableDatabase.execSQL("UPDATE blocked SET hidden=0 WHERE account=? AND hidden=1", arrayOf(account))
    }

    /** 按真实的入库表分批核对，读取失败时保留当前标记，不能将失败误当成聊天记录被清空。 */
    fun reconcile(
        account: String,
        rules: MessageBlockRules?,
        deletedFrom: String?,
        onChanged: (BlockedId, Boolean) -> Unit
    ) {
        val api = WeChatApis.database() ?: return
        val filter = if (deletedFrom != null) "source=?" else "hidden=1"
        val args = if (deletedFrom != null) arrayOf(account, deletedFrom) else arrayOf(account)
        val sources = mutableListOf<String>()
        readableDatabase.rawQuery("SELECT DISTINCT source FROM blocked WHERE account=? AND $filter", args).use {
            while (it.moveToNext()) sources += it.getString(0)
        }
        for (source in sources) {
            val table = api.quoteTable(source)
            if (table.isBlank()) continue
            var lastId = 0L
            while (true) {
                val rows = mutableListOf<Row>()
                val condition = if (deletedFrom == null) "AND hidden=1" else ""
                readableDatabase.rawQuery(
                    "SELECT talker,server,local,sender,type FROM blocked WHERE account=? AND source=? " +
                        "AND local>? $condition ORDER BY local LIMIT 300",
                    arrayOf(account, source, lastId.toString())
                ).use { cursor ->
                    while (cursor.moveToNext()) {
                        val id = BlockedId(cursor.getString(0), cursor.getLong(1), cursor.getLong(2))
                        rows += Row(id, cursor.getString(3), cursor.getInt(4), source)
                    }
                }
                if (rows.isEmpty()) break
                lastId = rows.last().id.local
                val placeholders = rows.joinToString(",") { "?" }
                val columns = if (rules == null) "" else ",content"
                val query = "SELECT talker,msgSvrId,msgId$columns FROM $table WHERE msgId IN ($placeholders)"
                val remaining = rows.associateByTo(mutableMapOf()) { it.id }
                val released = mutableListOf<BlockedId>()
                val cursor = api.rawQuery(query, rows.map { it.id.local.toString() }.toTypedArray()) ?: continue
                cursor.use {
                    while (it.moveToNext()) {
                        val id = BlockedId(it.getString(0).orEmpty(), it.getLong(1), it.getLong(2))
                        val row = remaining.remove(id) ?: continue
                        if (rules == null) continue
                        val content = it.getString(3).orEmpty()
                        val parsed = WeChatParsedMessage(
                            content, "", id.talker, account, row.sender, id.talker, "", "",
                            false, false, row.type, 0L, id.server, "", account
                        )
                        if (!rules.matches(parsed)) released += id
                    }
                }
                if (remaining.isEmpty() && released.isEmpty()) continue
                val db = writableDatabase
                db.beginTransaction()
                try {
                    for (id in remaining.keys) {
                        db.execSQL("DELETE FROM blocked WHERE account=? AND talker=? AND server=?",
                            arrayOf<Any>(account, id.talker, id.server))
                    }
                    for (id in released) {
                        db.execSQL("UPDATE blocked SET hidden=0 WHERE account=? AND talker=? AND server=?",
                            arrayOf<Any>(account, id.talker, id.server))
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
                for (id in remaining.keys) onChanged(id, true)
                for (id in released) onChanged(id, false)
            }
        }
    }
}
