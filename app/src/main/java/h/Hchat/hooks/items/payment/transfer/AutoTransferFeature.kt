package h.Hchat.hooks.items.payment.transfer

import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import h.Hchat.event.Events
import h.Hchat.hooks.api.contact.WeChatAccountApi
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.api.message.WeChatMessageObserveApi
import h.Hchat.hooks.api.payment.TransferOperationParams
import h.Hchat.hooks.api.payment.TransferQueryParams
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import java.util.concurrent.ConcurrentHashMap

class AutoTransferFeature : BaseFeature() {
    private val mainHandler = Handler(Looper.getMainLooper())
    // 完成后仅保留时间戳，延迟任务凭对象身份确认自己仍持有这笔转账。
    private class TransferMark(val pending: Boolean = false) {
        val createdAt = SystemClock.elapsedRealtime()
    }

    private val handledTransfers = ConcurrentHashMap<String, TransferMark>()
    private lateinit var settings: AutoTransferSettings
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if ((key == null || key == AutoTransferSettings.KEY_ENABLE) && !settings.isEnabled()) {
            mainHandler.removeCallbacksAndMessages(null)
            // 使在途查询回调失效，保留已提交及已结束的单号，避免重开后重复操作。
            handledTransfers.entries.removeIf { it.value.pending }
        }
    }
    @Volatile private var destroyed = false
    @Volatile private var observerInstalled = false
    @Volatile private var feedback: TransferSuccessFeedback? = null

    override fun featureId(): String = ID

    override fun name(): String = "自动收款"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(AutoTransferSettingsProvider())
    }

    @Throws(Throwable::class)
    override fun onFeatureInstall(context: FeatureContext) {
        settings = AutoTransferSettings(context.hostContext())
        settings.getHostPreferences()?.registerOnSharedPreferenceChangeListener(preferenceListener)
        scheduleInstall(context)
        subscribe(Events.DexReady::class.java) {
            scheduleInstall(context)
        }
    }

    override fun onFeatureDestroy(context: FeatureContext) {
        destroyed = true
        if (::settings.isInitialized) {
            settings.getHostPreferences()?.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        }
        DexInstallScheduler.cancel(ID)
        mainHandler.removeCallbacksAndMessages(null)
        handledTransfers.clear()
        feedback = null
    }

    private fun scheduleInstall(context: FeatureContext) {
        DexInstallScheduler.schedule(ID, name(), stage = DexInstallScheduler.Stage.WARMUP) {
            if (destroyed) return@schedule true
            try {
                TransferReceiveAccountStore.install(context, ::logError)
                if (feedback == null) {
                    feedback = TransferSuccessFeedback(context.hostContext(), ::logError)
                }
                if (observerInstalled) return@schedule true
                val observer = WeChatApis.message().observe()
                if (observer == null || !observer.isAvailable) {
                    logError("消息观察不可用，自动收款未安装", null)
                    return@schedule false
                } else {
                    trackSubscription(observer.subscribe(::handleMessage))
                    observerInstalled = true
                    return@schedule true
                }
            } catch (e: Throwable) {
                logError("自动收款安装失败", e)
                false
            }
        }
    }

    private fun handleMessage(message: WeChatMessageObserveApi.ObservedMessage?) {
        if (destroyed || message == null || !message.isApp) return
        val rawContent = message.content.ifBlank { message.xml }
        if (!rawContent.contains("<wcpayinfo")) return
        if (!settings.isEnabled()) return
        val info = TransferMessageParser.parse(rawContent, message.sender) ?: return
        val owner = WeChatApis.account()?.selfWxId().orEmpty()
        if (owner.isBlank()) return
        val key = "$owner:${info.transactionId}:${info.transId}"
        cleanupHandledTransfers()
        if (!info.pending) {
            // 已收到领取或退回状态，取消同一单号正在等待的任务。
            handledTransfers[key] = TransferMark()
            return
        }
        if (message.outgoing || info.payerUsername.isBlank() || info.payerUsername == owner) return
        if (info.receiverUsername.isNotBlank() && info.receiverUsername != owner) return
        val rule = TransferRuleResolver(settings).resolve(message.talker, info.payerUsername)
        if (!rule.enabled) return
        val reason = rejectReason(rule, info, message)
        if (reason != null && !rule.refundRejected) return
        val task = PendingTransfer(key, owner, message, info, rule.receiveAccount, reason)
        if (handledTransfers.putIfAbsent(key, task.mark) != null) return
        val delay = rule.nextDelayMillis()
        if (delay > 0L) mainHandler.postDelayed(task, delay) else task.run()
    }

    private fun rejectReason(
        rule: TransferEffectiveRule,
        info: TransferMessageInfo,
        message: WeChatMessageObserveApi.ObservedMessage
    ): String? {
        val payer = info.payerUsername.ifBlank { message.sender }
        val talker = message.talker
        val group = message.group || talker.endsWith("@chatroom")
        if (rule.isInQuietTime()) return "当前处于禁收时段"
        when (rule.listMode) {
            1 -> {
                val allowed = idInList(payer, rule.whitelist) || (group && idInList(talker, rule.whitelist))
                if (!allowed) return "非白名单"
            }
            2 -> {
                val blocked = idInList(payer, rule.blacklist) || (group && idInList(talker, rule.blacklist))
                if (blocked) return "黑名单"
            }
        }

        if (rule.amountEnabled) {
            val limit = rule.amountValue.toDoubleOrNull() ?: 0.0
            val matched = when (rule.amountCondition) {
                0 -> info.amount > limit
                2 -> kotlin.math.abs(info.amount - limit) < 0.01
                else -> info.amount < limit
            }
            val action = rule.amountAction
            if (action == 0 && matched) return "金额规则"
            if (action == 1 && !matched) return "金额规则"
        }

        val keywordMode = rule.keywordMode
        val hasKeyword = TransferMessageParser.containsKeywords(info.rawXml, rule.keywords)
        if (keywordMode == 1 && !hasKeyword) return "缺少关键词"
        if (keywordMode == 2 && hasKeyword) return "关键词规则"
        return null
    }

    private inner class PendingTransfer(
        val key: String,
        private val owner: String,
        private val message: WeChatMessageObserveApi.ObservedMessage,
        private val info: TransferMessageInfo,
        private val selected: String,
        private val refundReason: String?
    ) : Runnable {
        val mark = TransferMark(pending = true)
        private var waits = 0
        private var queried = false
        private var account: TransferReceiveAccount? = null

        private fun currentRule(): TransferEffectiveRule? {
            if (destroyed || handledTransfers[key] !== mark || !settings.isEnabled()) return null
            val active = WeChatApis.account()?.getSelfProfileField(WeChatAccountApi.FIELD_WXID)
            if (active != owner) return null
            val latest = TransferRuleResolver(settings).resolve(message.talker, info.payerUsername)
            // 旧版回复步骤在读取时生成临时 ID，不能据此判定收款规则发生变化。
            if (!latest.enabled || latest.receiveAccount != selected) return null
            if (refundReason != null && !latest.refundRejected) return null
            return latest.takeIf { rejectReason(it, info, message) == refundReason }
        }

        override fun run() {
            if (destroyed || handledTransfers[key] !== mark || !settings.isEnabled()) return
            val api = WeChatApis.payment().transfers()
            if (api == null || !api.canOperate() || WeChatApis.network()?.isReady() != true) {
                // 只等待提交入口。进入 receive/refund 后，即使返回失败也不能推断请求没有送出。
                if (waits < MAX_QUEUE_WAITS) {
                    waits++
                    mainHandler.postDelayed(this, QUEUE_WAIT_MS)
                } else {
                    logError("自动转账处理失败，等待微信网络队列超时", null)
                }
                return
            }
            val rule = currentRule() ?: return
            if (refundReason == null && !queried && selected != TransferReceiveAccountStore.DEFAULT_KEY) {
                account = TransferReceiveAccountStore.find(settings.hostContext(), selected)
                if (account == null && api.canQuery()) {
                    queried = true
                    val query = TransferQueryParams(
                        transactionId = info.transactionId,
                        transId = info.transId,
                        invalidTime = info.invalidTime,
                        groupUsername = groupUsername(),
                        transferAttach = info.transferAttach
                    )
                    val started = api.query(query) { result ->
                        if (currentRule() == null) return@query
                        if (result != null && result.errorCode == 0) {
                            val accounts = TransferReceiveAccountStore.captureResponse(settings.hostContext(), result.response)
                            account = TransferReceiveAccountStore.find(accounts, selected)
                        }
                        run()
                    }
                    if (started) return
                }
            }

            val params = TransferOperationParams(
                transactionId = info.transactionId,
                transId = info.transId,
                totalFee = info.totalFee,
                username = info.payerUsername,
                invalidTime = info.invalidTime,
                groupUsername = groupUsername(),
                recvAccountType = account?.accountType ?: 0,
                bindSerial = account?.bindSerial.orEmpty(),
                subRecvChannelId = account?.subChannelId ?: 0L,
                transferAttach = info.transferAttach
            )
            if (!handledTransfers.replace(key, mark, TransferMark())) return
            if (refundReason != null) {
                if (!api.refund(params)) logError("自动退回失败: $refundReason ${api.lastFailureReason()}", null)
            } else if (api.receive(params)) {
                feedback?.onReceived(key, message, info, rule)
            } else {
                logError("自动收款失败: ${api.lastFailureReason()}", null)
            }
        }

        private fun groupUsername(): String = message.talker.takeIf {
            message.group || it.endsWith("@chatroom")
        }.orEmpty()
    }

    private fun cleanupHandledTransfers() {
        if (handledTransfers.size < 64) return
        val deadline = SystemClock.elapsedRealtime() - HANDLED_TRANSFER_TTL_MS
        handledTransfers.entries.removeIf { it.value.createdAt < deadline }
    }

    private fun idInList(id: String?, value: String): Boolean {
        if (id.isNullOrBlank()) return false
        return value.split("|", ",", "，", "\n", "\r")
            .any { it.trim() == id }
    }

    companion object {
        const val ID = "auto_transfer"
        private const val MAX_QUEUE_WAITS = 3
        private const val QUEUE_WAIT_MS = 1_000L
        private const val HANDLED_TRANSFER_TTL_MS = 60 * 60 * 1000L
    }
}
