package h.Hchat.hooks.items.quickrestart

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.widget.Toast
import h.Hchat.dexkit.DexMethodCache
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.preferences.HchatStorage
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.lang.reflect.Field
import java.lang.reflect.Method

class QuickRestartFeature : BaseFeature() {
    override fun featureId(): String = ID

    override fun name(): String = "快捷重启"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(QuickRestartSettingsProvider())
    }

    override fun onFeatureInstall(context: FeatureContext) {
        if (!QuickRestartRuntime.isEnabled(context.hostContext())) return
        DexInstallScheduler.schedule(ID, name()) {
            QuickRestartRuntime.resolve(context)
        }
    }

    override fun onFeatureDestroy(context: FeatureContext) {
        QuickRestartRuntime.clear()
    }

    companion object {
        // Keep existing feature and preference identifiers for upgrades.
        const val ID = "quick_terminate"
    }
}

object QuickRestartRuntime {
    private const val TAG = "[Hchat:QuickRestart]"
    private const val HELPER_ACTIVITY = "com.tencent.mm.process.KillProcessHelperActivity"
    private const val CACHE_PREFS = "Hchat_quick_restart_dex_cache"
    private const val CACHE_ENTRY = "native_restart.v1"

    private data class RestartEntry(val method: Method, val companion: Field)

    @Volatile private var restartEntry: RestartEntry? = null

    @JvmStatic
    fun isEnabled(context: Context?): Boolean {
        if (context == null) return false
        return HchatStorage.preferences(context, QuickRestartSettings.PREFS_NAME)
            .getBoolean(QuickRestartSettings.KEY_ENABLE, QuickRestartSettings.DEFAULT_ENABLE)
    }

    internal fun resolve(context: FeatureContext): Boolean {
        val host = context.hostContext()
        val loader = context.hostClassLoader()
        val key = DexMethodCache.runtimeKey(host, loader)
        val prefs = DexMethodCache.prefs(host, CACHE_PREFS)
        val helper = KavaReflector.loadClass(HELPER_ACTIVITY, loader) ?: return false
        val cached = DexMethodCache.load(prefs, key, loader, CACHE_ENTRY)
        val cachedEntry = cached?.let { entryFor(helper, it) }
        if (cachedEntry != null) {
            restartEntry = cachedEntry
            return true
        }
        restartEntry = null
        DexMethodCache.clear(prefs, key, CACHE_ENTRY)
        val match = context.dexKitBridge().findMethod(FindMethod().apply {
            matcher(MethodMatcher().apply {
                usingEqStrings("MicroMsg.KillProcessHelperActivity", "killAllProcessAndRestartLauncher")
                paramTypes("android.content.Context", "boolean")
                returnType("void")
            })
        }).singleOrNull() ?: return false
        val entry = entryFor(helper, match.getMethodInstance(loader)) ?: return false
        DexMethodCache.save(prefs, key, CACHE_ENTRY, entry.method)
        restartEntry = entry
        return true
    }

    internal fun clear() {
        restartEntry = null
    }

    private fun entryFor(helper: Class<*>, method: Method): RestartEntry? {
        if (KavaReflector.isStatic(method) || method.returnType != Void.TYPE ||
            !method.parameterTypes.contentEquals(arrayOf(Context::class.java, Boolean::class.javaPrimitiveType))
        ) return null
        val companion = KavaReflector.declaredFields(helper).singleOrNull {
            KavaReflector.isStatic(it) && it.type == method.declaringClass
        } ?: return null
        return RestartEntry(method, companion)
    }

    @JvmStatic
    fun restart(context: Context) {
        if (!isEnabled(context)) return
        val entry = restartEntry
        val version = WeChatApis.version()?.versionName().orEmpty()
        if (entry == null) {
            HLog.e("$TAG 微信 $version 原生重启入口未就绪")
            Toast.makeText(context, "微信重启入口未就绪，请稍后重试", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            var activityContext: Context? = context
            while (activityContext is ContextWrapper && activityContext !is Activity) {
                activityContext = activityContext.baseContext
            }
            val activity = (activityContext as? Activity) ?: WeChatApis.currentActivity()?.currentActivity()
            check(activity != null && !activity.isFinishing && !activity.isDestroyed) {
                "找不到微信前台页面"
            }

            val receiver = checkNotNull(KavaReflector.readField(entry.companion, receiver = null))
            // The second parameter controls WeChat's restart prompt.
            KavaReflector.invokeOrThrow(entry.method, receiver, activity, false)
        } catch (e: Exception) {
            HLog.e("$TAG 微信 $version 调用原生重启失败：${entry.method.toGenericString()}", e)
            Toast.makeText(context, "快捷重启失败，请查看日志", Toast.LENGTH_SHORT).show()
        }
    }
}
