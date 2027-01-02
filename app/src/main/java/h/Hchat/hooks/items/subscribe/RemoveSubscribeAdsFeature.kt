package h.Hchat.hooks.items.subscribe

import android.content.Context
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.preferences.ConfigStore
import h.Hchat.ui.FeatureSettingsProvider
import h.Hchat.ui.SimpleFeatureSettingsProvider
import h.Hchat.hooks.items.AdFeatureLog
import h.Hchat.utils.KavaReflector
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** 公众号信息流广告。订阅消息、普通品牌卡和广告卡共用部分方法，必须按服务实例区分。 */
class RemoveSubscribeAdsFeature : BaseFeature() {
    @Volatile private var enabled = DEFAULT_ENABLE
    private var enabledPreferences: android.content.SharedPreferences? = null
    private var enabledListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null

    override fun featureId() = ID

    override fun name() = "去除公众号信息流广告"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(
            object : SimpleFeatureSettingsProvider(
                ID,
                name(),
                "隐藏公众号信息流中的广告卡片",
                FeatureSettingsProvider.CATEGORY_PRACTICAL
            ) {}
        )
    }

    override fun onFeatureInstall(context: FeatureContext) {
        val prefs = context.configStore().getFeaturePrefs(ID)
        enabledPreferences = prefs
        enabled = prefs.getBoolean(KEY_ENABLE, DEFAULT_ENABLE)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KEY_ENABLE) enabled = prefs.getBoolean(KEY_ENABLE, DEFAULT_ENABLE)
        }
        enabledListener = listener
        prefs.registerOnSharedPreferenceChangeListener(listener)
        install(context.hostContext(), context.hostClassLoader(), enabledState = { enabled })
    }

    override fun onFeatureDestroy(context: FeatureContext) {
        enabledListener?.let { listener -> enabledPreferences?.unregisterOnSharedPreferenceChangeListener(listener) }
        enabledListener = null
        enabledPreferences = null
    }

    companion object {
        const val ID = "remove_subscribe_ads"
        const val KEY_ENABLE = "enabled"
        const val DEFAULT_ENABLE = false
        private const val TAG = "[Hchat:SubscribeAds]"
        private const val AD_CARD_TYPE = 1

        /** 由 MagicAdBrandService 的构造点核对，p0 创建 b0，普通品牌服务 g2 创建 c2。 */
        private class Targets(
            val bridge: String,
            val cardListClass: String,
            val cardListMethod: String,
            packageName: String,
            val serviceEnabled: String,
            val cardEnabled: String,
            val frame: String,
            val adInfo: String,
            val oftenRead: String,
            val dispatch: String,
            val sendEvent: String,
            val sendMessage: String,
            val eventBase: String,
            val hasBrsTimeline: Boolean = false
        ) {
            val service = "$packageName.p0"
            val serviceBase = "$packageName.w1"
            val fetchTask = "$packageName.m0"
            val frameTask = "$packageName.v1"
            val adInstance = "$packageName.b0"
            val eventOwner = "$packageName.i1"
        }

        private val targets = mapOf(
            "8.0.80" to Targets(
                bridge = "com.tencent.wechat.mm.biz.m1",
                cardListClass = "px.b", cardListMethod = "Fj", packageName = "wx",
                serviceEnabled = "Oj", cardEnabled = "Qj", frame = "Rj",
                adInfo = "Xj", oftenRead = "Zj", dispatch = "Ej",
                sendEvent = "H1", sendMessage = "P9", eventBase = "mu0.i"
            ),
            "8.0.81" to Targets(
                bridge = "com.tencent.wechat.mm.biz.n1",
                cardListClass = "dy.e", cardListMethod = "Sj", packageName = "ky",
                serviceEnabled = "hk", cardEnabled = "jk", frame = "kk",
                adInfo = "qk", oftenRead = "sk", dispatch = "Rj",
                sendEvent = "G1", sendMessage = "la", eventBase = "bw0.i",
                hasBrsTimeline = true
            )
        )
        val SUPPORTED_WECHAT_VERSIONS = targets.keys
        private val JNI_METHODS = setOf("e", "f", "g", "h")
        private val NATIVE_EVENT_CLASSES = listOf(
            "com.tencent.wechat.mm.biz.ZIDL_fvl8iIsEB",
            "com.tencent.wechat.mm.finder_box.ZIDL_ql26v1FcB"
        )
        private val NATIVE_AD_EVENTS = listOf("ZIDL_AV", "ZIDL_BV")
        private val AD_EVENTS = setOf("onAdServerInfo", "onRecFeedsAdServerInfo", "onOftenReadAdServerInfo")

        private val hits = AtomicInteger()
        private val dropped = AtomicInteger()

        private val switchLogged = AtomicBoolean(false)
        /** 各门"首次命中"标记：首次用 boot（不怕采集关闭），之后才走 event。 */
        private val pullLogged = AtomicBoolean(false)
        private val cardGateLogged = AtomicBoolean(false)
        private val frameSubmitLogged = AtomicBoolean(false)
        private val eventGateLogged = AtomicBoolean(false)
        private val nativeGateLogged = AtomicBoolean(false)
        private val installedLoaders = Collections.synchronizedSet(HashSet<String>())
        private val lock = Any()

        /** 事件门延迟重试的单线程调度器；lazy 保证定位一次就成功的常规路径不会创建线程。 */
        private val retryExecutor: java.util.concurrent.ScheduledExecutorService by lazy {
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "Hchat-SubscribeAds-Retry").apply { isDaemon = true }
            }
        }

        @Volatile
        private var mounted = false

        /**
         * 最近一次挂载的逐门结果。
         *
         * 单独存一份的原因：挂载只发生一次，而用户往往在页面出现广告之后才打开
         * 「记录运行日志」，那时候启动期的 buffered 日志可能已经被缓冲上限挤掉。
         * 把它拼进"卡片门首次命中"那条日志里，只要这道门命中过，就一定能看到
         * 其余门到底挂没挂上 —— 这是判断"广告走的是哪条通路"的唯一依据。
         */
        @Volatile
        private var mountSummary = "未记录（安装入口未执行）"

        /**
         * 安装时拿到的宿主上下文与 ClassLoader。
         *
         * 挂载日志发生在 `ModuleEntry.onCreate` 之后的几百毫秒，那时
         * `WeChatApis` 可能还没被 `WechatApiFeature` 注入（`versionApi` 为 null），
         * 于是"微信 未知"。把宿主参数留一份，版本探测就可以自己直接查，
         * 不再依赖 API 的初始化顺序。
         */
        @Volatile
        private var hostContext: Context? = null

        @Volatile
        private var hostClassLoader: ClassLoader? = null

        /** 安装时 HookRegistry 的代次；unhookAll 之后必须重装，否则功能会静默失效。 */
        @Volatile
        private var installedGeneration = Long.MIN_VALUE

        data class Stats(val mounted: Boolean, val hits: Int, val dropped: Int)

        fun stats(): Stats = Stats(mounted, hits.get(), dropped.get())

        fun resetStats() {
            hits.set(0)
            dropped.set(0)
        }

        private fun versionName(context: Context): String? = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull()

        fun isSupportedVersion(context: Context?): Boolean =
            context != null && versionName(context) in SUPPORTED_WECHAT_VERSIONS

        @JvmStatic
        fun isEnabled(context: Context?): Boolean =
            isSupportedVersion(context) && ConfigStore(context!!).getBoolean(ID, KEY_ENABLE, DEFAULT_ENABLE)

        /**
         * 幂等安装。onCreate 之后的早期入口与 FeatureManager 都会调用，
         * 同一个 ClassLoader + 同一个 Hook 代次只挂一次。
         *
         * 全部走反射、不碰 DexKit。
         */
        @JvmStatic
        @JvmOverloads
        fun install(
            context: Context?,
            classLoader: ClassLoader?,
            enabledState: (() -> Boolean)? = null
        ): Boolean {
            if (context == null || classLoader == null) return false
            val target = targets[versionName(context)] ?: return false
            hostContext = context
            hostClassLoader = classLoader
            val loaderKey = classLoader.javaClass.name + "@" + System.identityHashCode(classLoader)
            val generation = HookRegistry.get().installationGeneration()
            synchronized(lock) {
                if (installedGeneration != generation) {
                    // Hook 被整体卸载过（设置变更重建），之前的挂载点已失效。
                    installedLoaders.clear()
                    installedGeneration = generation
                    mounted = false
                } else if (installedLoaders.contains(loaderKey)) {
                    return mounted
                }
                val enabledFlag: () -> Boolean = enabledState ?: { isEnabled(context) }
                val pullHooks = target.hookAdPullGate(classLoader, enabledFlag)
                val cardGate = target.hookCardListGate(classLoader, enabledFlag)
                val fetchTaskGate = target.hookAdFetchTaskGate(classLoader, enabledFlag)
                val frameTaskGate = target.hookAdFrameTaskGate(classLoader, enabledFlag)
                val serviceGate = target.hookAdCardServiceGate(classLoader, enabledFlag)
                val frameGate = target.hookFrameSubmitGate(classLoader, enabledFlag)
                val gateTarget = target.hookEventGate(classLoader, enabledFlag)
                val brsHooks = if (target.hasBrsTimeline) hookBrsTimeline(classLoader, enabledFlag) else 0
                // 事件出口是混淆类，微信升级后可能定位不到；此时退回 native → Java
                // 的广告事件回调（明文类名），保证仍有拦截能力。
                val nativeHooks = if (gateTarget == null) {
                    hookNativeAdEvents(classLoader, enabledFlag)
                } else 0
                // 拉取门挂上了、两个事件出口却都定位不到：多半是 install 时（onCreate
                // 之后几百毫秒）Flutter 运行时类还没链接完，Class.forName 抛了
                // NoClassDefFoundError。等宿主首页加载完再补几次，只在失败路径上花成本。
                if (gateTarget == null && nativeHooks == 0 && pullHooks > 0) {
                    target.scheduleGateRetry(classLoader, enabledFlag, generation, 1)
                }
                val ok = pullHooks > 0 || cardGate || fetchTaskGate || frameTaskGate || serviceGate > 0 ||
                    frameGate || gateTarget != null || nativeHooks > 0 || brsHooks > 0
                if (ok) installedLoaders.add(loaderKey)
                mounted = ok
                // 用 boot 而不是 e：这条只在启动时打一次，用户往往是几秒后才打开
                // 「记录运行日志」，用 e 会正好落在采集关闭的窗口里，永远看不到。
                val summary =
                    "拉取门 $pullHooks/4，卡片门 ${if (cardGate) "已挂载" else "未命中"}" +
                        "，拉取任务门 ${if (fetchTaskGate) "已挂载" else "未命中"}" +
                        "，帧任务门 ${if (frameTaskGate) "已挂载" else "未命中"}" +
                        "，广告服务门 $serviceGate/7，推荐流 $brsHooks" +
                        "，帧提交门 ${if (frameGate) "已挂载" else "未命中"}" +
                        "，事件门 ${gateTarget ?: "未命中"}" +
                        "，native兜底 ${if (nativeHooks > 0) "已挂载" else "未启用"}"
                mountSummary = summary
                AdFeatureLog.boot(
                    (if (ok) "$TAG 广告拦截挂载：" else "$TAG 广告拦截挂载失败：") +
                        summary + "，微信 ${wechatVersion()}"
                )
                return ok
            }
        }

        /** 通路一：JSAPI 拉取参数入口。返回 false = 微信官方的"广告拉取失败"。 */
        private fun Targets.hookAdPullGate(loader: ClassLoader, enabled: () -> Boolean): Int {
            val methods = locateJniMethods(loader)
            var installed = 0
            for (method in methods) {
                val ok = runCatching {
                    HookRegistry.get().intercept(method, "subscribe_ads.pull.${method.name}") { chain ->
                        if (!enabled()) return@intercept chain.proceed()
                        hits.incrementAndGet()
                        if (pullLogged.compareAndSet(false, true)) {
                            AdFeatureLog.boot("$TAG 拦下广告拉取 ${method.name}")
                        } else {
                            AdFeatureLog.event("$TAG 拦下广告拉取 ${method.name}")
                        }
                        false
                    }
                    true
                }.onFailure {
                    AdFeatureLog.e("$TAG hook ${method.name} 失败: ${it.message}", it)
                }.getOrDefault(false)
                if (ok) installed++
            }
            return installed
        }

        // 只过滤广告服务的动态卡片。品牌、推荐和常读列表分别为 2、3、5。
        private fun Targets.hookCardListGate(loader: ClassLoader, enabled: () -> Boolean): Boolean {
            val method = exactMethod(cardListClass, loader, cardListMethod, Integer.TYPE)
                ?: run {
                    AdFeatureLog.event("$TAG 卡片列表接口 $cardListClass#$cardListMethod 不存在（微信 ${wechatVersion()}）")
                    return false
                }
            if (method.returnType != java.util.List::class.java) {
                AdFeatureLog.event("$TAG 卡片列表接口 $cardListClass#$cardListMethod 签名不匹配")
                return false
            }
            return runCatching {
                HookRegistry.get().intercept(method, "subscribe_ads.card_list") { chain ->
                    if (!enabled()) return@intercept chain.proceed()
                    val type = (chain.args.getOrNull(0) as? Int) ?: return@intercept chain.proceed()
                    if (type != AD_CARD_TYPE) return@intercept chain.proceed()
                    // 不能在这里反调原方法做统计：反射 invoke 会再次进入本 Hook 造成
                    // 无限递归；而且原方法是一次同步 ZIDL 调用，跳过它反而省一次跨语言开销。
                    dropped.incrementAndGet()
                    if (cardGateLogged.compareAndSet(false, true)) {
                        AdFeatureLog.boot(
                            "$TAG 丢弃广告卡片列表 cardType=$type，微信 ${wechatVersion()}，" +
                                "挂载：$mountSummary"
                        )
                        AdFeatureLog.boot(
                            "$TAG $cardListMethod($type) 调用方（${method.declaringClass.name}#${method.name}）" +
                                "：${callerTrace(method)}"
                        )
                    } else {
                        AdFeatureLog.event("$TAG 丢弃广告卡片列表 cardType=$type")
                    }
                    // 每次返回新列表：调用方（Flutter 桥）可能对返回值做 add/clear，
                    // 共享同一个实例会把状态带到下一次请求。
                    java.util.LinkedList<Any?>()
                }
                true
            }.onFailure {
                AdFeatureLog.e("$TAG hook $cardListClass#$cardListMethod 失败: ${it.message}", it)
            }.getOrDefault(false)
        }

        // 该任务仅由广告服务创建。
        private fun Targets.hookAdFetchTaskGate(loader: ClassLoader, enabled: () -> Boolean): Boolean {
            val method = exactMethod(fetchTask, loader, "run") ?: run {
                AdFeatureLog.event("$TAG 广告卡拉取任务 $fetchTask#run 未命中（微信 ${wechatVersion()}）")
                return false
            }
            if (method.parameterCount != 0 || method.returnType != java.lang.Void.TYPE) {
                AdFeatureLog.event("$TAG 广告卡拉取任务 $fetchTask#run 签名不匹配")
                return false
            }
            // void 方法：直接返回 null 即"整个 run() 不执行"。
            return hookFirstHit(
                method,
                enabled,
                "$fetchTask#run",
                "丢弃广告卡拉取任务"
            )
        }

        private fun Targets.hookAdFrameTaskGate(loader: ClassLoader, enabled: () -> Boolean): Boolean {
            val method = exactMethod(frameTask, loader, "run") ?: run {
                AdFeatureLog.event("$TAG 广告卡帧任务 $frameTask#run 未命中（微信 ${wechatVersion()}）")
                return false
            }
            if (method.parameterCount != 0 || method.returnType != java.lang.Void.TYPE) {
                AdFeatureLog.event("$TAG 广告卡帧任务 $frameTask#run 签名不匹配")
                return false
            }
            val serviceType = KavaReflector.loadClass(serviceBase, loader)
            val serviceField = KavaReflector.declaredFields(method.declaringClass).singleOrNull {
                !KavaReflector.isStatic(it) && it.type == serviceType
            }
            val adServiceType = KavaReflector.loadClass(service, loader)
            if (serviceField == null || adServiceType == null) {
                // 拿不到服务字段就无法区分广告与正常品牌卡，宁可放行也不误杀。
                AdFeatureLog.boot("$TAG 广告卡帧任务字段未命中（微信 ${wechatVersion()}），本门放行")
                return false
            }
            val frameLogged = AtomicBoolean(false)
            return runCatching {
                HookRegistry.get().intercept(method, "subscribe_ads.frame_task") { chain ->
                    if (!enabled()) return@intercept chain.proceed()
                    val owner = KavaReflector.readField(serviceField, chain.thisObject)
                        ?: return@intercept chain.proceed()
                    if (!adServiceType.isInstance(owner)) return@intercept chain.proceed()
                    dropped.incrementAndGet()
                    if (frameLogged.compareAndSet(false, true)) {
                        AdFeatureLog.boot(
                            "$TAG 丢弃广告卡帧任务 $frameTask#run（服务 $service）"
                        )
                    }
                    null
                }
                true
            }.onFailure {
                AdFeatureLog.e("$TAG hook $frameTask#run 失败: ${it.message}", it)
            }.getOrDefault(false)
        }

        private fun Targets.hookAdCardServiceGate(loader: ClassLoader, enabled: () -> Boolean): Int {
            val adService = KavaReflector.loadClass(service, loader) ?: return 0
            val base = KavaReflector.loadClass(serviceBase, loader) ?: return 0
            if (adService.superclass != base) return 0
            var installed = 0
            // 服务启用状态和静态转发同时用于普通品牌卡，分别校验接收者和第一个参数。
            val master = exactMethod(serviceBase, loader, serviceEnabled)
            if (master != null && master.returnType == java.lang.Boolean.TYPE) {
                val ok = runCatching {
                    HookRegistry.get().intercept(master, "subscribe_ads.service_master_switch") { chain ->
                        if (!adService.isInstance(chain.thisObject) || !enabled()) return@intercept chain.proceed()
                        dropped.incrementAndGet()
                        if (switchLogged.compareAndSet(false, true)) {
                            AdFeatureLog.boot("$TAG 关闭广告卡服务 $serviceBase#$serviceEnabled")
                        }
                        false
                    }
                    true
                }.onFailure {
                    AdFeatureLog.e("$TAG 微信 ${wechatVersion()} 安装广告卡开关失败 $master", it)
                }.getOrDefault(false)
                if (ok) installed++
            }
            val toggle = exactMethod(service, loader, cardEnabled)
            if (toggle != null && toggle.returnType == java.lang.Boolean.TYPE &&
                hookFirstHit(toggle, enabled, "$service#$cardEnabled", "关闭广告卡片开关", false)
            ) installed++

            fun blockEvent(owner: String, name: String, vararg params: Class<*>) {
                val method = exactMethod(owner, loader, name, *params) ?: return
                if (method.returnType == Void.TYPE && hookFirstHit(method, enabled, "$owner#$name", "过滤广告事件")) {
                    installed++
                }
            }
            blockEvent(service, frame, java.lang.Long.TYPE, String::class.java, String::class.java)
            blockEvent(service, adInfo, Integer.TYPE, String::class.java)
            blockEvent(service, oftenRead, String::class.java, String::class.java)
            blockEvent(adInstance, sendMessage, String::class.java, String::class.java)

            val forward = KavaReflector.findDeclaredMethod(
                base, dispatch, base, Integer.TYPE, String::class.java, String::class.java
            )
            if (forward != null && forward.returnType == Void.TYPE && Modifier.isStatic(forward.modifiers)) {
                val ok = runCatching {
                    HookRegistry.get().intercept(forward, "subscribe_ads.frame_dispatch") { chain ->
                        if (!adService.isInstance(chain.getArg(0)) || !enabled()) return@intercept chain.proceed()
                        dropped.incrementAndGet()
                        null
                    }
                    true
                }.onFailure {
                    AdFeatureLog.e("$TAG 微信 ${wechatVersion()} 安装广告帧转发失败 $forward", it)
                }.getOrDefault(false)
                if (ok) installed++
            }
            return installed
        }

        private fun Targets.hookFrameSubmitGate(loader: ClassLoader, enabled: () -> Boolean): Boolean {
            val method = exactMethod(bridge, loader, "d", Integer.TYPE, String::class.java, String::class.java) ?: run {
                AdFeatureLog.event("$TAG 广告帧提交 $bridge#d 未命中（微信 ${wechatVersion()}）")
                return false
            }
            if (method.returnType != java.lang.Void.TYPE) return false
            return runCatching {
                HookRegistry.get().intercept(method, "subscribe_ads.frame_submit") { chain ->
                    if (!enabled()) return@intercept chain.proceed()
                    val type = (chain.args.getOrNull(0) as? Int) ?: return@intercept chain.proceed()
                    if (type != AD_CARD_TYPE) return@intercept chain.proceed()
                    dropped.incrementAndGet()
                    if (frameSubmitLogged.compareAndSet(false, true)) {
                        AdFeatureLog.boot("$TAG 拦下广告帧提交 cardType=$type")
                    } else {
                        AdFeatureLog.event("$TAG 拦下广告帧提交 cardType=$type")
                    }
                    null
                }
                true
            }.onFailure {
                AdFeatureLog.e("$TAG hook $bridge#d 失败: ${it.message}", it)
            }.getOrDefault(false)
        }

        /**
         * 当前调用栈中"谁在要 cardType=1"的部分，保留**全限定类名**。
         *
         * 三条实机教训：
         * 1. 只打类名末段（`substringAfterLast('.')`）不可用 —— 8.0.80 的 dex 里
         *    根本没有 `CairtBlierkaelClat` / `FerietGrai` 这种类，短名既读不懂也无法回溯。
         * 2. 按"类名 + 方法名"找锚点会失败：钩子被框架代理过一层之后，栈上那一帧的
         *    类名不是 `px.b`（实测是 `android.provider.FerietGrai`），锚点找不到就退回
         *    首帧，打出来的是调度帧，等于白打。
         * 3. 所以要**只按方法名**找锚点（`Fj` 在一条栈里只出现一次），并把实际帧类名
         *    一起打出来 —— 它和 `px.b` 不一致本身就说明"有人代理了这个方法"。
         */
        private fun callerTrace(target: Member): String = runCatching {
            val frames = Throwable().stackTrace
            val anchoredAt = frames.indexOfLast { it.methodName == target.name }
            val anchorNote = if (anchoredAt >= 0) {
                val anchor = frames[anchoredAt]
                if (anchor.className != target.declaringClass.name) {
                    "锚点帧=${anchor.className}#${anchor.methodName}（与 ${target.declaringClass.name} 不一致，疑被代理）；"
                } else ""
            } else ""
            val tail = if (anchoredAt >= 0) {
                frames.drop(anchoredAt + 1)
            } else {
                frames.drop(1).filterNot { isHookPlumbing(it) }
            }
            val text = tail.take(10).joinToString(" <- ") { "${it.className}#${it.methodName}" }
            val capped = if (text.length > 700) text.take(700) + "…" else text
            if (anchoredAt >= 0) anchorNote + capped else "（未找到锚点帧）" + capped
        }.getOrDefault("（无法获取调用栈）")

        /** Hook 调度链自身的帧；判断用全限定名，混淆与非混淆构建都适用。 */
        private fun isHookPlumbing(frame: StackTraceElement): Boolean {
            val name = frame.className
            val method = frame.methodName
            return name.startsWith("io.github.libxposed") ||
                name.startsWith("h.Hchat.hooks.core.HookRegistry") ||
                name.startsWith("h.Hchat.hooks.core.HookMonitor") ||
                name.startsWith("h.Hchat.hooks.core.MethodHook") ||
                name.contains("LSPosed") ||
                method == "beforeHookedMethod" ||
                method == "afterHookedMethod" ||
                method == "intercept" ||
                method == "proceed"
        }

        private fun hookFirstHit(
            method: Method,
            enabled: () -> Boolean,
            label: String,
            logText: String,
            result: Any? = null
        ): Boolean {
            val logged = AtomicBoolean(false)
            return runCatching {
                HookRegistry.get().intercept(method, "subscribe_ads.first_hit.$label") { chain ->
                    if (!enabled()) return@intercept chain.proceed()
                    dropped.incrementAndGet()
                    if (logged.compareAndSet(false, true)) AdFeatureLog.boot("$TAG $logText $label")
                    result
                }
                true
            }.onFailure {
                AdFeatureLog.e("$TAG hook $label 失败: ${it.message}", it)
            }.getOrDefault(false)
        }

        private fun Targets.hookEventGate(loader: ClassLoader, enabled: () -> Boolean): String? {
            val adClass = KavaReflector.loadClass(adInstance, loader)
            for (owner in listOf(eventOwner, eventBase)) {
                val method = exactMethod(owner, loader, sendEvent, String::class.java, String::class.java) ?: continue
                if (method.returnType != Void.TYPE) continue
                val ok = runCatching {
                    HookRegistry.get().intercept(method, "subscribe_ads.event_gate.$owner") { chain ->
                        val key = chain.getArg(0) as? String ?: return@intercept chain.proceed()
                        val adEvent = adClass?.isInstance(chain.thisObject) ?: (key in AD_EVENTS)
                        if (!adEvent || !enabled()) return@intercept chain.proceed()
                        dropped.incrementAndGet()
                        if (eventGateLogged.compareAndSet(false, true)) AdFeatureLog.boot("$TAG 过滤广告事件 $key")
                        null
                    }
                    true
                }.onFailure {
                    AdFeatureLog.e("$TAG 微信 ${wechatVersion()} 安装广告事件失败 $method", it)
                }.getOrDefault(false)
                if (ok) return owner
            }
            return null
        }

        /** 8.0.81 新增的推荐流广告插件。广告列表需调用原方法正常完成 JS 回调。 */
        private fun hookBrsTimeline(loader: ClassLoader, enabled: () -> Boolean): Int {
            var installed = 0
            val reply = exactMethod("ox.d", loader, "j", List::class.java)
            if (reply != null && reply.returnType == Void.TYPE) {
                runCatching {
                    HookRegistry.get().intercept(reply, "subscribe_ads.brs_card_reply") { chain ->
                        val cards = chain.getArg(0) as? List<*>
                        if (cards.isNullOrEmpty() || !enabled() || cards.any {
                                it?.javaClass?.name != "com.tencent.pigeon.brand_service.BrsAdDynamicCardInfo"
                            }) return@intercept chain.proceed()
                        dropped.incrementAndGet()
                        chain.proceed(arrayOf(emptyList<Any>()))
                    }
                    installed++
                }.onFailure { AdFeatureLog.e("$TAG 微信 8.0.81 安装推荐广告列表失败 $reply", it) }
            }
            val plugin = KavaReflector.loadClass("lx.o", loader) ?: return installed
            val event = exactMethod("yw0.e", loader, "c", String::class.java, String::class.java)
            if (event != null && plugin.superclass == event.declaringClass && event.returnType == Void.TYPE) {
                runCatching {
                    HookRegistry.get().intercept(event, "subscribe_ads.brs_event") { chain ->
                        if (chain.getArg(0) != "onBrsAdServerInfo" || !plugin.isInstance(chain.thisObject) || !enabled()) {
                            return@intercept chain.proceed()
                        }
                        dropped.incrementAndGet()
                        null
                    }
                    installed++
                }.onFailure { AdFeatureLog.e("$TAG 微信 8.0.81 安装推荐广告事件失败 $event", it) }
            }
            return installed
        }

        /**
         * 兜底：native → Java 的广告事件回调。
         *
         * 只拦 `ZIDL_AV`（onAdServerInfoEvent）与 `ZIDL_BV`（onRecFeedsAdServerInfoEvent），
         * 不碰 `ZIDL_DV`（onOftenReadAdCards，常读栏的正常业务也走这条）。
         */
        private fun hookNativeAdEvents(loader: ClassLoader, enabled: () -> Boolean): Int {
            var installed = 0
            for (className in NATIVE_EVENT_CLASSES) {
                for (name in NATIVE_AD_EVENTS) {
                    val method = exactMethod(
                        className,
                        loader,
                        name,
                        Integer.TYPE,
                        ByteArray::class.java
                    ) ?: continue
                    if (method.returnType != java.lang.Void.TYPE) continue
                    val ok = runCatching {
                        HookRegistry.get().intercept(method, "subscribe_ads.native.$className.$name") { chain ->
                            if (!enabled()) return@intercept chain.proceed()
                            dropped.incrementAndGet()
                            if (nativeGateLogged.compareAndSet(false, true)) {
                                AdFeatureLog.boot("$TAG 拦下 native 广告事件 $className#$name")
                            } else {
                                AdFeatureLog.event("$TAG 拦下 native 广告事件 $className#$name")
                            }
                            null
                        }
                        true
                    }.onFailure {
                        AdFeatureLog.e("$TAG hook $className#$name 失败: ${it.message}", it)
                    }.getOrDefault(false)
                    if (ok) installed++
                }
            }
            return installed
        }

        /** m1 的 4 个 boolean 广告方法；明文类优先，签名严格校验。 */
        private fun Targets.locateJniMethods(loader: ClassLoader): List<Method> {
            val result = ArrayList<Method>(JNI_METHODS.size)
            for (name in JNI_METHODS) {
                val params = if (name == "e") {
                    arrayOf(java.lang.Long.TYPE, String::class.java)
                } else {
                    arrayOf(String::class.java, String::class.java)
                }
                val method = exactMethod(bridge, loader, name, *params) ?: continue
                if (method.returnType != java.lang.Boolean.TYPE) continue
                result.add(method)
            }
            if (result.isEmpty()) {
                AdFeatureLog.e("$TAG 未找到广告 native 桥 $bridge（微信 ${wechatVersion()}）", null)
            }
            return result
        }

        /**
         * 事件门定位失败时的延迟重试。
         *
         * install 在 Application.onCreate 之后几百毫秒就跑，此时个别 Flutter 运行时类
         * 可能还没完成链接，Class.forName 会抛 NoClassDefFoundError。重试只在失败路径上
         * 发生，最多 3 次，成功即停；不会重复挂拉取门，也不会重复加载已命中的出口。
         */
        private fun Targets.scheduleGateRetry(
            loader: ClassLoader,
            enabled: () -> Boolean,
            generation: Long,
            attempt: Int
        ) {
            if (attempt > 3) {
                AdFeatureLog.boot("$TAG 下发事件门三次重试仍未命中，本进程仅保留 JSAPI 拉取门")
                return
            }
            val delay = when (attempt) {
                1 -> 4_000L
                2 -> 10_000L
                else -> 20_000L
            }
            runCatching {
                retryExecutor.schedule({
                    try {
                        val registry = HookRegistry.get()
                        if (!registry.isInstallationGenerationActive(generation)) return@schedule
                        registry.withInstallationGeneration(generation) {
                            registry.withOwner(ID) {
                                val gate = hookEventGate(loader, enabled)
                                val target = gate
                                    ?: if (hookNativeAdEvents(loader, enabled) > 0) "native回调" else null
                                if (target != null) {
                                    mounted = true
                                    AdFeatureLog.boot("$TAG 下发事件门延迟命中：$target（第 $attempt 次重试）")
                                } else {
                                    scheduleGateRetry(loader, enabled, generation, attempt + 1)
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        AdFeatureLog.e("$TAG 事件门重试异常: ${t.message}", t)
                    }
                }, delay, java.util.concurrent.TimeUnit.MILLISECONDS)
            }.onFailure {
                AdFeatureLog.e("$TAG 事件门重试任务提交失败: ${it.message}", it)
            }
        }

        private fun exactMethod(
            className: String,
            loader: ClassLoader,
            name: String,
            vararg params: Class<*>
        ): Method? {
            val owner = KavaReflector.loadClass(className, loader) ?: return null
            return KavaReflector.findDeclaredMethod(owner, name, *params)?.takeIf {
                !KavaReflector.isStatic(it) && !KavaReflector.isAbstract(it)
            }
        }

        /**
         * 微信版本名，永不返回 null。
         *
         * 优先走公共 API；但挂载发生在 `ModuleEntry.onCreate` 之后几百毫秒，
         * 那时 `WechatApiFeature` 可能还没把 `WeChatApis.versionApi` 注入进去，
         * `WeChatApis.version()` 返回 null，日志就成了"微信 未知"。
         * 所以退一步用 `WeChatVersionApi.build(...)` 这个纯静态入口自己查一次：
         * 内部有 3 秒缓存，代价只有一次 getPackageInfo。
         */
        private fun wechatVersion(): String {
            runCatching {
                h.Hchat.hooks.api.core.WeChatApis.version()?.current()?.versionName
            }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
            return runCatching {
                val ctx = hostContext ?: return@runCatching "未知"
                h.Hchat.hooks.api.runtime.WeChatVersionApi.build(ctx, hostClassLoader)
                    .versionName.ifBlank { "未知" }
            }.getOrDefault("未知")
        }
    }
}
