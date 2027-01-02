package h.Hchat.hooks.items.selectedmessages

import android.database.Cursor
import android.media.MediaMetadataRetriever
import android.os.Handler
import android.os.Looper
import h.Hchat.dexkit.DexMethodCache
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.api.media.WeChatEmojiApi
import h.Hchat.hooks.api.media.WeChatVoiceApi
import h.Hchat.hooks.api.message.WeChatRetransmitPayload
import h.Hchat.hooks.api.model.WeChatMessage
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.hooks.items.scheduledtask.ScheduledTaskContentItem
import h.Hchat.hooks.items.scheduledtask.ScheduledTaskSettings
import h.Hchat.utils.KavaReflector
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.MethodMatcher
import org.luckypray.dexkit.result.MethodData
import java.io.File
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.UUID

class OfficialMassSendSender(
    private val context: FeatureContext,
    private val logger: (String, Throwable?) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val methodPrefs = DexMethodCache.prefs(context.hostContext(), PREFS_NAME)
    private val batches = ArrayDeque<SendBatch>()
    private val sceneEndActiveScene = ThreadLocal<Any?>()
    private val sceneEndDispatchedNext = ThreadLocal<Boolean>()
    private val sceneEndDoSceneFailed = ThreadLocal<Boolean>()
    @Volatile private var runtime: MassSendRuntime? = null
    @Volatile private var activeScene: Any? = null
    private var activeBatch: SendBatch? = null
    private var activeInfo: Any? = null
    private var activeSubmitMode: String = ""
    private var timeoutRunnable: Runnable? = null
    @Volatile private var callbackHookInstalled = false

    @Synchronized
    fun install(): Boolean {
        val resolved = locateRuntime() ?: return false
        runtime = resolved
        if (callbackHookInstalled) return true
        return runCatching {
            HookRegistry.get().intercept(resolved.sceneEndMethod, HOOK_ID_SCENE_END) { chain ->
                val scene = chain.getThisObject()
                val tracking = scene != null && scene === activeScene
                if (tracking) {
                    sceneEndActiveScene.set(scene)
                    sceneEndDispatchedNext.set(false)
                    sceneEndDoSceneFailed.set(false)
                }
                try {
                    chain.proceed()
                } finally {
                    if (tracking) {
                        val dispatched = sceneEndDispatchedNext.get() == true
                        val doSceneFailed = sceneEndDoSceneFailed.get() == true
                        sceneEndActiveScene.remove()
                        sceneEndDispatchedNext.remove()
                        sceneEndDoSceneFailed.remove()
                        handleSceneEnd(scene, chain.getArgs().toTypedArray(), dispatched, doSceneFailed)
                    }
                }
            }
            resolved.doSceneMethod?.let { doSceneMethod ->
                HookRegistry.get().intercept(doSceneMethod, HOOK_ID_DO_SCENE) { chain ->
                    val scene = chain.getThisObject()
                    val tracking = scene != null && scene === activeScene
                    val insideSceneEnd = tracking && sceneEndActiveScene.get() === scene
                    if (insideSceneEnd) {
                        sceneEndDispatchedNext.set(true)
                    }
                    try {
                        val result = chain.proceed()
                        if (tracking) {
                            val ret = (result as? Number)?.toInt() ?: 0
                            if (ret < 0) {
                                if (insideSceneEnd) {
                                    sceneEndDoSceneFailed.set(true)
                                } else {
                                    handleDoSceneFailed(scene, ret, null)
                                }
                            }
                        }
                        result
                    } catch (error: Throwable) {
                        if (tracking) {
                            if (insideSceneEnd) {
                                sceneEndDoSceneFailed.set(true)
                            } else {
                                handleDoSceneFailed(scene, -1, error)
                            }
                        }
                        throw error
                    }
                }
            }
            callbackHookInstalled = true
            true
        }.onFailure {
            logger("微信原生群发助手完成回调Hook失败: ${resolved.sceneEndMethod.toGenericString()}", it)
        }.getOrDefault(false)
    }

    fun ensureInstalled(): Boolean {
        if (isAvailable()) return true
        return install()
    }

    fun enqueue(
        snapshots: List<SelectedMessageSnapshot>,
        targetIds: List<String>,
        targetIntervalSeconds: Int = 0,
        itemIntervalSeconds: Int = 0,
        onComplete: ((success: Int, total: Int, canceled: Boolean) -> Unit)? = null
    ): SelectedMessageSendHandle? {
        if (!ensureInstalled()) return null
        val resolved = runtime ?: return null
        val targets = targetIds.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (snapshots.isEmpty() || targets.isEmpty()) return null
        if (snapshots.any { !isSupported(it, resolved) }) return null
        val prepared = snapshots.map { snapshot ->
            val type = snapshot.type and 0xffff
            val emoji = if (type == 47) prepareEmojiPayload(snapshot) else null
            val voice = if (type == 34) prepareVoicePayload(snapshot) else null
            if (type == 47 && emoji == null) {
                logger("微信原生群发助手准备表情载荷失败: source=${emojiSource(snapshot)}", null)
                return null
            }
            if (type == 34 && voice == null) {
                logger("微信原生群发助手准备语音载荷失败: path=${snapshot.voicePath}", null)
                return null
            }
            PreparedSnapshot(snapshot, emoji, voice)
        }
        val jobs = targets.chunked(contactLimit(resolved)).flatMapIndexed { targetBatchIndex, contactBatch ->
            prepared.map { item ->
                SendJob(
                    item.snapshot,
                    contactBatch,
                    item.emojiPayload,
                    item.voicePayload,
                    targetBatchIndex
                )
            }
        }
        if (jobs.isEmpty()) return null
        val globalTargetIntervalSeconds =
            SelectedMessagesSettings.officialIntervalMinutes(context.hostContext()) * 60L
        val globalItemIntervalSeconds =
            SelectedMessagesSettings.sendIntervalSeconds(context.hostContext()).toLong()
        val batch = SendBatch(
            id = UUID.randomUUID().toString(),
            jobs = jobs,
            total = snapshots.size * targets.size,
            onComplete = onComplete,
            targetBatchDelayMillis = maxOf(
                targetIntervalSeconds.coerceIn(0, 3600).toLong(),
                globalTargetIntervalSeconds
            ) * 1000L,
            itemDelayMillis = maxOf(
                itemIntervalSeconds.coerceIn(0, 3600).toLong(),
                globalItemIntervalSeconds
            ) * 1000L
        )
        main.post {
            batches.addLast(batch)
            if (activeBatch == null) startNextBatch()
        }
        return SelectedMessageSendHandle { cancel(batch.id) }
    }

    fun isAvailable(): Boolean = runtime != null && callbackHookInstalled

    fun enqueueCustom(
        items: List<ScheduledTaskContentItem>,
        targetIds: List<String>,
        targetIntervalSeconds: Int = 0,
        itemIntervalSeconds: Int = 0,
        onComplete: ((success: Int, total: Int, canceled: Boolean) -> Unit)? = null
    ): SelectedMessageSendHandle? {
        val snapshots = customSnapshots(items) ?: return null
        return enqueue(
            snapshots,
            targetIds,
            targetIntervalSeconds,
            itemIntervalSeconds,
            onComplete
        )
    }

    fun unsupportedCustomLabels(items: List<ScheduledTaskContentItem>): List<String> {
        val resolved = runtime ?: if (ensureInstalled()) runtime else null
        if (resolved == null) {
            return items.map { MassSendContentPolicy.customTypeLabel(it.type) }.distinct()
        }
        return items.mapNotNull { item ->
            val snapshot = customSnapshot(item, 0)
            if (snapshot == null || !isSupported(snapshot, resolved)) {
                MassSendContentPolicy.customTypeLabel(item.type)
            } else null
        }.distinct()
    }

    fun customPreparationError(items: List<ScheduledTaskContentItem>): String? {
        val snapshots = customSnapshots(items) ?: return "原生群发内容无效"
        return preparationError(snapshots)
    }

    fun unsupportedLabels(snapshots: List<SelectedMessageSnapshot>): List<String> {
        val resolved = runtime ?: if (ensureInstalled()) runtime else null
        if (resolved == null) {
            return snapshots.map { it.label() }.distinct()
        }
        return snapshots.filterNot { isSupported(it, resolved) }.map { it.label() }.distinct()
    }

    fun preparationError(snapshots: List<SelectedMessageSnapshot>): String? {
        if (snapshots.any { (it.type and 0xffff) == 47 && prepareEmojiPayload(it) == null }) {
            return "无法读取原生群发表情"
        }
        return null
    }

    private fun customSnapshots(items: List<ScheduledTaskContentItem>): List<SelectedMessageSnapshot>? {
        val result = ArrayList<SelectedMessageSnapshot>(items.size)
        items.forEachIndexed { index, item ->
            result += customSnapshot(item, index) ?: return null
        }
        return result.takeIf { it.isNotEmpty() }
    }

    private fun customSnapshot(item: ScheduledTaskContentItem, index: Int): SelectedMessageSnapshot? {
        val nativeType = when (item.type) {
            ScheduledTaskSettings.TYPE_TEXT -> 1
            ScheduledTaskSettings.TYPE_IMAGE -> 3
            ScheduledTaskSettings.TYPE_VIDEO -> 43
            ScheduledTaskSettings.TYPE_EMOJI -> 47
            ScheduledTaskSettings.TYPE_VOICE -> 34
            ScheduledTaskSettings.TYPE_XML -> 49
            else -> return null
        }
        val value = item.value.trim()
        if (value.isBlank()) return null
        val now = System.currentTimeMillis()
        val retransmitMedia = nativeType == 3 || nativeType == 43 || nativeType == 47
        val payload = if (retransmitMedia) {
            val file = File(value)
            WeChatRetransmitPayload(
                msgId = now + index,
                sourceTalker = "",
                content = "",
                retrType = nativeType,
                msgFromScene = 2,
                fileName = value,
                length = file.length().coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            )
        } else {
            null
        }
        return SelectedMessageSnapshot(
            msgId = now + index,
            type = nativeType,
            sourceTalker = "",
            content = if (nativeType == 1 || nativeType == 49) value else "",
            imagePath = if (nativeType == 43) value else "",
            createTime = now,
            retransmit = payload,
            voicePath = if (nativeType == 34) value else "",
            voiceDurationMillis = 0
        )
    }

    private fun startNextBatch() {
        if (activeBatch != null) return
        activeBatch = batches.pollFirst()
        activeBatch?.let(::sendCurrent)
    }

    private fun sendCurrent(batch: SendBatch) {
        if (activeBatch !== batch) return
        if (batch.index >= batch.jobs.size) {
            val success = batch.success
            val total = batch.total
            val callback = batch.onComplete
            activeBatch = null
            activeScene = null
            activeInfo = null
            callback?.invoke(success, total, false)
            startNextBatch()
            return
        }
        val resolved = runtime
        if (resolved == null) {
            completeCurrent(batch, false)
            return
        }
        val job = batch.jobs[batch.index]
        val contacts = job.targets.joinToString(";")
        val created = createInfo(
            resolved,
            job.snapshot,
            contacts,
            job.targets.size,
            job.emojiPayload,
            job.voicePayload
        )
        if (created == null) {
            logger("微信原生群发助手构造消息体失败: type=${job.snapshot.type}, targets=${job.targets.size}", null)
            completeCurrent(batch, false)
            return
        }
        val scene = KavaReflector.newInstance(
            resolved.sceneConstructor,
            created.info,
            false,
            created.sceneMode
        )
        if (scene == null) {
            logger("微信原生群发助手构造网络场景失败: type=${job.snapshot.type}", null)
            completeCurrent(batch, false)
            return
        }
        activeScene = scene
        activeInfo = created.info
        val sent = runCatching { submitScene(resolved, scene) }
            .onFailure { logger("微信原生群发助手派发失败", it) }
            .getOrDefault(false)
        if (!sent) {
            logger("微信原生群发助手入队返回失败: type=${job.snapshot.type}, targets=${job.targets.size}", null)
            activeScene = null
            activeInfo = null
            completeCurrent(batch, false)
            return
        }
        timeoutRunnable = Runnable {
            if (activeScene === scene) {
                val status = readIntField(resolved.infoFields.statusField, activeInfo)
                val dataLen = readIntField(resolved.infoFields.dataLenField, activeInfo)
                logger(
                    "微信原生群发助手等待发送完成超时: type=${job.snapshot.type}, status=$status, dataLen=$dataLen",
                    null
                )
                activeScene = null
                activeInfo = null
                completeCurrent(batch, false)
            }
        }.also { main.postDelayed(it, timeoutFor(job.snapshot)) }
    }

    private fun handleDoSceneFailed(scene: Any, ret: Int, error: Throwable?) {
        val currentRuntime = runtime
        val infoSnapshot = activeInfo
        val status = readIntField(currentRuntime?.infoFields?.statusField, infoSnapshot)
        val dataLen = readIntField(currentRuntime?.infoFields?.dataLenField, infoSnapshot)
        main.post {
            if (scene !== activeScene) return@post
            val batch = activeBatch ?: return@post
            val jobType = batch.jobs.getOrNull(batch.index)?.snapshot?.type ?: -1
            logger(
                "微信原生群发助手 doScene 失败: type=$jobType, ret=$ret, status=$status, dataLen=$dataLen",
                error
            )
            completeCurrent(batch, false)
        }
    }

    private fun handleSceneEnd(
        scene: Any?,
        args: Array<Any?>?,
        dispatchedNext: Boolean,
        doSceneFailed: Boolean
    ) {
        if (scene == null) return
        val netId = (args?.getOrNull(0) as? Number)?.toInt() ?: -1
        val errType = (args?.getOrNull(1) as? Number)?.toInt() ?: -1
        val errCode = (args?.getOrNull(2) as? Number)?.toInt() ?: -1
        val errMsg = args?.getOrNull(3)?.toString().orEmpty()
        val reqResp = args?.getOrNull(4)
        main.post {
            if (scene !== activeScene) return@post
            val batch = activeBatch ?: return@post
            val job = batch.jobs.getOrNull(batch.index)
            val jobType = job?.snapshot?.type ?: -1
            if (errType == 0 && errCode == 0) {
                val status = readIntField(runtime?.infoFields?.statusField, activeInfo)
                if (status != MASS_SEND_STATUS_DONE) {
                    if (dispatchedNext && !doSceneFailed) return@post
                    logger(
                        "微信原生群发助手分片中断: type=$jobType, status=$status, " +
                            "dispatchedNext=$dispatchedNext, doSceneFailed=$doSceneFailed",
                        null
                    )
                    completeCurrent(batch, false)
                    return@post
                }
            } else {
                val detail = describeFailureContext(job, netId, reqResp)
                logger(
                    "微信原生群发助手发送失败: type=$jobType, errType=$errType, errCode=$errCode, errMsg=$errMsg, $detail",
                    null
                )
            }
            completeCurrent(batch, errType == 0 && errCode == 0)
        }
    }

    private fun describeFailureContext(job: SendJob?, netId: Int, reqResp: Any?): String {
        val parts = ArrayList<String>(12)
        parts += "netId=$netId"
        parts += "submit=${activeSubmitMode.ifBlank { "unknown" }}"
        val status = readIntField(runtime?.infoFields?.statusField, activeInfo)
        val dataLen = readIntField(runtime?.infoFields?.dataLenField, activeInfo)
        parts += "status=$status"
        parts += "dataLen=$dataLen"
        if (job != null) {
            val selfWxId = try {
                WeChatApis.account()?.selfWxId().orEmpty()
            } catch (_: Throwable) {
                ""
            }
            var chatrooms = 0
            var openIm = 0
            var fileHelper = 0
            var selfCount = 0
            for (target in job.targets) {
                when {
                    target == "filehelper" -> fileHelper++
                    selfWxId.isNotEmpty() && target == selfWxId -> selfCount++
                    target.endsWith("@chatroom") || target.endsWith("@im.chatroom") -> chatrooms++
                    target.endsWith("@openim") -> openIm++
                }
            }
            parts += "targets=${job.targets.size}(room=$chatrooms,openim=$openIm,fh=$fileHelper,self=$selfCount)"
        }
        if (reqResp != null) {
            try {
                val uri = KavaReflector.invokeMethod(reqResp, "getUri")?.toString().orEmpty()
                val cgiType = (KavaReflector.invokeMethod(reqResp, "getType") as? Number)?.toInt()
                parts += "cgi=$cgiType($uri)"
                val reqObj = KavaReflector.invokeMethod(reqResp, "getReqObjImp")
                if (reqObj != null) {
                    val cmdId = (KavaReflector.invokeMethod(reqObj, "getCmdId") as? Number)?.toInt()
                    val clientVer = (KavaReflector.invokeMethod(reqObj, "getClientVersion") as? Number)?.toInt()
                    val uin = (KavaReflector.invokeMethod(reqObj, "getUin") as? Number)?.toInt() ?: 0
                    val sessionKey = KavaReflector.invokeMethod(reqObj, "getSessionKey") as? ByteArray
                    val protoState = try {
                        val toProto = KavaReflector.findMethodRecursive(reqObj.javaClass, "toProtoBuf")
                        if (toProto == null) {
                            "noMethod"
                        } else {
                            val bytes = KavaReflector.invokeOrThrow(toProto, reqObj) as? ByteArray
                            if (bytes == null) "null" else "ok(${bytes.size})"
                        }
                    } catch (error: Throwable) {
                        val cause = error.cause ?: error
                        "err(${cause.javaClass.simpleName}:${cause.message.orEmpty().take(60)})"
                    }
                    val verHex = clientVer?.let { "0x${Integer.toHexString(it)}" } ?: "null"
                    parts += "req(cmd=$cmdId,ver=$verHex,uin=${uin != 0},sk=${sessionKey?.size ?: -1},proto=$protoState)"
                }
                val respObj = KavaReflector.invokeMethod(reqResp, "getRespObj")
                if (respObj != null) {
                    val respRet = (KavaReflector.invokeMethod(respObj, "getRetCode") as? Number)?.toInt()
                    val respErr = KavaReflector.invokeMethod(respObj, "getErrMsg")?.toString().orEmpty()
                    parts += "resp(ret=$respRet,err=$respErr)"
                }
            } catch (error: Throwable) {
                parts += "rrErr=${error.javaClass.simpleName}"
            }
        }
        return parts.joinToString(", ")
    }

    private fun completeCurrent(batch: SendBatch, success: Boolean) {
        timeoutRunnable?.let(main::removeCallbacks)
        timeoutRunnable = null
        activeScene = null
        activeInfo = null
        activeSubmitMode = ""
        val job = batch.jobs.getOrNull(batch.index)
        if (success && job != null) batch.success += job.targets.size
        batch.index++
        val next = batch.jobs.getOrNull(batch.index)
        if (job == null || next == null) {
            main.post { sendCurrent(batch) }
            return
        }
        val configuredDelay = if (next.targetBatchIndex != job.targetBatchIndex) {
            batch.targetBatchDelayMillis
        } else {
            batch.itemDelayMillis
        }
        main.postDelayed({ sendCurrent(batch) }, maxOf(NEXT_SEND_DELAY_MS, configuredDelay))
    }

    private fun cancel(batchId: String) {
        main.post {
            val active = activeBatch
            if (active?.id == batchId) {
                timeoutRunnable?.let(main::removeCallbacks)
                timeoutRunnable = null
                activeScene?.let { scene -> KavaReflector.invokeMethod(scene, "cancel") }
                activeScene = null
                activeInfo = null
                activeSubmitMode = ""
                activeBatch = null
                active.onComplete?.invoke(active.success, active.total, true)
                startNextBatch()
                return@post
            }
            val iterator = batches.iterator()
            while (iterator.hasNext()) {
                val pending = iterator.next()
                if (pending.id != batchId) continue
                iterator.remove()
                pending.onComplete?.invoke(0, pending.total, true)
                break
            }
        }
    }

    private fun isSupported(snapshot: SelectedMessageSnapshot, runtime: MassSendRuntime): Boolean {
        if (!MassSendContentPolicy.supportsOfficial(snapshot)) return false
        return when (snapshot.type and 0xffff) {
            1 -> snapshot.content.isNotBlank()
            3 -> File(snapshot.retransmit?.fileName.orEmpty()).isFile &&
                runtime.imageBuilder != null && runtime.storageGetter != null
            34 -> File(snapshot.voicePath).isFile &&
                WeChatApis.media()?.voices()?.canPrepareMassSend() == true
            43, 62 -> nativeVideoToken(snapshot).isNotBlank() && videoLocalPath(snapshot).isNotBlank()
            47 -> runtime.emojiRuntime != null && emojiSource(snapshot).isNotBlank()
            49 -> snapshot.content.isNotBlank()
            else -> false
        }
    }

    private fun createInfo(
        runtime: MassSendRuntime,
        snapshot: SelectedMessageSnapshot,
        contacts: String,
        count: Int,
        emojiPayload: WeChatEmojiApi.MassSendPayload?,
        voicePayload: WeChatVoiceApi.MassSendPayload?
    ): CreatedMassSendInfo? {
        val type = snapshot.type and 0xffff
        if (type == 3) {
            val storage = resolveStorage(runtime)
            if (storage == null) {
                logger("微信原生群发助手获取图片存储服务失败", null)
                return null
            }
            val path = snapshot.retransmit?.fileName.orEmpty()
            val original = KavaReflector.invoke(
                runtime.imageBuilder,
                storage,
                path,
                contacts,
                count,
                IMAGE_ORIGINAL_MODE
            )
            if (original != null) {
                return CreatedMassSendInfo(original, IMAGE_ORIGINAL_MODE)
            }
            val compressed = KavaReflector.invoke(
                runtime.imageBuilder,
                storage,
                path,
                contacts,
                count,
                0
            )
            if (compressed != null) {
                return CreatedMassSendInfo(compressed, 0)
            }
            logger("微信原生群发助手构建图片消息失败: path=$path", null)
            return null
        }
        val info = KavaReflector.newInstance(runtime.infoConstructor) ?: return null
        val emojiBytes = if (type == 47) {
            val emojiRuntime = runtime.emojiRuntime ?: return null
            val payload = emojiPayload ?: return null
            buildEmojiBytes(emojiRuntime, payload) ?: return null
        } else {
            null
        }
        val content = when (type) {
            34 -> voicePayload?.fileName.orEmpty()
            43, 62 -> nativeVideoToken(snapshot)
            47 -> emojiPayload?.md5.orEmpty()
            else -> snapshot.retransmit?.content.orEmpty().ifBlank { snapshot.content }
        }
        val fields = runtime.infoFields
        KavaReflector.writeField(fields.contentField, info, content)
        KavaReflector.writeField(fields.contactField, info, contacts)
        KavaReflector.writeField(fields.countField, info, count)
        KavaReflector.writeField(fields.msgTypeField, info, if (type == 62) 43 else type)
        KavaReflector.writeField(
            fields.durationField,
            info,
            when (type) {
                34 -> voicePayload?.durationMillis ?: 0
                43, 62 -> videoDurationSeconds(snapshot)
                else -> 0
            }
        )
        if (type == 43 || type == 62) {
            KavaReflector.writeField(fields.videoReservedField, info, MASS_SEND_VIDEO_RESERVED)
        }
        if (emojiBytes != null) {
            KavaReflector.writeField(fields.dataLenField, info, emojiBytes.size)
            KavaReflector.writeField(fields.emojiBytesField, info, emojiBytes)
        }
        return CreatedMassSendInfo(info, 0)
    }

    private fun resolveStorage(runtime: MassSendRuntime): Any? {
        val getter = runtime.storageGetter ?: return null
        return runCatching { KavaReflector.invokeOrThrow(getter, null) }
            .onFailure { logger("调用微信原生群发存储入口失败: ${getter.toGenericString()}", it) }
            .getOrNull()
    }

    private fun prepareEmojiPayload(snapshot: SelectedMessageSnapshot): WeChatEmojiApi.MassSendPayload? {
        val source = emojiSource(snapshot)
        if (source.isBlank()) return null
        return WeChatApis.media()?.emojis()?.prepareMassSendPayload(source)
    }

    private fun prepareVoicePayload(snapshot: SelectedMessageSnapshot): WeChatVoiceApi.MassSendPayload? {
        if (!File(snapshot.voicePath).isFile) return null
        val voices = WeChatApis.media()?.voices() ?: return null
        voices.existingMassSendPayload(
            snapshot.voiceFileName,
            snapshot.voiceDurationMillis
        )?.let { return it }
        return voices.prepareMassSendPayload(
            snapshot.voicePath,
            snapshot.voiceDurationMillis
        )
    }

    private fun emojiSource(snapshot: SelectedMessageSnapshot): String {
        val fileName = snapshot.retransmit?.fileName.orEmpty().trim()
        if (File(fileName).isFile || fileName.matches(Regex("[0-9a-fA-F]{32}"))) return fileName
        val content = snapshot.retransmit?.content.orEmpty().ifBlank { snapshot.content }
        return h.Hchat.hooks.api.model.WeChatMessage.xmlAttr(content, "md5")
            .ifBlank { h.Hchat.hooks.api.model.WeChatMessage.xmlTag(content, "md5") }
    }

    private fun nativeVideoToken(snapshot: SelectedMessageSnapshot): String {
        if (snapshot.sourceTalker.isBlank()) return ""
        return snapshot.imagePath.trim()
    }

    private fun videoLocalPath(snapshot: SelectedMessageSnapshot): String {
        val candidates = listOf(snapshot.retransmit?.fileName.orEmpty(), snapshot.imagePath)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
        candidates.firstOrNull { File(it).isFile }?.let { return File(it).absolutePath }
        val videos = WeChatApis.media()?.videos()
        return candidates.firstNotNullOfOrNull { token ->
            videos?.resolvePathToken(token)?.takeIf { it.isNotBlank() }
        } ?: candidates.firstOrNull().orEmpty()
    }

    private fun videoDurationSeconds(snapshot: SelectedMessageSnapshot): Int {
        snapshot.videoDurationSeconds.takeIf { it > 0 }?.let { return it }
        val raw = snapshot.retransmit?.content.orEmpty().ifBlank { snapshot.content }
        WeChatMessage.xmlAttr(raw, "playlength").toIntOrNull()?.takeIf { it > 0 }?.let { return it }
        WeChatMessage.xmlTag(raw, "playlength").toIntOrNull()?.takeIf { it > 0 }?.let { return it }
        val path = videoLocalPath(snapshot)
        if (path.isBlank()) return 0
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(path)
            val millis = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            ((millis + 999L) / 1000L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        } catch (_: Throwable) {
            0
        } finally {
            try {
                retriever.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun timeoutFor(snapshot: SelectedMessageSnapshot): Long {
        return when (snapshot.type and 0xffff) {
            3 -> 120_000L
            34 -> 90_000L
            43, 62 -> 300_000L
            else -> 30_000L
        }
    }

    private fun submitScene(runtime: MassSendRuntime, scene: Any): Boolean {
        runtime.nativeSubmitRuntime?.let { native ->
            val result = runCatching {
                val dispatcher = KavaReflector.invokeOrThrow(native.dispatcherGetter, null)
                    ?: error("官方群发网络队列为空")
                KavaReflector.invokeOrThrow(native.submitMethod, dispatcher, scene)
            }
            if (result.isSuccess) {
                activeSubmitMode = "native"
                return when (val value = result.getOrNull()) {
                    is Boolean -> value
                    is Number -> value.toInt() >= 0
                    else -> true
                }
            }
            logger("微信原生群发助手精确派发失败，已回退通用网络入口", result.exceptionOrNull())
        }
        activeSubmitMode = "fallback"
        return WeChatApis.network()?.sendRequest(scene) == true
    }

    private fun contactLimit(runtime: MassSendRuntime): Int {
        val service = runtime.limitServiceGetter?.let { KavaReflector.invoke(it, null) }
        val configured = if (service != null && runtime.limitMethod != null) {
            (KavaReflector.invoke(runtime.limitMethod, service) as? Number)?.toInt()
        } else null
        return configured?.takeIf { it > 0 } ?: DEFAULT_CONTACT_LIMIT
    }

    private fun locateRuntime(): MassSendRuntime? {
        val cacheKey = DexMethodCache.runtimeKey(context.hostContext(), context.hostClassLoader())
        val cached = DexMethodCache.load(methodPrefs, cacheKey, context.hostClassLoader(), CACHE_ANCHOR)
        val baseRuntime = cached?.let { runtimeFromAnchor(cacheKey, it, null) } ?: run {
            val anchorDataList = runCatching {
                context.dexKitBridge().findMethod(
                    FindMethod().apply {
                        matcher(MethodMatcher().apply {
                            usingStrings(listOf("MicroMsg.NetSceneMasSend"))
                        })
                    }
                ).mapNotNull { data ->
                    val method = runCatching {
                        data.getMethodInstance(context.hostClassLoader())
                    }.getOrNull() ?: return@mapNotNull null
                    method to data
                }
            }.onFailure { logger("定位微信原生群发助手网络类失败", it) }.getOrDefault(emptyList())
            val grouped = anchorDataList.groupBy { it.first.declaringClass }.mapNotNull { (_, pairs) ->
                val sceneEndData = pairs.firstOrNull { isSceneEndMethod(it.first) }?.second
                pairs.firstNotNullOfOrNull { (method, _) ->
                    runtimeFromAnchor(cacheKey, method, sceneEndData)
                }?.let { pairs.first().first to it }
            }
            val single = grouped.singleOrNull()
            if (single == null) {
                DexMethodCache.clear(methodPrefs, cacheKey, CACHE_ANCHOR)
                if (grouped.size > 1) logger("微信原生群发助手网络类候选不唯一", null)
                return null
            }
            DexMethodCache.save(methodPrefs, cacheKey, CACHE_ANCHOR, single.first)
            single.second
        }
        return baseRuntime.copy(
            emojiRuntime = locateEmojiRuntime(cacheKey),
            nativeSubmitRuntime = locateNativeSubmitRuntime(
                cacheKey,
                baseRuntime.sceneConstructor.declaringClass
            )
        )
    }

    private fun locateNativeSubmitRuntime(
        cacheKey: String,
        sceneClass: Class<*>
    ): NativeSubmitRuntime? {
        val cachedGetter = DexMethodCache.load(
            methodPrefs,
            cacheKey,
            context.hostClassLoader(),
            CACHE_NATIVE_DISPATCHER_GETTER
        )
        val cachedSubmit = DexMethodCache.load(
            methodPrefs,
            cacheKey,
            context.hostClassLoader(),
            CACHE_NATIVE_SUBMIT
        )
        if (cachedGetter != null && cachedSubmit != null &&
            isNativeDispatcherGetter(cachedGetter, cachedSubmit.declaringClass) &&
            isNativeSubmitMethod(cachedSubmit, sceneClass)
        ) {
            return NativeSubmitRuntime(cachedGetter, cachedSubmit)
        }
        DexMethodCache.clear(methodPrefs, cacheKey, CACHE_NATIVE_DISPATCHER_GETTER)
        DexMethodCache.clear(methodPrefs, cacheKey, CACHE_NATIVE_SUBMIT)
        val candidates = runCatching {
            context.dexKitBridge().findMethod(
                FindMethod().apply {
                    matcher(MethodMatcher().apply {
                        usingStrings(listOf("MicroMsg.MassSendFooterEventImpl"))
                    })
                }
            ).mapNotNull { methodData ->
                val invokes = methodData.invokes.mapNotNull { invokeData ->
                    runCatching {
                        invokeData.getMethodInstance(context.hostClassLoader())
                    }.getOrNull()
                }
                val submit = invokes.singleOrNull { isNativeSubmitMethod(it, sceneClass) }
                    ?: return@mapNotNull null
                val getter = invokes.singleOrNull {
                    isNativeDispatcherGetter(it, submit.declaringClass)
                } ?: return@mapNotNull null
                NativeSubmitRuntime(getter, submit)
            }.distinctBy {
                it.dispatcherGetter.toGenericString() + "\n" + it.submitMethod.toGenericString()
            }
        }.onFailure {
            logger("定位微信原生群发助手精确派发入口失败", it)
        }.getOrDefault(emptyList())
        val single = candidates.singleOrNull() ?: return null
        DexMethodCache.save(
            methodPrefs,
            cacheKey,
            CACHE_NATIVE_DISPATCHER_GETTER,
            single.dispatcherGetter
        )
        DexMethodCache.save(methodPrefs, cacheKey, CACHE_NATIVE_SUBMIT, single.submitMethod)
        return single
    }

    private fun isNativeSubmitMethod(method: Method, sceneClass: Class<*>): Boolean {
        val types = method.parameterTypes
        return !Modifier.isStatic(method.modifiers) &&
            (method.returnType == Boolean::class.javaPrimitiveType ||
                method.returnType == Boolean::class.javaObjectType) &&
            types.size == 1 && types[0].isAssignableFrom(sceneClass)
    }

    private fun isNativeDispatcherGetter(method: Method, dispatcherClass: Class<*>): Boolean {
        return Modifier.isStatic(method.modifiers) &&
            method.parameterTypes.isEmpty() &&
            method.returnType == dispatcherClass
    }

    private fun locateEmojiRuntime(cacheKey: String): MassSendEmojiRuntime? {
        val cachedMethod = DexMethodCache.load(
            methodPrefs,
            cacheKey,
            context.hostClassLoader(),
            CACHE_EMOJI_CALLBACK
        )
        if (cachedMethod != null) {
            emojiRuntimeFromSpec(methodPrefs.getString(CACHE_EMOJI_SPEC, "").orEmpty())?.let { return it }
        }
        val candidates = runCatching {
            context.dexKitBridge().findMethod(
                FindMethod().apply {
                    matcher(MethodMatcher().apply {
                        usingStrings(listOf("MicroMsg.MassSendFooterEventImpl"))
                    })
                }
            ).mapNotNull { methodData ->
                val method = runCatching {
                    methodData.getMethodInstance(context.hostClassLoader())
                }.getOrNull() ?: return@mapNotNull null
                val resolved = emojiRuntimeFromMethodData(methodData) ?: return@mapNotNull null
                method to resolved
            }
        }.onFailure { logger("定位微信原生群发表情协议失败", it) }.getOrDefault(emptyList())
        val single = candidates.singleOrNull()
        if (single == null) {
            DexMethodCache.clear(methodPrefs, cacheKey, CACHE_EMOJI_CALLBACK)
            methodPrefs.edit().remove(CACHE_EMOJI_SPEC).apply()
            if (candidates.size > 1) logger("微信原生群发表情协议候选不唯一", null)
            return null
        }
        DexMethodCache.save(methodPrefs, cacheKey, CACHE_EMOJI_CALLBACK, single.first)
        methodPrefs.edit().putString(CACHE_EMOJI_SPEC, single.second.encode()).apply()
        return single.second
    }

    private fun emojiRuntimeFromMethodData(methodData: MethodData): MassSendEmojiRuntime? {
        val fieldsByClass = methodData.usingFields
            .mapNotNull { it.field }
            .groupBy { it.className }
        return fieldsByClass.mapNotNull { (className, usedFields) ->
            val payloadClass = KavaReflector.loadClass(className, context.hostClassLoader())
                ?: return@mapNotNull null
            val toByteArray = KavaReflector.findMethodRecursive(payloadClass, "toByteArray")
                ?.takeIf { it.parameterTypes.isEmpty() && it.returnType == ByteArray::class.java }
                ?: return@mapNotNull null
            val fields = usedFields.distinctBy { it.fieldName }.mapNotNull { fieldData ->
                KavaReflector.findFieldRecursive(payloadClass, fieldData.fieldName)
            }
            val stringFields = fields.filter { it.type == String::class.java }
            val intFields = fields.filter { it.type == Int::class.javaPrimitiveType }
            val bufferFields = fields.filter {
                !it.type.isPrimitive && it.type != String::class.java && !it.type.isArray
            }
            if (stringFields.size != 2 || intFields.size != 4 || bufferFields.size != 1) {
                return@mapNotNull null
            }
            val payloadConstructor = KavaReflector.declaredConstructors(payloadClass)
                .singleOrNull { it.parameterTypes.isEmpty() } ?: return@mapNotNull null
            val bufferConstructor = KavaReflector.declaredConstructors(bufferFields[0].type)
                .singleOrNull { it.parameterTypes.isEmpty() } ?: return@mapNotNull null
            resolveEmojiRuntimeByWireTags(
                payloadConstructor = payloadConstructor,
                toByteArray = toByteArray,
                bufferField = bufferFields[0],
                bufferConstructor = bufferConstructor,
                stringFields = stringFields,
                intFields = intFields
            ) ?: MassSendEmojiRuntime(
                payloadConstructor = payloadConstructor,
                toByteArrayMethod = toByteArray,
                md5Field = stringFields[0],
                startField = intFields[2],
                sizeField = intFields[0],
                bufferField = bufferFields[0],
                bufferConstructor = bufferConstructor,
                typeField = intFields[1],
                contentField = stringFields[1],
                reservedField = intFields[3]
            )
        }.singleOrNull()
    }

    /**
     * 通过序列化探针校验 protobuf wire tag（1=md5, 2=start, 3=size, 5=type, 7=content, 11=reserved），
     * 避免依赖字节码赋值顺序导致字段错位。
     */
    private fun resolveEmojiRuntimeByWireTags(
        payloadConstructor: Constructor<*>,
        toByteArray: Method,
        bufferField: Field,
        bufferConstructor: Constructor<*>,
        stringFields: List<Field>,
        intFields: List<Field>
    ): MassSendEmojiRuntime? {
        return runCatching {
            val probe = KavaReflector.newInstance(payloadConstructor) ?: return null
            val emptyBuffer = KavaReflector.newInstance(bufferConstructor) ?: return null
            val stringByMarker = HashMap<String, Field>(stringFields.size)
            stringFields.forEachIndexed { index, field ->
                val marker = "__hchat_emoji_s$index"
                stringByMarker[marker] = field
                KavaReflector.writeField(field, probe, marker)
            }
            val intByMarker = HashMap<Int, Field>(intFields.size)
            intFields.forEachIndexed { index, field ->
                val marker = 0x1000 + index
                intByMarker[marker] = field
                KavaReflector.writeField(field, probe, marker)
            }
            KavaReflector.writeField(bufferField, probe, emptyBuffer)
            val encoded = KavaReflector.invoke(toByteArray, probe) as? ByteArray ?: return null
            val parsed = parseProtobufFields(encoded)
            val md5Field = parsed.strings[1]?.let(stringByMarker::get) ?: return null
            val contentField = parsed.strings[7]?.let(stringByMarker::get) ?: return null
            val startField = parsed.ints[2]?.let(intByMarker::get) ?: return null
            val sizeField = parsed.ints[3]?.let(intByMarker::get) ?: return null
            val typeField = parsed.ints[5]?.let(intByMarker::get) ?: return null
            val reservedField = parsed.ints[11]?.let(intByMarker::get) ?: return null
            if (md5Field == contentField ||
                setOf(startField, sizeField, typeField, reservedField).size != 4
            ) {
                return null
            }
            MassSendEmojiRuntime(
                payloadConstructor = payloadConstructor,
                toByteArrayMethod = toByteArray,
                md5Field = md5Field,
                startField = startField,
                sizeField = sizeField,
                bufferField = bufferField,
                bufferConstructor = bufferConstructor,
                typeField = typeField,
                contentField = contentField,
                reservedField = reservedField
            )
        }.getOrNull()
    }

    private fun parseProtobufFields(bytes: ByteArray): ParsedProtobufFields {
        val strings = HashMap<Int, String>()
        val ints = HashMap<Int, Int>()
        var offset = 0
        fun readVarint(): Long? {
            var shift = 0
            var result = 0L
            while (offset < bytes.size && shift < 64) {
                val b = bytes[offset++].toInt() and 0xff
                result = result or ((b and 0x7f).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
            return null
        }
        while (offset < bytes.size) {
            val tag = readVarint() ?: break
            val fieldNumber = (tag ushr 3).toInt()
            val wireType = (tag and 0x7L).toInt()
            when (wireType) {
                0 -> {
                    val value = readVarint() ?: break
                    ints[fieldNumber] = value.toInt()
                }
                1 -> {
                    if (offset + 8 > bytes.size) break
                    offset += 8
                }
                2 -> {
                    val length = (readVarint() ?: break).toInt()
                    if (length < 0 || offset + length > bytes.size) break
                    val text = String(bytes, offset, length, StandardCharsets.UTF_8)
                    strings[fieldNumber] = text
                    offset += length
                }
                5 -> {
                    if (offset + 4 > bytes.size) break
                    offset += 4
                }
                else -> break
            }
        }
        return ParsedProtobufFields(strings, ints)
    }

    private fun emojiRuntimeFromSpec(value: String): MassSendEmojiRuntime? {
        val parts = value.split('\n')
        if (parts.size != 8) return null
        val payloadClass = KavaReflector.loadClass(parts[0], context.hostClassLoader()) ?: return null
        val payloadConstructor = KavaReflector.declaredConstructors(payloadClass)
            .singleOrNull { it.parameterTypes.isEmpty() } ?: return null
        val toByteArray = KavaReflector.findMethodRecursive(payloadClass, "toByteArray")
            ?.takeIf { it.parameterTypes.isEmpty() && it.returnType == ByteArray::class.java }
            ?: return null
        val fields = parts.drop(1).map { name ->
            KavaReflector.findFieldRecursive(payloadClass, name) ?: return null
        }
        if (fields[0].type != String::class.java ||
            fields[1].type != Int::class.javaPrimitiveType ||
            fields[2].type != Int::class.javaPrimitiveType ||
            fields[4].type != Int::class.javaPrimitiveType ||
            fields[5].type != String::class.java ||
            fields[6].type != Int::class.javaPrimitiveType
        ) return null
        val bufferConstructor = KavaReflector.declaredConstructors(fields[3].type)
            .singleOrNull { it.parameterTypes.isEmpty() } ?: return null
        return MassSendEmojiRuntime(
            payloadConstructor,
            toByteArray,
            fields[0],
            fields[1],
            fields[2],
            fields[3],
            bufferConstructor,
            fields[4],
            fields[5],
            fields[6]
        )
    }

    private fun runtimeFromAnchor(
        cacheKey: String,
        anchor: Method,
        sceneEndData: MethodData?
    ): MassSendRuntime? {
        val sceneClass = anchor.declaringClass
        val sceneConstructor = KavaReflector.declaredConstructors(sceneClass)
            .firstOrNull(::isSceneConstructor) ?: return null
        val infoClass = sceneConstructor.parameterTypes[0]
        val infoConstructor = KavaReflector.declaredConstructors(infoClass)
            .firstOrNull { it.parameterTypes.isEmpty() } ?: return null
        val packageName = sceneClass.name.substringBeforeLast('.', "")
        if (packageName.isBlank()) return null
        val sceneEndMethod = KavaReflector.declaredMethods(sceneClass)
            .singleOrNull(::isSceneEndMethod) ?: return null
        val doSceneMethod = KavaReflector.declaredMethods(sceneClass)
            .singleOrNull(::isDoSceneMethod)
        val infoFields = resolveInfoFields(infoClass, infoConstructor) ?: return null
        val storageGetter = locateStorageGetter(
            cacheKey = cacheKey,
            sceneEndMethod = sceneEndMethod,
            sceneEndData = sceneEndData,
            packageName = packageName,
            infoClass = infoClass
        )
        val coreClass = storageGetter?.declaringClass
        val storageClass = storageGetter?.returnType
        val imageBuilder = storageClass?.let { findImageBuilder(it, infoClass) }
        val limitServiceGetter = coreClass?.let {
            findLimitServiceGetter(it, storageClass, packageName)
        }
        val limitMethod = limitServiceGetter?.let { findLimitMethod(it.returnType) }
        return MassSendRuntime(
            sceneConstructor = sceneConstructor,
            infoConstructor = infoConstructor,
            doSceneMethod = doSceneMethod,
            sceneEndMethod = sceneEndMethod,
            infoFields = infoFields,
            storageGetter = storageGetter,
            imageBuilder = imageBuilder,
            limitServiceGetter = limitServiceGetter,
            limitMethod = limitMethod
        )
    }

    private fun locateStorageGetter(
        cacheKey: String,
        sceneEndMethod: Method,
        sceneEndData: MethodData?,
        packageName: String,
        infoClass: Class<*>
    ): Method? {
        DexMethodCache.load(
            methodPrefs,
            cacheKey,
            context.hostClassLoader(),
            CACHE_STORAGE_GETTER
        )?.takeIf { isStorageGetter(it, packageName, infoClass) }?.let { return it }

        val fromProvidedData = sceneEndData?.let {
            extractStorageGetterFromInvokes(it, packageName, infoClass)
        }
        val resolved = fromProvidedData
            ?: locateStorageGetterFromSceneEnd(sceneEndMethod, packageName, infoClass)
            ?: locateStorageGetterBySubCoreString(packageName, infoClass)
            ?: locateStorageGetterLegacy(packageName, infoClass)
        if (resolved != null) {
            DexMethodCache.save(methodPrefs, cacheKey, CACHE_STORAGE_GETTER, resolved)
        } else {
            DexMethodCache.clear(methodPrefs, cacheKey, CACHE_STORAGE_GETTER)
        }
        return resolved
    }

    private fun locateStorageGetterFromSceneEnd(
        sceneEndMethod: Method,
        packageName: String,
        infoClass: Class<*>
    ): Method? {
        return runCatching {
            context.dexKitBridge().findMethod(
                FindMethod().apply {
                    matcher(MethodMatcher().apply {
                        declaredClass(sceneEndMethod.declaringClass.name)
                        name(sceneEndMethod.name)
                        returnType("void")
                    })
                }
            ).mapNotNull { methodData ->
                extractStorageGetterFromInvokes(methodData, packageName, infoClass)
            }.distinctBy { it.toGenericString() }.singleOrNull()
        }.getOrNull()
    }

    private fun extractStorageGetterFromInvokes(
        methodData: MethodData,
        packageName: String,
        infoClass: Class<*>
    ): Method? {
        return methodData.invokes.mapNotNull { invokeData ->
            runCatching { invokeData.getMethodInstance(context.hostClassLoader()) }.getOrNull()
        }.filter { isStorageGetter(it, packageName, infoClass) }
            .distinctBy { it.toGenericString() }
            .singleOrNull()
    }

    private fun locateStorageGetterBySubCoreString(
        packageName: String,
        infoClass: Class<*>
    ): Method? {
        return runCatching {
            context.dexKitBridge().findMethod(
                FindMethod().apply {
                    matcher(MethodMatcher().apply {
                        usingStrings(listOf("MicroMsg.SubCoreMassSend"))
                    })
                }
            ).mapNotNull { data ->
                KavaReflector.loadClass(data.className, context.hostClassLoader())
            }.distinct()
                .flatMap { clazz -> KavaReflector.declaredMethods(clazz) }
                .filter { isStorageGetter(it, packageName, infoClass) }
                .distinctBy { it.toGenericString() }
                .singleOrNull()
        }.getOrNull()
    }

    private fun locateStorageGetterLegacy(packageName: String, infoClass: Class<*>): Method? {
        val coreClass = KavaReflector.loadClass("$packageName.k0", context.hostClassLoader()) ?: return null
        return KavaReflector.declaredMethods(coreClass)
            .singleOrNull { isStorageGetter(it, packageName, infoClass) }
    }

    private fun isStorageGetter(method: Method, packageName: String, infoClass: Class<*>): Boolean {
        return Modifier.isStatic(method.modifiers) &&
            method.parameterTypes.isEmpty() &&
            method.declaringClass.name.substringBeforeLast('.', "") == packageName &&
            method.returnType.name.substringBeforeLast('.', "") == packageName &&
            method.returnType != method.declaringClass &&
            findImageBuilder(method.returnType, infoClass) != null
    }

    private fun findImageBuilder(storageClass: Class<*>, infoClass: Class<*>): Method? {
        return KavaReflector.declaredMethods(storageClass).singleOrNull { method ->
            val types = method.parameterTypes
            !Modifier.isStatic(method.modifiers) &&
                method.returnType == infoClass && types.size == 4 &&
                types[0] == String::class.java && types[1] == String::class.java &&
                types[2] == Int::class.javaPrimitiveType && types[3] == Int::class.javaPrimitiveType
        }
    }

    private fun findLimitServiceGetter(
        coreClass: Class<*>,
        storageClass: Class<*>?,
        packageName: String
    ): Method? {
        return KavaReflector.declaredMethods(coreClass).singleOrNull { method ->
            Modifier.isStatic(method.modifiers) &&
                method.parameterTypes.isEmpty() &&
                method.returnType != coreClass &&
                method.returnType != storageClass &&
                method.returnType.name.substringBeforeLast('.', "") == packageName &&
                findLimitMethod(method.returnType) != null
        }
    }

    private fun findLimitMethod(limitServiceClass: Class<*>): Method? {
        return KavaReflector.declaredMethods(limitServiceClass).singleOrNull { method ->
            !Modifier.isStatic(method.modifiers) &&
                method.parameterTypes.isEmpty() &&
                method.returnType == Int::class.javaPrimitiveType
        }
    }

    private fun resolveInfoFields(
        infoClass: Class<*>,
        infoConstructor: Constructor<*>
    ): InfoFields? {
        val emojiBytesField = KavaReflector.declaredFields(infoClass)
            .singleOrNull { !Modifier.isStatic(it.modifiers) && it.type == ByteArray::class.java }
            ?: KavaReflector.findFieldRecursive(infoClass, "y")
                ?.takeIf { it.type == ByteArray::class.java }
            ?: return null
        resolveInfoFieldsFromCursor(infoClass, infoConstructor, emojiBytesField)?.let { return it }
        return resolveInfoFieldsLegacy(infoClass, emojiBytesField)
    }

    /**
     * 通过 MasSendInfo.convertFrom(Cursor) 按固定列序动态映射所有混淆字段：
     * 1=status, 4=filename(content), 6=tolist, 7=tolistcount, 8=msgtype,
     * 9=mediatime, 11=datalen, 14=reserved1。
     */
    private fun resolveInfoFieldsFromCursor(
        infoClass: Class<*>,
        infoConstructor: Constructor<*>,
        emojiBytesField: Field
    ): InfoFields? {
        val convertFrom = KavaReflector.declaredMethods(infoClass).singleOrNull { method ->
            !Modifier.isStatic(method.modifiers) &&
                method.returnType == Void.TYPE &&
                method.parameterTypes.size == 1 &&
                method.parameterTypes[0] == Cursor::class.java
        } ?: return null
        return runCatching {
            val probe = KavaReflector.newInstance(infoConstructor) ?: return null
            val cursor = Proxy.newProxyInstance(
                Cursor::class.java.classLoader,
                arrayOf(Cursor::class.java)
            ) { _, method, args ->
                val col = (args?.getOrNull(0) as? Number)?.toInt() ?: -1
                when (method.name) {
                    "getString" -> "$CURSOR_STR_PREFIX$col"
                    "getInt" -> CURSOR_INT_BASE + col
                    "getLong" -> CURSOR_INT_BASE.toLong() + col
                    else -> defaultReturnValue(method.returnType)
                }
            }
            KavaReflector.invokeOrThrow(convertFrom, probe, cursor)
            val fields = KavaReflector.declaredFields(infoClass)
                .filter { !Modifier.isStatic(it.modifiers) }
            val stringByCol = HashMap<Int, Field>()
            val intByCol = HashMap<Int, Field>()
            for (field in fields) {
                when (field.type) {
                    String::class.java -> {
                        val value = KavaReflector.readField(field, probe) as? String ?: continue
                        if (value.startsWith(CURSOR_STR_PREFIX)) {
                            value.removePrefix(CURSOR_STR_PREFIX).toIntOrNull()?.let { col ->
                                stringByCol[col] = field
                            }
                        }
                    }
                    Int::class.javaPrimitiveType -> {
                        val value = (KavaReflector.readField(field, probe) as? Number)?.toInt()
                            ?: continue
                        val col = value - CURSOR_INT_BASE
                        if (col in 0..32) intByCol[col] = field
                    }
                }
            }
            InfoFields(
                statusField = intByCol[1] ?: return null,
                contentField = stringByCol[4] ?: return null,
                contactField = stringByCol[6] ?: return null,
                countField = intByCol[7] ?: return null,
                msgTypeField = intByCol[8] ?: return null,
                durationField = intByCol[9] ?: return null,
                dataLenField = intByCol[11] ?: return null,
                videoReservedField = intByCol[14] ?: return null,
                emojiBytesField = emojiBytesField
            )
        }.getOrNull()
    }

    private fun resolveInfoFieldsLegacy(infoClass: Class<*>, emojiBytesField: Field): InfoFields? {
        fun intField(name: String): Field? =
            KavaReflector.findFieldRecursive(infoClass, name)
                ?.takeIf { it.type == Int::class.javaPrimitiveType }

        fun stringField(name: String): Field? =
            KavaReflector.findFieldRecursive(infoClass, name)
                ?.takeIf { it.type == String::class.java }

        return InfoFields(
            statusField = intField("e") ?: return null,
            contentField = stringField("h") ?: return null,
            contactField = stringField("j") ?: stringField("m") ?: return null,
            countField = intField("n") ?: return null,
            msgTypeField = intField("o") ?: return null,
            durationField = intField("p") ?: return null,
            dataLenField = intField("r") ?: return null,
            videoReservedField = intField("u") ?: return null,
            emojiBytesField = emojiBytesField
        )
    }

    private fun defaultReturnValue(type: Class<*>): Any? {
        if (!type.isPrimitive || type == Void.TYPE) return null
        return when (type) {
            java.lang.Boolean.TYPE -> false
            java.lang.Byte.TYPE -> 0.toByte()
            java.lang.Short.TYPE -> 0.toShort()
            java.lang.Integer.TYPE -> 0
            java.lang.Long.TYPE -> 0L
            java.lang.Float.TYPE -> 0f
            java.lang.Double.TYPE -> 0.0
            java.lang.Character.TYPE -> '\u0000'
            else -> null
        }
    }

    private fun isSceneConstructor(constructor: Constructor<*>): Boolean {
        val types = constructor.parameterTypes
        return types.size == 3 &&
            types[1] == Boolean::class.javaPrimitiveType &&
            types[2] == Int::class.javaPrimitiveType &&
            types[0].name.substringBeforeLast('.', "") == constructor.declaringClass.name.substringBeforeLast('.', "")
    }

    private fun isSceneEndMethod(method: Method): Boolean {
        return !Modifier.isStatic(method.modifiers) &&
            method.name == "onGYNetEnd" &&
            method.returnType == Void.TYPE &&
            method.parameterTypes.size == 6
    }

    private fun isDoSceneMethod(method: Method): Boolean {
        return !Modifier.isStatic(method.modifiers) &&
            method.name == "doScene" &&
            method.returnType == Int::class.javaPrimitiveType &&
            method.parameterTypes.size == 2
    }

    private fun buildEmojiBytes(
        runtime: MassSendEmojiRuntime,
        payload: WeChatEmojiApi.MassSendPayload
    ): ByteArray? {
        val value = KavaReflector.newInstance(runtime.payloadConstructor) ?: return null
        val emptyBuffer = KavaReflector.newInstance(runtime.bufferConstructor) ?: return null
        KavaReflector.writeField(runtime.md5Field, value, payload.md5)
        KavaReflector.writeField(runtime.startField, value, 0)
        KavaReflector.writeField(runtime.sizeField, value, payload.size)
        KavaReflector.writeField(runtime.bufferField, value, emptyBuffer)
        KavaReflector.writeField(runtime.typeField, value, payload.type)
        KavaReflector.writeField(runtime.contentField, value, payload.content)
        KavaReflector.writeField(runtime.reservedField, value, 0)
        return KavaReflector.invoke(runtime.toByteArrayMethod, value) as? ByteArray
    }

    private fun readIntField(field: Field?, target: Any?): Int {
        if (field == null || target == null) return -1
        return (KavaReflector.readField(field, target) as? Number)?.toInt() ?: -1
    }

    private data class CreatedMassSendInfo(
        val info: Any,
        val sceneMode: Int
    )

    private data class InfoFields(
        val statusField: Field,
        val contentField: Field,
        val contactField: Field,
        val countField: Field,
        val msgTypeField: Field,
        val durationField: Field,
        val dataLenField: Field,
        val videoReservedField: Field,
        val emojiBytesField: Field
    )

    private data class ParsedProtobufFields(
        val strings: Map<Int, String>,
        val ints: Map<Int, Int>
    )

    private data class MassSendRuntime(
        val sceneConstructor: Constructor<*>,
        val infoConstructor: Constructor<*>,
        val doSceneMethod: Method?,
        val sceneEndMethod: Method,
        val infoFields: InfoFields,
        val storageGetter: Method?,
        val imageBuilder: Method?,
        val limitServiceGetter: Method?,
        val limitMethod: Method?,
        val emojiRuntime: MassSendEmojiRuntime? = null,
        val nativeSubmitRuntime: NativeSubmitRuntime? = null
    )

    private data class NativeSubmitRuntime(
        val dispatcherGetter: Method,
        val submitMethod: Method
    )

    private data class MassSendEmojiRuntime(
        val payloadConstructor: Constructor<*>,
        val toByteArrayMethod: Method,
        val md5Field: Field,
        val startField: Field,
        val sizeField: Field,
        val bufferField: Field,
        val bufferConstructor: Constructor<*>,
        val typeField: Field,
        val contentField: Field,
        val reservedField: Field
    ) {
        fun encode(): String = listOf(
            payloadConstructor.declaringClass.name,
            md5Field.name,
            startField.name,
            sizeField.name,
            bufferField.name,
            typeField.name,
            contentField.name,
            reservedField.name
        ).joinToString("\n")
    }

    private data class PreparedSnapshot(
        val snapshot: SelectedMessageSnapshot,
        val emojiPayload: WeChatEmojiApi.MassSendPayload?,
        val voicePayload: WeChatVoiceApi.MassSendPayload?
    )

    private data class SendJob(
        val snapshot: SelectedMessageSnapshot,
        val targets: List<String>,
        val emojiPayload: WeChatEmojiApi.MassSendPayload?,
        val voicePayload: WeChatVoiceApi.MassSendPayload?,
        val targetBatchIndex: Int
    )

    private data class SendBatch(
        val id: String,
        val jobs: List<SendJob>,
        val total: Int,
        val onComplete: ((Int, Int, Boolean) -> Unit)?,
        val targetBatchDelayMillis: Long,
        val itemDelayMillis: Long,
        var index: Int = 0,
        var success: Int = 0
    )

    companion object {
        private const val PREFS_NAME = "Hchat_selected_message_method_cache"
        private const val CACHE_ANCHOR = "official_mass_send_anchor_v1"
        private const val CACHE_STORAGE_GETTER = "official_mass_send_storage_getter_v1"
        private const val CACHE_EMOJI_CALLBACK = "official_mass_send_emoji_callback_v3"
        private const val CACHE_EMOJI_SPEC = "official_mass_send_emoji_spec_v3"
        private const val CACHE_NATIVE_DISPATCHER_GETTER = "official_mass_send_dispatcher_getter_v1"
        private const val CACHE_NATIVE_SUBMIT = "official_mass_send_submit_v1"
        private const val HOOK_ID_SCENE_END = "selected_messages.official_mass_send.scene_end"
        private const val HOOK_ID_DO_SCENE = "selected_messages.official_mass_send.do_scene"
        private const val CURSOR_STR_PREFIX = "__hchat_mass_col_"
        private const val CURSOR_INT_BASE = 0x48430000
        private const val DEFAULT_CONTACT_LIMIT = 500
        private const val NEXT_SEND_DELAY_MS = 500L
        private const val IMAGE_ORIGINAL_MODE = 1
        private const val MASS_SEND_STATUS_DONE = 199
        private const val MASS_SEND_VIDEO_RESERVED = 2
    }
}
