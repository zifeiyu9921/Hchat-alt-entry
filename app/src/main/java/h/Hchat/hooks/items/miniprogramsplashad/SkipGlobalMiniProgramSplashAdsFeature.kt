package h.Hchat.hooks.items.miniprogramsplashad

import android.content.Context
import h.Hchat.dexkit.DexCacheIdentity
import h.Hchat.dexkit.DexMethodCache
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.hooks.core.LiveHookFeature
import h.Hchat.preferences.HchatStorage
import h.Hchat.utils.HLog
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.MethodMatcher
import org.luckypray.dexkit.wrap.DexMethod
import java.io.File
import java.lang.reflect.Method

class SkipGlobalMiniProgramSplashAdsFeature : LiveHookFeature(
    SkipGlobalMiniProgramSplashAdsSettings.PREFS_NAME,
    SkipGlobalMiniProgramSplashAdsSettings.KEY_ENABLE
) {
    private var runtime: SkipGlobalMiniProgramSplashAdsRuntime? = null

    override fun featureId(): String = ID

    override fun name(): String = "跳过全局小程序开屏广告"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(SkipGlobalMiniProgramSplashAdsSettingsProvider())
        syncFromPreferences(context.hostContext())
    }

    override fun enabled(context: FeatureContext): Boolean = isEnabled(context.hostContext())

    override fun installHooks(context: FeatureContext): Boolean {
        syncCrossProcessState(context.hostContext(), true)
        runtime = SkipGlobalMiniProgramSplashAdsRuntime(context, ::logFeatureError)
        if (!installMainProcessCached(context.hostContext(), context.hostClassLoader())) {
            DexInstallScheduler.schedule(
                ID,
                name(),
                stage = DexInstallScheduler.Stage.BRIDGE,
                priority = -100
            ) {
                if (!isEnabled(context.hostContext())) return@schedule true
                runtime?.install() == true
            }
        }
        return true
    }

    override fun onHooksDisabled(context: FeatureContext) {
        syncCrossProcessState(context.hostContext(), false)
        DexInstallScheduler.cancel(ID)
        runtime = null
    }

    private fun logFeatureError(message: String, throwable: Throwable?) {
        logError(message, throwable)
    }

    companion object {
        const val ID = "skip_global_mini_program_splash_ads"
        private const val TAG = "[Hchat:MiniProgramSplashAds]"
        internal const val CACHE_PREFS_NAME =
            "Hchat_skip_global_mini_program_splash_ads_method_cache"
        internal const val CACHE_SPLASH_AD_CHECK_METHOD = "splash_ad_check_method"
        private const val STATE_FILE_NAME = "skip_global_mini_program_splash_ads.state"
        private const val CROSS_PROCESS_CACHE_FILE = "skip_global_mini_program_splash_ads.cache"
        private val fileWriteLock = Any()

        @JvmStatic
        fun isEnabled(context: Context?): Boolean {
            if (context == null) return false
            return HchatStorage.preferences(
                context,
                SkipGlobalMiniProgramSplashAdsSettings.PREFS_NAME
            ).getBoolean(
                SkipGlobalMiniProgramSplashAdsSettings.KEY_ENABLE,
                SkipGlobalMiniProgramSplashAdsSettings.DEFAULT_ENABLE
            )
        }

        @JvmStatic
        fun isEnabledChildProcess(context: Context?): Boolean {
            if (context == null) return false
            val state = readTextFile(context, STATE_FILE_NAME)?.trim()
            if (state == "1") return true
            if (state == "0") return false
            return isEnabled(context)
        }

        @JvmStatic
        fun syncFromPreferences(context: Context?) {
            if (context == null) return
            syncCrossProcessState(context, isEnabled(context))
        }

        @JvmStatic
        fun syncCrossProcessState(context: Context?, enabled: Boolean) {
            if (context == null) return
            writeAtomicText(context, STATE_FILE_NAME, if (enabled) "1" else "0", "跨进程开关状态")
        }

        @JvmStatic
        fun scheduleAppBrandProcessHook(context: Context?, classLoader: ClassLoader?) {
            if (context == null || classLoader == null) return
            val schedulerKey = appBrandSchedulerKey(classLoader)
            DexInstallScheduler.schedule(
                schedulerKey,
                "小程序开屏广告子进程 Hook",
                stage = DexInstallScheduler.Stage.EARLY,
                priority = -100
            ) {
                if (!isEnabledChildProcess(context)) return@schedule true
                installChildProcessHook(context, classLoader)
            }
        }

        @JvmStatic
        fun installChildProcessHook(context: Context?, classLoader: ClassLoader?): Boolean {
            return installCachedInternal(context, classLoader, crossProcess = true)
        }

        @JvmStatic
        fun installCached(context: Context?, classLoader: ClassLoader?): Boolean {
            return installCachedInternal(context, classLoader, crossProcess = true)
        }

        private fun installMainProcessCached(context: Context, classLoader: ClassLoader): Boolean {
            return installCachedInternal(context, classLoader, crossProcess = false)
        }

        private fun installCachedInternal(
            context: Context?,
            classLoader: ClassLoader?,
            crossProcess: Boolean
        ): Boolean {
            if (context == null || classLoader == null) return false
            synchronized(this) {
                val runtimeKey = DexMethodCache.runtimeKey(context, classLoader)
                val method = if (crossProcess) {
                    loadMirrorCrossProcess(context, runtimeKey, classLoader)
                        ?.takeIf(::isSplashAdCheckMethod)
                        ?: DexMethodCache.loadCrossProcess(
                            DexMethodCache.prefs(context, CACHE_PREFS_NAME),
                            runtimeKey,
                            classLoader,
                            CACHE_SPLASH_AD_CHECK_METHOD
                        )?.takeIf(::isSplashAdCheckMethod)
                } else {
                    DexMethodCache.load(
                        DexMethodCache.prefs(context, CACHE_PREFS_NAME),
                        runtimeKey,
                        classLoader,
                        CACHE_SPLASH_AD_CHECK_METHOD
                    )?.takeIf(::isSplashAdCheckMethod)?.also { cached ->
                        saveMirrorCrossProcess(context, runtimeKey, cached)
                    }
                } ?: return false
                return runCatching {
                    HookRegistry.get().withOwner(ID) {
                        hookSplashAdCheckMethod(method, context, crossProcess)
                    }
                    if (crossProcess) {
                        DexInstallScheduler.markInstalled(appBrandSchedulerKey(classLoader))
                    }
                    true
                }.getOrElse {
                    HLog.e("$TAG 开屏广告缓存 Hook 安装失败: ${it.message}", it)
                    false
                }
            }
        }

        private fun appBrandSchedulerKey(classLoader: ClassLoader): String {
            val loaderKey = "${classLoader.javaClass.name}@${System.identityHashCode(classLoader)}"
            return "$ID:appbrand:$loaderKey"
        }

        internal fun saveMirrorCrossProcess(context: Context, runtimeKey: String, method: Method) {
            if (runtimeKey.isBlank()) return
            val content = "$runtimeKey\n${method.toDexDescriptor()}"
            writeAtomicText(context, CROSS_PROCESS_CACHE_FILE, content, "跨进程方法缓存")
        }

        internal fun clearMirrorCrossProcess(context: Context) {
            synchronized(fileWriteLock) {
                try {
                    File(HchatStorage.storageDir(context), CROSS_PROCESS_CACHE_FILE).delete()
                } catch (_: Throwable) {
                }
            }
        }

        private fun loadMirrorCrossProcess(
            context: Context,
            runtimeKey: String,
            classLoader: ClassLoader
        ): Method? {
            if (runtimeKey.isBlank()) return null
            val content = readTextFile(context, CROSS_PROCESS_CACHE_FILE) ?: return null
            val lines = content.split('\n')
            if (lines.size < 2) return null
            val cachedKey = lines[0].trim()
            val descriptor = lines[1].trim()
            if (descriptor.isBlank() || !DexCacheIdentity.sameRuntime(cachedKey, runtimeKey)) return null
            return runCatching { DexMethod(descriptor).getMethodInstance(classLoader) }.getOrNull()
        }

        private fun writeAtomicText(context: Context, fileName: String, content: String, label: String) {
            synchronized(fileWriteLock) {
                runCatching {
                    val dir = HchatStorage.storageDir(context)
                    val target = File(dir, fileName)
                    val temp = File(dir, "$fileName.tmp")
                    temp.writeText(content)
                    if (!temp.renameTo(target)) {
                        target.writeText(content)
                        temp.delete()
                    }
                }.onFailure {
                    HLog.e("$TAG 写入小程序开屏广告${label}失败: ${it.message}", it)
                }
            }
        }

        private fun readTextFile(context: Context, fileName: String): String? {
            return runCatching {
                val file = File(HchatStorage.storageDir(context), fileName)
                if (file.isFile) file.readText() else null
            }.getOrNull()
        }

        private fun Method.toDexDescriptor(): String {
            return buildString {
                append('L')
                append(declaringClass.name.replace('.', '/'))
                append(";->")
                append(name)
                append('(')
                parameterTypes.forEach { append(it.toDexType()) }
                append(')')
                append(returnType.toDexType())
            }
        }

        private fun Class<*>.toDexType(): String {
            if (isPrimitive) {
                return when (this) {
                    java.lang.Void.TYPE -> "V"
                    java.lang.Boolean.TYPE -> "Z"
                    java.lang.Byte.TYPE -> "B"
                    java.lang.Character.TYPE -> "C"
                    java.lang.Short.TYPE -> "S"
                    java.lang.Integer.TYPE -> "I"
                    java.lang.Long.TYPE -> "J"
                    java.lang.Float.TYPE -> "F"
                    java.lang.Double.TYPE -> "D"
                    else -> "V"
                }
            }
            if (isArray) return name.replace('.', '/')
            return "L${name.replace('.', '/')};"
        }
    }
}

private class SkipGlobalMiniProgramSplashAdsRuntime(
    private val context: FeatureContext,
    private val logger: (String, Throwable?) -> Unit
) {
    private val cachePrefs = DexMethodCache.prefs(
        context.hostContext(),
        SkipGlobalMiniProgramSplashAdsFeature.CACHE_PREFS_NAME
    )
    @Volatile private var installed = false

    @Synchronized
    fun install(): Boolean {
        if (installed) return true
        return runCatching {
            val method = locateSplashAdCheckMethod() ?: return false
            hookSplashAdCheckMethod(method, context.hostContext(), crossProcess = false)
            installed = true
            true
        }.getOrElse {
            logger("小程序开屏广告 Hook 安装失败", it)
            false
        }
    }

    private fun locateSplashAdCheckMethod(): Method? {
        val hostContext = context.hostContext()
        val runtimeKey = DexMethodCache.runtimeKey(
            hostContext,
            context.hostClassLoader()
        )
        DexMethodCache.load(
            cachePrefs,
            runtimeKey,
            context.hostClassLoader(),
            SkipGlobalMiniProgramSplashAdsFeature.CACHE_SPLASH_AD_CHECK_METHOD
        )?.takeIf(::isSplashAdCheckMethod)?.let { cached ->
            SkipGlobalMiniProgramSplashAdsFeature.saveMirrorCrossProcess(hostContext, runtimeKey, cached)
            return cached
        }

        val candidates = runCatching {
            context.dexKitBridge().findMethod(
                FindMethod().apply {
                    matcher(
                        MethodMatcher().apply {
                            usingEqStrings(SPLASH_AD_LOG_TAG, SPLASH_AD_RESULT_LOG)
                        }
                    )
                }
            ).mapNotNull { data ->
                if (data.isConstructor) return@mapNotNull null
                runCatching { data.getMethodInstance(context.hostClassLoader()) }.getOrNull()
            }.filter(::isSplashAdCheckMethod)
                .distinctBy { it.toGenericString() }
        }.getOrElse {
            logger("定位小程序开屏广告资格方法失败", it)
            emptyList()
        }
        val method = candidates.singleOrNull()
        if (method != null) {
            DexMethodCache.save(
                cachePrefs,
                runtimeKey,
                SkipGlobalMiniProgramSplashAdsFeature.CACHE_SPLASH_AD_CHECK_METHOD,
                method
            )
            SkipGlobalMiniProgramSplashAdsFeature.saveMirrorCrossProcess(hostContext, runtimeKey, method)
        } else {
            DexMethodCache.clear(
                cachePrefs,
                runtimeKey,
                SkipGlobalMiniProgramSplashAdsFeature.CACHE_SPLASH_AD_CHECK_METHOD
            )
            SkipGlobalMiniProgramSplashAdsFeature.clearMirrorCrossProcess(hostContext)
            if (candidates.size > 1) {
                logger("小程序开屏广告资格方法候选不唯一: ${candidates.joinToString { it.toGenericString() }}", null)
            }
        }
        return method
    }

    companion object {
        private const val SPLASH_AD_LOG_TAG = "MicroMsg.AppBrandAdUtils[AppBrandSplashAd]"
        private const val SPLASH_AD_RESULT_LOG = "isAdContact, appId:%s, canShowAd:%s"
    }
}

private fun isSplashAdCheckMethod(method: Method): Boolean {
    return method.returnType == java.lang.Boolean.TYPE &&
        method.parameterCount == 1 &&
        method.parameterTypes[0].name.startsWith("com.tencent.mm.plugin.appbrand.")
}

private fun hookSplashAdCheckMethod(method: Method, context: Context, crossProcess: Boolean) {
    HookRegistry.get().intercept(method, SkipGlobalMiniProgramSplashAdsFeature.ID) { chain ->
        val enabled = if (crossProcess) {
            SkipGlobalMiniProgramSplashAdsFeature.isEnabledChildProcess(context)
        } else {
            SkipGlobalMiniProgramSplashAdsFeature.isEnabled(context)
        }
        if (enabled) false else chain.proceed()
    }
}
