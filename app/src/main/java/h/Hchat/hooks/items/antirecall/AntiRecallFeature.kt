package h.Hchat.hooks.items.antirecall

import android.content.ContentValues
import h.Hchat.dexkit.DexMethodCache
import h.Hchat.event.Events
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.api.model.WeChatMessage
import h.Hchat.hooks.api.model.WeChatMessageTypes
import h.Hchat.hooks.api.model.WeChatRecalledMessage
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.hooks.items.messageblock.MessageBlockRuntime
import h.Hchat.preferences.HchatStorage
import h.Hchat.utils.KavaReflector
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import org.luckypray.dexkit.result.FieldUsingType
import org.luckypray.dexkit.result.MethodData
import org.luckypray.dexkit.wrap.DexField

class AntiRecallFeature : BaseFeature() {
    private val handledRecalls = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val publishedRecallEvents = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val messageCache = ConcurrentHashMap<String, WeChatMessage>()
    private val selfRecallMsgIds = Collections.newSetFromMap(ConcurrentHashMap<Long, Boolean>())
    private val rawMessageRows = ConcurrentHashMap<Long, Map<String, Any>>()
    private var methodCachePrefs: android.content.SharedPreferences? = null
    @Volatile private var revokeEntryInstalled = false
    @Volatile private var messageStorageHookInstalled = false
    @Volatile private var selfRecallStorage: SelfRecallStorage? = null
    @Volatile private var msgProcessingHookInstalled = false
    @Volatile private var selfRecallMediaCleanupHookInstalled = false
    @Volatile private var selfRecallFileCleanupHookInstalled = false
    @Volatile private var selfRecallFileCleanupRunners: Set<String> = emptySet()

    override fun featureId(): String = ID

    override fun name(): String = "防撤回"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(AntiRecallSettingsProvider())
    }

    override fun onFeatureInstall(context: FeatureContext) {
        methodCachePrefs = DexMethodCache.prefs(context.hostContext(), "Hchat_anti_recall_method_cache")
        installMessageCache()
        subscribe(Events.BeforeSwipeQuote::class.java) { event ->
            repairRetainedQuote(context, event)
        }
        installSelfRecallUpdateHook(context)
        scheduleDexHooks(context)
        subscribe(Events.DexReady::class.java) {
            scheduleDexHooks(context)
        }
    }

    private fun scheduleDexHooks(context: FeatureContext) {
        DexInstallScheduler.schedule(ID, name()) {
            installDexHooks(context)
        }
    }

    @Synchronized
    private fun installDexHooks(context: FeatureContext): Boolean {
        val revokeEntries = locateRevokeEntries(context)
        installMsgProcessingClearHook(context)
        if (selfRecallStorage == null) selfRecallStorage = locateSelfRecallStorage(context)
        installSelfRecallMediaCleanupHook(context)
        installSelfRecallFileCleanupHook(context)
        installMessageStorageRevokeHook(context, revokeEntries)
        if (!revokeEntryInstalled) {
            var installed = false
            revokeEntries.map { it.method }.forEach { method ->
                try {
                    HookRegistry.get().intercept(method, "${ID}.revoke_entry") { chain ->
                        val args = chain.args.toTypedArray()
                        val talker = args.getOrNull(0) as? String ?: ""
                        val xmlSvrId = (args.getOrNull(1) as? Number)?.toLong() ?: 0L
                        val replaceMsg = args.getOrNull(3) as? String ?: ""
                        val payload = args.getOrNull(2)
                        val recallTime = resolveRecallEventTime(payload)
                        val payloadInfo = parseRevokePayload(talker, xmlSvrId, payload, replaceMsg)
                        val svrId = xmlSvrId.takeIf { it > 0L } ?: payloadInfo?.originSvrId ?: 0L
                        val recalledInfo = resolveRecalledInfo(talker, svrId, payloadInfo)
                        val hidden = MessageBlockRuntime.isHidden(talker, svrId, recalledInfo?.message?.msgId ?: 0L)
                        if (!hidden) publishRecallEvent(context, talker, svrId, recalledInfo)
                        if (!isAntiRecallEnabled(context)) {
                            return@intercept chain.proceed()
                        }
                        val handledKey = cacheKey(talker, svrId)
                        if (!isHandled(handledKey)) {
                            if (!handleRecall(context, talker, svrId, recalledInfo, recallTime, hidden)) {
                                return@intercept chain.proceed()
                            }
                            markHandled(handledKey)
                        }
                        null
                    }
                    installed = true
                } catch (e: Throwable) {
                    logError("防撤回入口Hook安装失败", e)
                }
            }
            revokeEntryInstalled = installed
            if (revokeEntries.isEmpty()) {
                logError("防撤回入口未找到", null)
            }
        }
        return revokeEntryInstalled &&
            messageStorageHookInstalled &&
            selfRecallMediaCleanupHookInstalled
    }

    private fun publishRecallEvent(
        context: FeatureContext,
        talker: String,
        svrId: Long,
        info: WeChatRecalledMessage?
    ) {
        if (talker.isBlank() || svrId <= 0L) return
        val sourceMessage = info?.message?.takeIf { it.talker == talker && it.msgSvrId == svrId && !it.isSystem() }
        val key = cacheKey(talker, svrId)
        if (!publishedRecallEvents.add(key)) return
        context.eventBus().post(
            Events.MessageRecalled(
                talker = talker,
                sourceMsgId = sourceMessage?.msgId ?: 0L,
                sourceMsgSvrId = sourceMessage?.msgSvrId ?: 0L,
                lookupSvrIds = setOf(svrId)
            )
        )
        if (publishedRecallEvents.size > MAX_CACHED_MESSAGES) {
            publishedRecallEvents.take((publishedRecallEvents.size - MAX_CACHED_MESSAGES).coerceAtLeast(0))
                .forEach { publishedRecallEvents.remove(it) }
        }
    }

    private fun methodCacheKey(context: FeatureContext): String {
        return DexMethodCache.runtimeKey(context.hostContext(), context.hostClassLoader())
    }

    private fun handleRecall(
        context: FeatureContext,
        talker: String,
        svrId: Long,
        recalledInfo: WeChatRecalledMessage?,
        recallTime: Long,
        hidden: Boolean
    ): Boolean {
        val selfRecall = isSelfRecall(recalledInfo)
        if (selfRecall && !keepSelfRecallEnabled(context)) return false
        if (selfRecall) markSelfRecallMessage(recalledInfo)
        if (!hidden && showNoticeEnabled(context)) {
            insertLocalNotice(context, talker, svrId, recalledInfo, recallTime, selfRecall)
        }
        return true
    }

    private fun installMessageCache() {
        trackSubscription(WeChatApis.messageEvents()?.subscribeMessage { event ->
            rememberMessage(event)
        })
        trackSubscription(WeChatApis.messageChanges()?.subscribe { change ->
            rememberMessage(change?.message)
        })
    }

    private fun rememberMessage(event: Events.MessageReceived?) {
        if (event == null || event.msgSvrId <= 0L || event.talker.isNullOrBlank()) return
        rememberMessage(
            WeChatMessage.transient(
                event.talker,
                event.sender,
                event.content,
                if (event.createTimeSeconds > 0L) event.createTimeSeconds * 1000L else 0L,
                event.outgoing,
                event.msgType?.toIntOrNull() ?: 0,
                event.msgSvrId,
                event.msgSource,
                event.selfWxId
            )
        )
    }

    private fun rememberMessage(message: WeChatMessage?) {
        if (message == null || message.talker.isBlank() || message.msgSvrId <= 0L) return
        if (message.isSystem() || message.createTime <= 0L) return
        // 协议通知只有秒级时间，优先保留已落库的毫秒时间和本地 ID。
        messageCache.compute(cacheKey(message.talker, message.msgSvrId)) { _, previous ->
            if (previous != null && previous.msgId > 0L && message.msgId <= 0L) previous else message
        }
        if (messageCache.size > MAX_CACHED_MESSAGES) {
            messageCache.keys.take((messageCache.size - MAX_CACHED_MESSAGES).coerceAtLeast(0)).forEach { messageCache.remove(it) }
        }
    }

    private fun installMessageStorageRevokeHook(context: FeatureContext, revokeEntries: List<RevokeEntry>) {
        if (messageStorageHookInstalled) return
        val methods = (locateMessageStorageUpdateMethods(context, revokeEntries) +
            listOfNotNull(selfRecallStorage?.update)).distinct()
        var installed = methods.isNotEmpty()
        methods.forEach { method ->
            try {
                HookRegistry.get().intercept(method, "${ID}.message_storage_revoke") { chain ->
                    if (!isAntiRecallEnabled(context) || !keepSelfRecallEnabled(context)) {
                        return@intercept chain.proceed()
                    }
                    val msgId = (chain.args.getOrNull(0) as? Number)?.toLong()
                        ?: return@intercept chain.proceed()
                    val msg = chain.args.getOrNull(1)
                        ?: return@intercept chain.proceed()
                    val type = messageObjectType(msg)
                    val storage = selfRecallStorage
                    if (storage != null && method == storage.update && storage.isMarked(msg) &&
                        msgId > 0L && messageObjectMsgId(msg) == msgId
                    ) {
                        // 构造请求时原消息类型还未改变，回包时微信已把 isSend 改为 0；8.0.80/81 批量撤回走 RevokeMsgHandler 协程。
                        val stack = Throwable().stackTrace
                        val callbackCaller = stack.firstOrNull { it.className == storage.callback.declaringClass.name }
                        val batchCaller = storage.batchHandlerClassName?.let { batchClass ->
                            stack.firstOrNull { it.className == batchClass }
                        }
                        val request = (callbackCaller?.methodName == "<init>" && messageObjectIsSend(msg)) ||
                            (batchCaller != null && !isWechatRecallType(type) && messageObjectIsSend(msg))
                        val reply = (callbackCaller?.methodName == storage.callback.name && isWechatRecallType(type)) ||
                            (batchCaller != null && isWechatRecallType(type))
                        if (request || reply) {
                            storage.clearMark(msg)
                            if (reply) markSelfRecallMsgId(msgId)
                            return@intercept blockedReturnValue(method)
                        }
                    }
                    if (!isWechatRecallType(type)) return@intercept chain.proceed()
                    val outgoing = selfRecallMsgIds.contains(msgId) || messageObjectIsSend(msg)
                    if (!outgoing) return@intercept chain.proceed()
                    markSelfRecallMsgId(msgId)
                    blockedReturnValue(method)
                }
            } catch (e: Throwable) {
                installed = false
                logError("自己撤回消息存储Hook安装失败 $method", e)
            }
        }
        messageStorageHookInstalled = installed && selfRecallStorage != null
        if (methods.isEmpty()) {
            logError("自己撤回消息存储Hook未找到", null)
        }
    }

    private fun repairRetainedQuote(context: FeatureContext, event: Events.BeforeSwipeQuote) {
        val storage = selfRecallStorage ?: return
        val row = event.message?.takeIf { storage.update.parameterTypes[1].isInstance(it) }
        if (row != null && !storage.isMarked(row)) return
        if (!isAntiRecallEnabled(context) || !keepSelfRecallEnabled(context)) return
        val expectedSvrId = row?.let { retainedMessageSvrId(it, event) ?: return }
        // 引用栏和发送时都会重新读库，写回时使用刚读取并核对过身份的原生消息。
        val db = WeChatApis.database() ?: return
        val current = db.nativeMessageById(event.talker, event.msgId) ?: return
        val svrId = retainedMessageSvrId(current, event) ?: return
        if (expectedSvrId != null && expectedSvrId != svrId) return
        if (storage.isMarked(current)) {
            val owner = db.storageObjectForMethod(storage.update) ?: return
            if (!storage.repair(owner, current, event.msgId)) return
        }
        if (row != null && row !== current) storage.clearMark(row)
    }

    private fun retainedMessageSvrId(msg: Any, event: Events.BeforeSwipeQuote): Long? {
        val type = messageObjectType(msg)
        if (type <= 0 || WeChatMessageTypes.isSystem(type) || !messageObjectIsSend(msg)) return null
        if (messageObjectMsgId(msg) != event.msgId || KavaReflector.readField(msg, "field_talker") != event.talker) return null
        return (KavaReflector.readField(msg, "field_msgSvrId") as? Long)?.takeIf { it > 0L }
    }

    private fun installMsgProcessingClearHook(context: FeatureContext) {
        if (msgProcessingHookInstalled) return
        val methods = locateMsgProcessingClearMethods(context)
        var installed = false
        methods.forEach { method ->
            try {
                HookRegistry.get().intercept(method, "${ID}.message_processing_clear") { chain ->
                    if (isAntiRecallEnabled(context) && keepSelfRecallEnabled(context) &&
                        shouldBlockMsgProcessingClear(chain.args.toTypedArray())
                    ) {
                        null
                    } else {
                        chain.proceed()
                    }
                }
                installed = true
            } catch (e: Throwable) {
                logError("媒体处理信息清理Hook安装失败", e)
            }
        }
        msgProcessingHookInstalled = installed
    }

    private fun installSelfRecallMediaCleanupHook(context: FeatureContext) {
        if (selfRecallMediaCleanupHookInstalled) return
        val methods = selfRecallStorage?.mediaCleanup?.takeIf { it.isNotEmpty() }
            ?: locateSelfRecallMediaCleanupMethods(context)
        var installed = false
        methods.forEach { method ->
            try {
                HookRegistry.get().intercept(method, "${ID}.self_recall_media_cleanup") { chain ->
                    if (isAntiRecallEnabled(context) && keepSelfRecallEnabled(context) &&
                        shouldBlockSelfRecallMediaCleanup(chain.args.toTypedArray())
                    ) {
                        null
                    } else {
                        chain.proceed()
                    }
                }
                installed = true
            } catch (e: Throwable) {
                logError("自己撤回媒体清理Hook安装失败 $method", e)
            }
        }
        selfRecallMediaCleanupHookInstalled = installed
        if (methods.isEmpty()) {
            logError("自己撤回媒体清理方法未找到", null)
        }
    }

    private fun installSelfRecallFileCleanupHook(context: FeatureContext) {
        if (selfRecallFileCleanupHookInstalled) return
        val target = locateSelfRecallFileCleanup(context) ?: return
        selfRecallFileCleanupRunners = target.runnerClasses
        var installed = false
        target.deleteMethods.forEach { method ->
            try {
                HookRegistry.get().intercept(method, "${ID}.self_recall_file_cleanup") { chain ->
                    if (isAntiRecallEnabled(context) && keepSelfRecallEnabled(context) &&
                        shouldBlockSelfRecallFileCleanup(chain.args.toTypedArray())
                    ) {
                        null
                    } else {
                        chain.proceed()
                    }
                }
                installed = true
            } catch (e: Throwable) {
                logError("自己撤回文件附件清理Hook安装失败 $method", e)
            }
        }
        selfRecallFileCleanupHookInstalled = installed
    }

    private fun locateMessageStorageUpdateMethods(
        context: FeatureContext,
        revokeEntries: List<RevokeEntry>
    ): List<Method> {
        loadCachedMethods(context, "message_storage_update")
            .filter { isMessageStorageUpdateMethod(it) }
            .takeIf { it.isNotEmpty() }
            ?.let { return it }
        val result = LinkedHashSet<Method>()
        for (entry in revokeEntries) {
            val data = entry.data ?: runCatching { context.dexKitBridge().getMethodData(entry.method) }.getOrNull()
                ?: continue
            val invokes = runCatching { data.invokes }.getOrDefault(emptyList())
            for (invoke in invokes) {
                val method = runCatching { invoke.getMethodInstance(context.hostClassLoader()) }.getOrNull()
                    ?: continue
                if (isMessageStorageUpdateMethod(method)) result.add(method)
            }
        }
        val methods = result.toList()
        saveCachedMethods(context, "message_storage_update", methods)
        return methods
    }

    private fun isMessageStorageUpdateMethod(method: Method): Boolean {
        if (KavaReflector.isAbstract(method) || KavaReflector.isStatic(method)) return false
        val types = method.parameterTypes
        if (types.size != 2 && types.size != 3) return false
        if (types[0] != java.lang.Long.TYPE) return false
        if (!isWechatMessageClass(types[1])) return false
        if (types.size == 3 && types[2] != java.lang.Boolean.TYPE && types[2] != java.lang.Boolean::class.java) return false
        return method.returnType == java.lang.Integer.TYPE ||
            method.returnType == java.lang.Boolean.TYPE ||
            method.returnType == Void.TYPE
    }

    private fun blockedReturnValue(method: Method): Any? {
        return when (method.returnType) {
            java.lang.Integer.TYPE -> 0
            java.lang.Boolean.TYPE -> false
            else -> null
        }
    }

    private fun isWechatMessageClass(clazz: Class<*>): Boolean {
        return KavaReflector.findMethod(clazz, "getMsgId") != null &&
            KavaReflector.findMethod(clazz, "getType") != null &&
            KavaReflector.findMethod(clazz, "setType", java.lang.Integer.TYPE) != null
    }

    private fun messageObjectType(msg: Any): Int {
        return runCatching {
            KavaReflector.invoke(KavaReflector.findMethod(msg.javaClass, "getType"), msg) as? Number
        }.getOrNull()?.toInt() ?: 0
    }

    private fun messageObjectIsSend(msg: Any): Boolean {
        for (name in arrayOf("isSend", "field_isSend")) {
            val value = KavaReflector.readField(msg, name)
            if ((value as? Number)?.toInt() == 1) return true
        }
        return false
    }

    private fun messageObjectMsgId(msg: Any): Long {
        runCatching {
            val method = KavaReflector.findMethod(msg.javaClass, "getMsgId")
            val value = KavaReflector.invoke(method, msg)
            if (value is Number) return value.toLong()
        }
        for (name in arrayOf("msgId", "field_msgId")) {
            val value = KavaReflector.readField(msg, name)
            if (value is Number) return value.toLong()
        }
        return 0L
    }

    private fun shouldBlockMsgProcessingClear(args: Array<Any?>?): Boolean {
        if (args.isNullOrEmpty()) return false
        val first = args[0]
        if (first != null && isWechatMessageClass(first.javaClass)) {
            val msgId = messageObjectMsgId(first)
            val type = messageObjectType(first)
            if (selfRecallMsgIds.contains(msgId) && isRetainableSelfRecallMessageType(type)) {
                return true
            }
        }
        if (args.size >= 2 && first is String) {
            val msgId = (args[1] as? Number)?.toLong() ?: 0L
            return msgId > 0L && selfRecallMsgIds.contains(msgId)
        }
        return false
    }

    internal fun shouldBlockSelfRecallMediaCleanup(args: Array<Any?>?): Boolean {
        if (args == null || args.size < 2) return false
        val msg = args[0] ?: return false
        if (!isWechatMessageClass(msg.javaClass)) return false
        if (args[1] != false) return false
        val isRevokeReason = if (args.size >= 3 && args[2] is Enum<*>) {
            (args[2] as Enum<*>).name == "REVOKE"
        } else {
            isInSelfRecallFlow()
        }
        if (!isRevokeReason) return false
        val type = messageObjectType(msg)
        if (!isRetainableSelfRecallMessageType(type)) return false
        val msgId = messageObjectMsgId(msg)
        val outgoing = selfRecallMsgIds.contains(msgId) || messageObjectIsSend(msg)
        if (!outgoing) return false
        markSelfRecallMsgId(msgId)
        return true
    }

    internal fun shouldBlockSelfRecallFileCleanup(args: Array<Any?>?): Boolean {
        if (args.isNullOrEmpty()) return false
        if (!isInSelfRecallFileCleanupRunner()) return false
        val msgId = (args[0] as? Number)?.toLong() ?: 0L
        if (msgId > 0L) markSelfRecallMsgId(msgId)
        return true
    }

    private fun isInSelfRecallFlow(): Boolean {
        val storage = selfRecallStorage
        val callbackClass = storage?.callback?.declaringClass?.name
        val callbackName = storage?.callback?.name
        val batchClass = storage?.batchHandlerClassName
        return Throwable().stackTrace.any { element ->
            (callbackClass != null && element.className == callbackClass && element.methodName == callbackName) ||
                (batchClass != null && element.className == batchClass) ||
                (element.methodName == "onGYNetEnd" && element.className.startsWith("com.tencent.mm.modelsimple."))
        }
    }

    private fun isInSelfRecallFileCleanupRunner(): Boolean {
        val runners = selfRecallFileCleanupRunners
        if (runners.isEmpty()) return false
        return Throwable().stackTrace.any { element -> runners.contains(element.className) }
    }

    private fun installSelfRecallUpdateHook(context: FeatureContext) {
        var count = 0
        count += hookDatabaseUpdates("com.tencent.wcdb.database.SQLiteDatabase", context)
        count += hookDatabaseUpdates("android.database.sqlite.SQLiteDatabase", context)
    }

    private fun hookDatabaseUpdates(className: String, context: FeatureContext): Int {
        val dbClass = KavaReflector.loadClass(className, context.hostClassLoader())
            ?: return 0
        var count = 0
        for (method in KavaReflector.declaredMethods(dbClass)) {
            if (!isUpdateMethod(method)) continue
            HookRegistry.get().intercept(method, "${ID}.database_update") { chain ->
                if (isAntiRecallEnabled(context) && keepSelfRecallEnabled(context)) {
                    fixSelfRecallUpdateValues(chain.args.toTypedArray())
                }
                chain.proceed()
            }
            count++
        }
        return count
    }

    private fun isUpdateMethod(method: Method): Boolean {
        if (method.returnType != Integer.TYPE) return false
        if (method.name != "update" && method.name != "updateWithOnConflict") return false
        return method.parameterTypes.any { ContentValues::class.java.isAssignableFrom(it) }
    }

    private fun fixSelfRecallUpdateValues(args: Array<Any?>?): Boolean {
        if (args == null) return false
        val table = tableArg(args)
        if (!isMessageTable(table)) return false
        val values = contentValuesArg(args) ?: return false
        val content = values.getAsString("content").orEmpty()
        val type = runCatching { values.getAsInteger("type") ?: 0 }.getOrDefault(0)
        if (!isWechatRecallType(type) && !content.contains("撤回") && !content.contains("revokemsg", ignoreCase = true)) {
            return false
        }
        val msgId = msgIdFromWhere(whereClauseArg(args), stringArrayArg(args))
        if (msgId <= 0L) return false
        val rawRow = rawMessageRows[msgId] ?: queryRawMessageRow(table, msgId)?.also {
            rememberRawMessageRow(msgId, it)
        }
        val original = WeChatApis.messageStore()?.getMessageById(msgId)
        val self = selfRecallMsgIds.contains(msgId) || original?.isSend() == true
        if (self) {
            markSelfRecallMsgId(msgId)
            restoreRawRow(values, rawRow)
            values.put("type", original?.type?.takeIf { it > 0 && !isWechatRecallType(it) } ?: 1)
            values.put("isSend", original?.isSend ?: 1)
            if (original != null && original.status > 0) values.put("status", original.status)
            if (original != null) {
                if (original.imagePath.isNotBlank()) values.put("imgPath", original.imagePath)
                if (original.reserved.isNotBlank()) values.put("reserved", original.reserved)
                if (original.translatedContent.isNotBlank()) values.put("transContent", original.translatedContent)
                if (original.msgSource.isNotBlank()) values.put("msgSource", original.msgSource)
                values.put("flag", original.flag)
            }
            if (content.contains("撤回") || content.contains("revokemsg", ignoreCase = true)) {
                val originalContent = original?.content.orEmpty()
                if (originalContent.isNotBlank()) values.put("content", originalContent)
            }
        }
        return self
    }

    private fun queryRawMessageRow(table: String, msgId: Long): Map<String, Any>? {
        val db = WeChatApis.database() ?: return null
        queryRawMessageRowInTable(table, msgId)?.let { return it }
        for (candidate in db.messageTables()) {
            queryRawMessageRowInTable(candidate, msgId)?.let { return it }
        }
        return queryRawMessageRowInTable("message", msgId)
    }

    private fun queryRawMessageRowInTable(table: String, msgId: Long): Map<String, Any>? {
        if (table.isBlank()) return null
        val db = WeChatApis.database() ?: return null
        return runCatching {
            db.query(
                "SELECT * FROM ${quoteSqlName(table)} WHERE msgId=? LIMIT 1",
                arrayOf(msgId.toString())
            ).firstOrNull()
        }.getOrNull()
    }

    private fun restoreRawRow(values: ContentValues, rawRow: Map<String, Any>?) {
        if (rawRow == null) return
        for ((key, value) in rawRow) {
            if (key.isBlank() || NEVER_RESTORE_COLUMNS.contains(key.lowercase(Locale.US))) continue
            putContentValue(values, key, value)
        }
    }

    private fun putContentValue(values: ContentValues, key: String, value: Any) {
        when (value) {
            is ByteArray -> values.put(key, value)
            is String -> values.put(key, value)
            is Int -> values.put(key, value)
            is Long -> values.put(key, value)
            is Short -> values.put(key, value)
            is Float -> values.put(key, value)
            is Double -> values.put(key, value)
            is Boolean -> values.put(key, value)
            else -> values.put(key, value.toString())
        }
    }

    private fun markSelfRecallMessage(info: WeChatRecalledMessage?) {
        val msgId = info?.message?.msgId ?: 0L
        if (msgId > 0L) markSelfRecallMsgId(msgId)
    }

    private fun markSelfRecallMsgId(msgId: Long) {
        if (msgId <= 0L) return
        selfRecallMsgIds.add(msgId)
        if (selfRecallMsgIds.size > MAX_CACHED_MESSAGES) {
            selfRecallMsgIds.take((selfRecallMsgIds.size - MAX_CACHED_MESSAGES).coerceAtLeast(0)).forEach { selfRecallMsgIds.remove(it) }
        }
    }

    private fun rememberRawMessageRow(msgId: Long, row: Map<String, Any>) {
        synchronized(rawMessageRows) {
            rawMessageRows[msgId] = row
            val keys = rawMessageRows.keys.iterator()
            while (rawMessageRows.size > MAX_CACHED_MESSAGES && keys.hasNext()) {
                rawMessageRows.remove(keys.next())
            }
        }
    }

    private fun insertLocalNotice(
        context: FeatureContext,
        talker: String,
        svrId: Long,
        recalledInfo: WeChatRecalledMessage?,
        recallTime: Long,
        selfRecall: Boolean
    ) {
        if (talker.isBlank() || svrId <= 0L) {
            h.Hchat.utils.HLog.e("$TAG 插入提示失败: talker/newmsgid为空 talker=$talker newmsgid=$svrId")
            return
        }
        val localMessages = WeChatApis.localMessages()
        if (localMessages == null) {
            h.Hchat.utils.HLog.e("$TAG 插入提示失败: LocalMessage API为空")
            return
        }
        localMessages.ensureReady()
        val targetCreateTime = normalizeMillis(recalledInfo?.message?.createTime ?: 0L)
        if (targetCreateTime <= 0L) {
            h.Hchat.utils.HLog.e(
                "$TAG 插入提示失败: 未定位原消息时间 talker=$talker id=$svrId " +
                    "origin=${recalledInfo?.originSvrId ?: 0L} new=${recalledInfo?.newMsgId ?: 0L}"
            )
            return
        }
        val notice = if (selfRecall) {
            AntiRecallSettings.SELF_NOTICE_TEXT
        } else {
            noticeText(context, talker, recalledInfo, targetCreateTime, recallTime)
        }
        // 下一毫秒已有消息时，与原消息同毫秒，按本地 msgId 排到原消息之后。
        val next = WeChatApis.messageStore()?.getMessagesAfter(talker, targetCreateTime, 1)?.firstOrNull()
        val insertTime = if (next?.talker == talker && next.createTime == targetCreateTime + 1L) {
            targetCreateTime
        } else {
            targetCreateTime + 1L
        }
        val result = localMessages.insertSystemMessageAt(talker, notice, insertTime)
        if (result <= 0L) {
            h.Hchat.utils.HLog.e("$TAG 插入提示失败: talker=$talker newmsgid=$svrId")
        }
    }

    private fun resolveRecalledInfo(
        talker: String,
        svrId: Long,
        payloadInfo: WeChatRecalledMessage?
    ): WeChatRecalledMessage? {
        if (talker.isBlank() || svrId <= 0L) return payloadInfo
        // 六参数入口传入 revokemsg.newmsgid，按目标会话和原消息服务端 ID 查找。
        val stored = WeChatApis.messageStore()?.getMessageBySvrId(talker, svrId)?.takeIf {
            it.talker == talker && it.msgSvrId == svrId && it.createTime > 0L && !it.isSystem()
        }
        val message = stored ?: messageCache[cacheKey(talker, svrId)] ?: return payloadInfo
        val source = WeChatRecalledMessage.fromMessage(message)
        return payloadInfo?.merge(source) ?: source
    }

    private fun normalizeMillis(createTime: Long): Long {
        return if (createTime > 0L && createTime < 10_000_000_000L) createTime * 1000L else createTime
    }

    private fun noticeText(
        context: FeatureContext,
        talker: String,
        recalledInfo: WeChatRecalledMessage?,
        sendTime: Long,
        recallTime: Long
    ): String {
        val savedTemplate = HchatStorage.preferences(context.hostContext(), AntiRecallSettings.PREFS_NAME)
            .getString(AntiRecallSettings.KEY_NOTICE_TEXT, AntiRecallSettings.DEFAULT_NOTICE_TEXT)
            ?.takeIf { it.isNotBlank() }
            ?: AntiRecallSettings.DEFAULT_NOTICE_TEXT
        val template = normalizeNoticeTemplate(savedTemplate)
        val timeFormat = noticeTimeFormat(context)
        val name = recallName(talker, recalledInfo)
        val content = recallText(recalledInfo)
        val result = template
            .replace(AntiRecallSettings.VAR_RECALLER_NAME, name)
            .replace(AntiRecallSettings.VAR_RECALL_TEXT, content)
            .replace(AntiRecallSettings.VAR_SEND_TIME, formatNoticeTime(sendTime, timeFormat))
            .replace(AntiRecallSettings.VAR_RECALL_TIME, formatNoticeTime(recallTime, timeFormat))
        return result
    }

    private fun resolveRecallEventTime(payload: Any?): Long {
        val addMsg = KavaReflector.readField(payload, "a")
        val selfWxId = WeChatApis.account()?.selfWxId().orEmpty()
        val createTimeSeconds = runCatching {
            WeChatApis.messageParser()?.parseAddMsg(addMsg, selfWxId)?.createTimeSeconds ?: 0L
        }.getOrDefault(0L)
        return normalizeMillis(createTimeSeconds).takeIf { it > 0L } ?: System.currentTimeMillis()
    }

    private fun noticeTimeFormat(context: FeatureContext): String {
        return HchatStorage.preferences(context.hostContext(), AntiRecallSettings.PREFS_NAME)
            .getString(
                AntiRecallSettings.KEY_NOTICE_TIME_FORMAT,
                AntiRecallSettings.DEFAULT_NOTICE_TIME_FORMAT
            )
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: AntiRecallSettings.DEFAULT_NOTICE_TIME_FORMAT
    }

    private fun formatNoticeTime(time: Long, pattern: String): String {
        if (time <= 0L) return ""
        return runCatching {
            SimpleDateFormat(pattern, Locale.getDefault()).format(Date(time))
        }.getOrElse {
            SimpleDateFormat(AntiRecallSettings.DEFAULT_NOTICE_TIME_FORMAT, Locale.getDefault())
                .format(Date(time))
        }
    }

    private fun normalizeNoticeTemplate(template: String): String {
        return if (template == AntiRecallSettings.LEGACY_NOTICE_TEXT) {
            AntiRecallSettings.DEFAULT_NOTICE_TEXT
        } else {
            template
        }
    }

    private fun recallName(talker: String, info: WeChatRecalledMessage?): String {
        val sender = cleanWxId(
            recalledSender(talker, info)
        )
        if (sender.isBlank()) return ""
        val users = WeChatApis.users()
        val name = if (talker.endsWith("@chatroom") || talker.endsWith("@im.chatroom")) {
            users?.displayNameInGroup(talker, sender)
        } else {
            privateRecallDisplayName(sender)
        }
        return name?.takeIf { it.isNotBlank() } ?: sender
    }

    private fun privateRecallDisplayName(wxId: String): String {
        val contact = WeChatApis.contacts()?.getContact(wxId)
        return firstNotBlank(contact?.remarkName, contact?.nickname, WeChatApis.users()?.displayName(wxId))
    }

    private fun recalledSender(talker: String, info: WeChatRecalledMessage?): String {
        val infoSender = info?.bestSender()?.takeIf { it.isNotBlank() && isUsefulSender(talker, it) }
        if (infoSender != null) return infoSender
        val message = info?.message
        val direct = message?.sendTalker()?.takeIf { it.isNotBlank() && isUsefulSender(talker, it) }
        if (direct != null) return direct
        val parsed = message?.let { messageSenderFromPayload(talker, it) }
        if (!parsed.isNullOrBlank()) return parsed
        val content = info?.bestContent().orEmpty()
        val prefixEnd = content.indexOf(":\n")
        if ((talker.endsWith("@chatroom") || talker.endsWith("@im.chatroom")) && prefixEnd > 0) {
            return content.substring(0, prefixEnd)
        }
        return ""
    }

    private fun messageSenderFromPayload(talker: String, message: WeChatMessage): String {
        val source = message.getMsgSource()
        val body = message.bodyContent()
        val reserved = message.reserved
        val candidates = arrayOf(
            WeChatMessage.xmlTag(body, "fromusername"),
            WeChatMessage.xmlTag(body, "fromusr"),
            WeChatMessage.xmlTag(body, "sender"),
            WeChatMessage.xmlTag(source, "fromusername"),
            WeChatMessage.xmlTag(source, "fromusr"),
            WeChatMessage.xmlTag(reserved, "fromusername"),
            WeChatMessage.xmlTag(reserved, "fromusr"),
            WeChatMessage.msgSourceValue(source, ".msgsource.fromusername"),
            WeChatMessage.msgSourceValue(source, "fromusername"),
            WeChatMessage.msgSourceValue(source, ".msgsource.fromusr"),
            WeChatMessage.msgSourceValue(source, "fromusr"),
            WeChatMessage.msgSourceValue(source, ".msgsource.sender"),
            WeChatMessage.msgSourceValue(source, "sender")
        )
        for (candidate in candidates) {
            val normalized = cleanWxId(candidate)
            if (normalized.isNotBlank() && isUsefulSender(talker, normalized)) {
                return normalized
            }
        }
        return ""
    }

    private fun recallText(info: WeChatRecalledMessage?): String {
        val message = info?.message ?: return ""
        val raw = when {
            message.isText() -> message.bodyContent()
            isQuoteRecallMessage(message) -> quoteRecallText(message)
            else -> ""
        }
        return raw
            .takeIf { it.isNotBlank() }
            ?.replace('\n', ' ')
            ?.trim()
            .orEmpty()
    }

    private fun isQuoteRecallMessage(message: WeChatMessage): Boolean {
        val raw = message.bodyContent()
        return message.isQuote() ||
            WeChatMessage.xmlTag(raw, "type") == "57" ||
            raw.contains("<refermsg>", ignoreCase = true)
    }

    private fun quoteRecallText(message: WeChatMessage): String {
        return WeChatMessage.xmlTag(message.bodyContent(), "title")
    }

    private fun cleanWxId(value: String): String {
        return value.substringBefore(":").trim()
    }

    private fun firstNotBlank(vararg values: String?): String {
        return values.firstOrNull { !it.isNullOrBlank() }.orEmpty()
    }

    private fun isHandled(key: String): Boolean {
        if (key.isBlank()) return false
        return handledRecalls.contains(key)
    }

    private fun markHandled(key: String) {
        if (key.isBlank()) return
        handledRecalls.add(key)
        if (handledRecalls.size > MAX_CACHED_MESSAGES) {
            handledRecalls.take((handledRecalls.size - MAX_CACHED_MESSAGES).coerceAtLeast(0)).forEach { handledRecalls.remove(it) }
        }
    }

    private fun cacheKey(talker: String, svrId: Long): String = "$talker:$svrId"

    private fun parseRevokePayload(
        talker: String,
        originSvrId: Long,
        payload: Any?,
        replaceMsg: String
    ): WeChatRecalledMessage? {
        val addMsg = KavaReflector.readField(payload, "a")
        val commandContent = decodeStringField(addMsg, "h")
        val rawFrom = decodeStringField(addMsg, "e")
        val from = when {
            isSelfRevokeText(replaceMsg) -> SELF_REVOKE_SENDER
            isUsefulSender(talker, rawFrom) -> rawFrom
            else -> revokeNameFromText(replaceMsg)
        }
        val to = decodeStringField(addMsg, "f")
        // AddMsg.r 属于撤回指令，原消息 ID 来自指令内部的 XML。
        val newMsgId = xmlLong(commandContent, "newmsgid")?.takeIf { it > 0L } ?: 0L
        val resolvedOrigin = originSvrId.takeIf { it > 0L } ?: newMsgId.takeIf { it > 0L }
            ?: xmlLong(commandContent, "msgid")?.takeIf { it > 0L } ?: 0L
        val flag = payloadFlag(payload)
        if (from.isBlank() && to.isBlank() && resolvedOrigin <= 0L && newMsgId <= 0L) {
            return null
        }
        return WeChatRecalledMessage(
            resolvedOrigin,
            newMsgId,
            talker,
            from,
            to,
            0L,
            "",
            "",
            flag,
            null
        )
    }

    private fun revokeNameFromText(text: String): String {
        if (text.isBlank()) return ""
        val quoted = Regex("[\"“](.*?)[\"”]\\s*撤回").find(text)
            ?.groupValues
            ?.getOrNull(1)
            ?.trim()
        if (!quoted.isNullOrBlank()) return quoted
        return text.substringBefore("撤回").trim().trim('"', '“', '”')
    }

    private fun isUsefulSender(talker: String, value: String): Boolean {
        if (value.isBlank()) return false
        if (isGroupTalker(talker) && value == talker) return false
        return !value.endsWith("@chatroom") && !value.endsWith("@im.chatroom")
    }

    private fun isSelfRecall(info: WeChatRecalledMessage?): Boolean {
        val message = info?.message
        if (message?.isSend() == true) return true
        val self = WeChatApis.account()?.selfWxId().orEmpty()
        val sender = cleanWxId(info?.bestSender().orEmpty())
        if (sender == SELF_REVOKE_SENDER || sender.startsWith("你撤回")) return true
        return self.isNotBlank() && sender == self
    }

    private fun isSelfRevokeText(text: String): Boolean {
        val raw = text.trim()
        return raw.startsWith("你撤回") || raw.startsWith("\"你\"撤回") || raw.startsWith("“你”撤回")
    }

    private fun isGroupTalker(talker: String): Boolean {
        return talker.endsWith("@chatroom") || talker.endsWith("@im.chatroom")
    }

    private fun isWechatRecallType(type: Int): Boolean {
        return type == RECALLED_MESSAGE_TYPE ||
            type == SELF_RECALLED_MESSAGE_TYPE ||
            type == MEDIA_RECALLED_MESSAGE_TYPE
    }

    private fun isRetainableSelfRecallMessageType(type: Int): Boolean {
        return type > 0 && !WeChatMessageTypes.isSystem(type) && !isWechatRecallType(type)
    }

    private fun payloadFlag(payload: Any?): Int {
        val value = KavaReflector.readField(payload, "c") ?: KavaReflector.readField(payload, "d")
        return (value as? Number)?.toInt() ?: 0
    }

    private fun tableArg(args: Array<Any?>): String {
        val first = args.firstOrNull() as? String
        if (!first.isNullOrBlank()) return first
        return args.filterIsInstance<String>().firstOrNull { isMessageTable(it) }.orEmpty()
    }

    private fun isMessageTable(value: String): Boolean {
        val table = value.trim('`', '"', '[', ']')
        return table.equals("message", ignoreCase = true) ||
            table.startsWith("message", ignoreCase = true) ||
            table.contains("message", ignoreCase = true)
    }

    private fun quoteSqlName(value: String): String {
        return "`${value.replace("`", "``")}`"
    }

    private fun contentValuesArg(args: Array<Any?>): ContentValues? {
        return args.firstOrNull { it is ContentValues } as? ContentValues
    }

    private fun whereClauseArg(args: Array<Any?>): String {
        var afterValues = false
        for (arg in args) {
            if (arg is ContentValues) {
                afterValues = true
                continue
            }
            if (afterValues && arg is String) return arg
        }
        return ""
    }

    private fun stringArrayArg(args: Array<Any?>): Array<String>? {
        return args.firstOrNull { it is Array<*> && it.javaClass.componentType == String::class.java } as? Array<String>
    }

    private fun msgIdFromWhere(whereClause: String, whereArgs: Array<String>?): Long {
        if (whereClause.isBlank() || whereArgs.isNullOrEmpty()) return 0L
        if (!whereClause.contains("msgId", ignoreCase = true)) return 0L
        return whereArgs.firstNotNullOfOrNull { it.toLongOrNull()?.takeIf { value -> value > 0L } } ?: 0L
    }

    private fun decodeStringField(target: Any?, fieldName: String): String {
        val value = KavaReflector.readField(target, fieldName) ?: return ""
        if (value is String) return value
        for (name in arrayOf("d", "e", "f", "g", "a")) {
            val inner = KavaReflector.readField(value, name)
            if (inner is String && inner.isNotBlank()) return inner
        }
        return ""
    }

    private fun xmlLong(xml: String, tag: String): Long? {
        if (xml.isBlank()) return null
        val value = Regex("<$tag\\b[^>]*>\\s*(.*?)\\s*</$tag>", RegexOption.IGNORE_CASE)
            .find(xml)
            ?.groupValues
            ?.getOrNull(1)
            ?.replace("<![CDATA[", "")
            ?.replace("]]>", "")
            ?.trim()
        return value?.toLongOrNull()
    }

    private fun locateRevokeEntries(context: FeatureContext): List<RevokeEntry> {
        loadCachedMethods(context, "revoke_entries")
            .filter { isRevokeEntry(it) }
            .takeIf { it.isNotEmpty() }
            ?.map { RevokeEntry(it, null) }
            ?.let { return it }
        val anchors = arrayOf(
            arrayOf("doRevokeMsg xmlSrvMsgId", "summerbadcr get a revoke"),
            arrayOf("MM_DATA_SYSCMD_NEWXML_SUBTYPE_REVOKE", ".sysmsg.revokemsg.newmsgid"),
            arrayOf("ashutest::[oneliang][xml parse]", ".sysmsg.revokemsg.replacemsg")
        )
        val result = LinkedHashMap<String, RevokeEntry>()
        for (strings in anchors) {
            for (entry in findRevokeEntriesByStrings(context, *strings)) {
                result[entry.method.toGenericString()] = entry
            }
            if (result.isNotEmpty()) break
        }
        saveCachedMethods(context, "revoke_entries", result.values.map { it.method })
        return result.values.toList()
    }

    private fun locateMsgProcessingClearMethods(context: FeatureContext): List<Method> {
        loadCachedMethods(context, "msg_processing_clear")
            .filter { isMsgProcessingClearByMessage(it) || isMsgProcessingClearByKey(it) }
            .takeIf { it.isNotEmpty() }
            ?.let { return it }
        return runCatching {
            val methods = context.dexKitBridge().findMethod(
                org.luckypray.dexkit.query.FindMethod().apply {
                    matcher(org.luckypray.dexkit.query.matchers.MethodMatcher().apply {
                        usingStrings(
                            listOf(
                                "MicroMsg.MsgProcessingManager",
                                "chris: can not parse from mmkv data!"
                            )
                        )
                    })
                }
            ).flatMap { data ->
                val owner = data.getMethodInstance(context.hostClassLoader()).declaringClass
                KavaReflector.declaredMethods(owner).filter { method ->
                    isMsgProcessingClearByMessage(method) || isMsgProcessingClearByKey(method)
                }
            }.distinctBy { it.toGenericString() }
            saveCachedMethods(context, "msg_processing_clear", methods)
            methods
        }.getOrElse {
            logError("定位媒体处理信息清理方法失败", it)
            emptyList()
        }
    }

    private fun locateSelfRecallStorage(context: FeatureContext): SelfRecallStorage? {
        val prefs = methodCachePrefs ?: return null
        val key = methodCacheKey(context)
        val loader = context.hostClassLoader()
        val cached = DexMethodCache.loadList(prefs, key, loader, "self_recall_storage_v2")
        if (cached.size >= 4 && cached[0].name == "onGYNetEnd" && isMessageStorageUpdateMethod(cached[1]) &&
            cached.drop(3).all(::isSelfRecallMediaCleanupMethod)
        ) {
            val field = prefs.getString("$key:self_recall_mark_v2", null)?.let {
                runCatching { DexField(it).getFieldInstance(loader) }.getOrNull()
            }
            if (field != null && field.type == Integer.TYPE && field.name != "field_flag" && !KavaReflector.isStatic(field) &&
                field.declaringClass.isAssignableFrom(cached[1].parameterTypes[1]) &&
                isMarkSetter(cached[2], field)
            ) {
                val batchClass = prefs.getString("$key:self_recall_batch_handler_v2", null)
                    ?.takeIf { it.isNotBlank() }
                return SelfRecallStorage(cached[0], cached[1], cached[2], field, cached.drop(3), batchClass)
            }
        }
        return runCatching {
            val bridge = context.dexKitBridge()
            val callback = findSelfRecallCallback(context)
            val invoked = selfRecallInvokes(context, callback)
            val update = invoked.single(::isMessageStorageUpdateMethod)
            val base = requireNotNull(KavaReflector.findFieldRecursive(update.parameterTypes[1], "field_isSend"))
                .declaringClass
            // 撤回失败时微信读取 lvbuffer 中的状态字，清除 0x4，再通过对应的 setter 写回。
            val mark = callback.usingFields.map { it.field }.distinctBy { it.descriptor }.single {
                it.typeName == "int" && it.declaredClassName == base.name
            }
            val field = mark.getFieldInstance(loader)
            require(!KavaReflector.isStatic(field) && field.name != "field_flag")
            val setter = invoked.single { method ->
                isMarkSetter(method, field) && bridge.getMethodData(method)?.usingFields.orEmpty().any {
                    it.usingType == FieldUsingType.Write && it.field.descriptor == mark.descriptor
                }
            }
            val method = callback.getMethodInstance(loader)
            val mediaCleanup = invoked.filter(::isSelfRecallMediaCleanupMethod)
            val batchClass = findSelfRecallBatchHandlerClassName(context)
            prefs.edit()
                .putString("$key:self_recall_mark_v2", mark.descriptor)
                .putString("$key:self_recall_batch_handler_v2", batchClass.orEmpty())
                .apply()
            if (mediaCleanup.isNotEmpty()) {
                DexMethodCache.saveList(
                    prefs,
                    key,
                    "self_recall_storage_v2",
                    listOf(method, update, setter) + mediaCleanup
                )
            }
            SelfRecallStorage(method, update, setter, field, mediaCleanup, batchClass)
        }.getOrElse {
            logError("定位自己撤回标记失败 WeChat=${WeChatApis.version()?.versionName()} NetSceneRevokeMsg.onGYNetEnd", it)
            null
        }
    }

    private fun findSelfRecallCallback(context: FeatureContext): MethodData {
        return context.dexKitBridge().findMethod(org.luckypray.dexkit.query.FindMethod().apply {
            matcher(org.luckypray.dexkit.query.matchers.MethodMatcher().apply {
                usingStrings(listOf(
                    "MicroMsg.NetSceneRevokeMsg",
                    "[oneliang][doSceneEnd.revokeMsg]",
                    "cannot find the msg:%d after revoke."
                ))
            })
        }).single { it.methodName == "onGYNetEnd" }
    }

    private fun findSelfRecallBatchHandlerClassName(context: FeatureContext): String? {
        return runCatching {
            context.dexKitBridge().findMethod(org.luckypray.dexkit.query.FindMethod().apply {
                matcher(org.luckypray.dexkit.query.matchers.MethodMatcher().apply {
                    usingStrings(listOf("requestBatchMsgRevoke: resp: "))
                })
            }).firstOrNull { it.methodName == "invokeSuspend" }
                ?.declaredClassName
                ?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun selfRecallInvokes(context: FeatureContext, callback: MethodData): List<Method> {
        return callback.invokes.mapNotNull { data ->
            runCatching { data.getMethodInstance(context.hostClassLoader()) }.getOrNull()
        }.distinct()
    }

    private fun isMarkSetter(method: Method, field: Field): Boolean {
        return method.declaringClass == field.declaringClass && !KavaReflector.isStatic(method) &&
            method.returnType == Void.TYPE && method.parameterTypes.contentEquals(arrayOf(Integer.TYPE))
    }

    private fun locateSelfRecallMediaCleanupMethods(context: FeatureContext): List<Method> {
        loadCachedMethods(context, "self_recall_media_cleanup_v2")
            .filter { isSelfRecallMediaCleanupMethod(it) }
            .takeIf { it.isNotEmpty() }
            ?.let { return it }
        return runCatching {
            val methods = selfRecallInvokes(context, findSelfRecallCallback(context))
                .filter(::isSelfRecallMediaCleanupMethod)
            saveCachedMethods(context, "self_recall_media_cleanup_v2", methods)
            methods
        }.getOrElse {
            logError("定位自己撤回媒体清理方法失败", it)
            emptyList()
        }
    }

    private fun locateSelfRecallFileCleanup(context: FeatureContext): SelfRecallFileCleanup? {
        val prefs = methodCachePrefs
        val key = methodCacheKey(context)
        val cachedMethods = loadCachedMethods(context, "self_recall_file_cleanup_v1")
            .filter(::isSelfRecallFileDeleteMethod)
        val cachedRunners = prefs?.getString("$key:self_recall_file_runners_v1", null)
            ?.split(',')
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()
        if (cachedMethods.isNotEmpty() && cachedRunners.isNotEmpty()) {
            return SelfRecallFileCleanup(cachedMethods, cachedRunners)
        }
        return runCatching {
            val loader = context.hostClassLoader()
            val runMethods = context.dexKitBridge().findMethod(org.luckypray.dexkit.query.FindMethod().apply {
                matcher(org.luckypray.dexkit.query.matchers.MethodMatcher().apply {
                    usingStrings(listOf("pause msg:%s send, result:%s"))
                })
            }).filter { it.methodName == "run" && it.paramCount == 0 }
            val runners = LinkedHashSet<String>()
            val deleteMethods = LinkedHashSet<Method>()
            for (runMethod in runMethods) {
                val runnerName = runMethod.declaredClassName
                if (runnerName.isNotBlank()) runners.add(runnerName)
                for (invoke in runMethod.invokes) {
                    val target = runCatching { invoke.getMethodInstance(loader) }.getOrNull() ?: continue
                    if (isSelfRecallFileDeleteMethod(target)) deleteMethods.add(target)
                }
            }
            val methodList = deleteMethods.toList()
            if (methodList.isNotEmpty() && runners.isNotEmpty()) {
                saveCachedMethods(context, "self_recall_file_cleanup_v1", methodList)
                prefs?.edit()?.putString("$key:self_recall_file_runners_v1", runners.joinToString(","))?.apply()
                SelfRecallFileCleanup(methodList, runners)
            } else {
                null
            }
        }.getOrElse {
            logError("定位自己撤回文件附件清理方法失败", it)
            null
        }
    }

    internal fun isSelfRecallMediaCleanupMethod(method: Method): Boolean {
        if (!KavaReflector.isStatic(method)) return false
        val types = method.parameterTypes
        if (method.returnType != Void.TYPE) return false
        if (types.size != 2 && types.size != 3) return false
        if (!isWechatMessageClass(types[0]) || types[1] != java.lang.Boolean.TYPE) return false
        return types.size == 2 || types[2].isEnum
    }

    internal fun isSelfRecallFileDeleteMethod(method: Method): Boolean {
        if (KavaReflector.isStatic(method) || KavaReflector.isAbstract(method)) return false
        if (method.returnType != Void.TYPE) return false
        val types = method.parameterTypes
        return (types.size == 1 && types[0] == java.lang.Long.TYPE) ||
            (types.size == 2 && types[0] == java.lang.Long.TYPE && types[1] == String::class.java)
    }

    private fun isMsgProcessingClearByMessage(method: Method): Boolean {
        val types = method.parameterTypes
        return method.returnType == Void.TYPE &&
            types.size == 1 &&
            isWechatMessageClass(types[0])
    }

    private fun isMsgProcessingClearByKey(method: Method): Boolean {
        val types = method.parameterTypes
        return method.returnType == Void.TYPE &&
            types.size == 2 &&
            types[0] == String::class.java &&
            types[1] == java.lang.Long.TYPE
    }

    private fun findRevokeEntriesByStrings(context: FeatureContext, vararg strings: String): List<RevokeEntry> {
        return runCatching {
            context.dexKitBridge().findMethod(
                org.luckypray.dexkit.query.FindMethod().apply {
                    matcher(org.luckypray.dexkit.query.matchers.MethodMatcher().apply {
                        usingStrings(strings.toList())
                    })
                }
            ).mapNotNull { data ->
                val method = runCatching { data.getMethodInstance(context.hostClassLoader()) }.getOrNull()
                    ?: return@mapNotNull null
                if (isRevokeEntry(method)) RevokeEntry(method, data) else null
            }
        }.getOrElse {
            logError("防撤回入口定位失败", it)
            emptyList()
        }
    }

    private fun loadCachedMethods(context: FeatureContext, name: String): List<Method> {
        val prefs = methodCachePrefs ?: return emptyList()
        return DexMethodCache.loadList(prefs, methodCacheKey(context), context.hostClassLoader(), name)
    }

    private fun saveCachedMethods(context: FeatureContext, name: String, methods: List<Method>) {
        val prefs = methodCachePrefs ?: return
        if (methods.isEmpty()) {
            DexMethodCache.clear(prefs, methodCacheKey(context), name)
        } else {
            DexMethodCache.saveList(prefs, methodCacheKey(context), name, methods)
        }
    }

    private fun isRevokeEntry(method: Method): Boolean {
        val types = method.parameterTypes
        return method.returnType == Void.TYPE &&
            types.size == 6 &&
            types[0] == String::class.java &&
            types[1] == java.lang.Long.TYPE &&
            types[3] == String::class.java &&
            types[4] == String::class.java &&
            types[5] == String::class.java
    }

    private fun isAntiRecallEnabled(context: FeatureContext): Boolean {
        return HchatStorage.preferences(context.hostContext(), AntiRecallSettings.PREFS_NAME)
            .getBoolean(AntiRecallSettings.KEY_ENABLE, AntiRecallSettings.DEFAULT_ENABLE)
    }

    private fun keepSelfRecallEnabled(context: FeatureContext): Boolean {
        return HchatStorage.preferences(context.hostContext(), AntiRecallSettings.PREFS_NAME)
            .getBoolean(AntiRecallSettings.KEY_KEEP_SELF_RECALL, AntiRecallSettings.DEFAULT_KEEP_SELF_RECALL)
    }

    private fun showNoticeEnabled(context: FeatureContext): Boolean {
        return HchatStorage.preferences(context.hostContext(), AntiRecallSettings.PREFS_NAME)
            .getBoolean(AntiRecallSettings.KEY_SHOW_NOTICE, AntiRecallSettings.DEFAULT_SHOW_NOTICE)
    }

    private fun short(value: String, max: Int = 120): String {
        val raw = value.replace('\n', ' ')
        return if (raw.length <= max) raw else raw.take(max) + "..."
    }

    companion object {
        const val ID = "anti_recall"
        private const val TAG = "[Hchat:AntiRecall]"
        private const val REVOKED_BIT = 0x4
        private const val MAX_CACHED_MESSAGES = 1000
        private const val SELF_REVOKE_SENDER = "你"
        private const val RECALLED_MESSAGE_TYPE = 268445456
        private const val SELF_RECALLED_MESSAGE_TYPE = 268445458
        private const val MEDIA_RECALLED_MESSAGE_TYPE = 285222674
        private val NEVER_RESTORE_COLUMNS = setOf("rowid")
    }

    private class SelfRecallStorage(
        val callback: Method,
        val update: Method,
        private val setter: Method,
        private val mark: Field,
        val mediaCleanup: List<Method>,
        val batchHandlerClassName: String? = null
    ) {
        fun isMarked(msg: Any): Boolean {
            val bits = KavaReflector.readField(mark, msg) as? Int ?: return false
            return bits and REVOKED_BIT != 0
        }

        fun clearMark(msg: Any): Int? {
            val bits = KavaReflector.readField(mark, msg) as? Int ?: return null
            if (bits and REVOKED_BIT == 0) return null
            if (!KavaReflector.invokeSuccessfully(setter, msg, bits and REVOKED_BIT.inv())) return null
            return bits
        }

        fun repair(owner: Any, msg: Any, msgId: Long): Boolean {
            val bits = clearMark(msg) ?: return false
            val saved = runCatching {
                val result = if (update.parameterCount == 3) {
                    KavaReflector.invokeOrThrow(update, owner, msgId, msg, true)
                } else {
                    KavaReflector.invokeOrThrow(update, owner, msgId, msg)
                }
                update.returnType == Void.TYPE || result == true || (result is Int && result > 0)
            }.onFailure {
                h.Hchat.utils.HLog.e("$TAG 修复引用撤回标记失败 WeChat=${WeChatApis.version()?.versionName()} method=$update", it)
            }.getOrDefault(false)
            if (!saved) KavaReflector.invokeSuccessfully(setter, msg, bits)
            return saved
        }
    }

    private data class SelfRecallFileCleanup(
        val deleteMethods: List<Method>,
        val runnerClasses: Set<String>
    )

    private data class RevokeEntry(
        val method: Method,
        val data: MethodData?
    )
}
