package h.Hchat.hooks.items.autoreply

import android.app.Activity
import h.Hchat.dexkit.DexMethodCache
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.utils.HLog
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** 监听微信原生好友申请页完成通过的路径。 */
internal object FriendAcceptanceHook {
    private const val ID = "auto_reply.native_friend_acceptance"
    private const val TAG = "[Hchat:AutoReply]"
    private const val CACHE_METHODS = "friend_acceptance_methods"
    private const val PAGE_CLASS = "com.tencent.mm.plugin.profile.ui.SayHiWithSnsPermissionUI"
    private val permissionPages = setOf(PAGE_CLASS, "${PAGE_CLASS}2", "${PAGE_CLASS}3")

    fun isTransitionPage(className: String): Boolean = className in permissionPages ||
        className == "com.tencent.mm.plugin.subapp.ui.friend.FMessageTransferUI"

    fun schedule(context: FeatureContext) {
        DexInstallScheduler.schedule(ID, "手动通过好友申请") { install(context) }
    }

    fun cancelInstallation() {
        DexInstallScheduler.cancel(ID)
    }

    private fun install(context: FeatureContext): Boolean {
        val loader = context.hostClassLoader()
        val hostContext = context.hostContext()
        val key = DexMethodCache.runtimeKey(hostContext, loader)
        if (key.isBlank()) return false
        val cache = DexMethodCache.prefs(hostContext, "Hchat_auto_reply_dex")
        val methods = DexMethodCache.loadList(cache, key, loader, CACHE_METHODS)
            .filter(::isAcceptanceMethod)
            .ifEmpty {
                context.dexKitBridge().findMethod(
                    FindMethod().matcher(MethodMatcher().usingEqStrings("canAddContact fail, insert fail"))
                ).mapNotNull { runCatching { it.getMethodInstance(loader) }.getOrNull() }
                    .filter(::isAcceptanceMethod)
                    .distinct()
                    .also { DexMethodCache.saveList(cache, key, CACHE_METHODS, it) }
            }
        if (methods.isEmpty()) return false
        methods.forEach { method ->
            HookRegistry.get().intercept(method, ID) { chain ->
                val acceptance = runCatching {
                    pendingAcceptance(chain.thisObject as? Activity, chain.getArg(0) as? List<*>)
                }.onFailure { HLog.e("$TAG 读取微信好友通过参数失败", it) }.getOrNull()
                val result = chain.proceed()
                if (acceptance != null) {
                    runCatching {
                        AutoReplyRuntime.handleManualFriendAccepted(hostContext, acceptance.wxid, acceptance.ticket)
                    }.onFailure { HLog.e("$TAG 处理微信好友通过回调失败", it) }
                }
                result
            }
        }
        return true
    }

    private fun isAcceptanceMethod(method: Method): Boolean {
        return method.declaringClass.name in permissionPages &&
            !Modifier.isStatic(method.modifiers) && !Modifier.isAbstract(method.modifiers) &&
            method.returnType == Void.TYPE && method.parameterTypes.contentEquals(arrayOf(List::class.java))
    }

    private fun pendingAcceptance(activity: Activity?, usernames: List<*>?): Acceptance? {
        val intent = activity?.intent ?: return null
        if (intent.getBooleanExtra("sayhi_with_sns_perm_send_verify", true) ||
            !intent.getBooleanExtra("sayhi_with_sns_perm_add_remark", false)
        ) return null
        val wxid = intent.getStringExtra("Contact_User")?.takeIf { it.isNotBlank() } ?: return null
        val ticket = intent.getStringExtra("Verify_ticket")?.takeIf { it.isNotBlank() } ?: return null
        if (usernames?.contains(wxid) != true) return null
        return Acceptance(wxid, ticket)
    }

    private data class Acceptance(val wxid: String, val ticket: String)
}
