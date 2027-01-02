package h.Hchat.hooks.items.autooriginal

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.hooks.core.LiveHookFeature
import h.Hchat.preferences.HchatStorage
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector
import java.lang.reflect.Method
import java.lang.reflect.Modifier

class AutoOriginalImageFeature : LiveHookFeature(
    AutoOriginalImageSettings.PREFS_NAME,
    AutoOriginalImageSettings.KEY_ENABLE
) {
    override fun featureId(): String = ID

    override fun name(): String = "自动勾选原图"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(AutoOriginalImageSettingsProvider())
    }

    override fun enabled(context: FeatureContext): Boolean = isEnabled(context.hostContext())

    override fun installHooks(context: FeatureContext): Boolean =
        install(context.hostContext(), context.hostClassLoader())

    companion object {
        const val ID = "auto_original_image"

        @JvmStatic
        fun isEnabled(context: Context?): Boolean {
            if (context == null) return false
            return HchatStorage.preferences(context, AutoOriginalImageSettings.PREFS_NAME)
                .getBoolean(AutoOriginalImageSettings.KEY_ENABLE, AutoOriginalImageSettings.DEFAULT_ENABLE)
        }

        @JvmStatic
        fun install(context: Context?, classLoader: ClassLoader?): Boolean {
            if (context == null || classLoader == null) return false
            return AutoOriginalImageRuntime(context, classLoader).install()
        }
    }
}

private class AutoOriginalImageRuntime(
    private val context: Context,
    private val classLoader: ClassLoader
) {
    fun install(): Boolean {
        var installed = 0
        TARGET_CLASSES.forEach { className ->
            val clazz = KavaReflector.loadClass(className, classLoader) ?: return@forEach
            val method = KavaReflector.findDeclaredMethod(clazz, "onCreate", Bundle::class.java)
                ?: return@forEach
            if (hookMethod(method)) installed++
        }
        if (hookChatPicker()) installed++
        if (installed == 0) {
            HLog.e("$TAG 未找到聊天选图入口，微信 ${WeChatApis.version()?.versionName()}")
        }
        return installed > 0
    }

    private fun hookChatPicker(): Boolean {
        val arguments = KavaReflector.loadClass(CHAT_PICKER_ARGUMENTS, classLoader) ?: return false
        val constructor = KavaReflector.findConstructor(
            arguments, String::class.java, String::class.java,
            java.lang.Boolean.TYPE, java.lang.Long.TYPE, java.lang.Boolean.TYPE, java.lang.Boolean.TYPE,
            String::class.java, String::class.java, java.lang.Long.TYPE
        ) ?: run {
            HLog.e("$TAG 微信 ${WeChatApis.version()?.versionName()} 未找到 $CHAT_PICKER_ARGUMENTS(String,String,Z,J,Z,Z,String,String,J)")
            return false
        }
        return runCatching {
            HookRegistry.get().intercept(constructor, "auto_original_image.chat_picker") { chain ->
                val toUser = chain.getArg(1) as? String
                // 新相册在启动前复制原图初值，@app 对应旧相册的来源 12。
                if (toUser.isNullOrBlank() || toUser.endsWith("@app") || !AutoOriginalImageFeature.isEnabled(context)) {
                    return@intercept chain.proceed()
                }
                val args = chain.args.toTypedArray()
                args[5] = true // initialSendOriginal
                chain.proceed(args)
            }
            true
        }.getOrElse {
            HLog.e("$TAG 微信 ${WeChatApis.version()?.versionName()} 安装新版聊天选图 Hook 失败 $constructor", it)
            false
        }
    }

    private fun hookMethod(method: Method): Boolean {
        if (Modifier.isAbstract(method.modifiers) || method.declaringClass.isInterface) {
            return false
        }
        return runCatching {
            HookRegistry.get().intercept(method, "auto_original_image.on_create") { chain ->
                runCatching {
                    if (AutoOriginalImageFeature.isEnabled(context)) {
                        val activity = chain.thisObject as? Activity
                        val intent = activity?.intent
                        if (intent != null && isChatImageSend(intent)) {
                            intent.putExtra("key_send_raw_image", true)
                            intent.putExtra("send_raw_img", true)
                        }
                    }
                }.onFailure { HLog.e("自动发送原图前置回调失败", it) }
                chain.proceed()
            }
            true
        }.getOrElse {
            HLog.e("$TAG 安装图片发送页面 Hook 失败: ${method.toGenericString()}", it)
            false
        }
    }

    private fun isChatImageSend(intent: Intent): Boolean {
        return intent.getIntExtra("query_source_type", 3) == CHAT_SOURCE_TYPE &&
            !intent.getStringExtra("GalleryUI_ToUser").isNullOrBlank()
    }

    companion object {
        private const val TAG = "[Hchat:AutoOriginalImage]"
        private const val CHAT_SOURCE_TYPE = 3
        private const val CHAT_PICKER_ARGUMENTS =
            "com.tencent.mm.plugin.picker.scene.chatting.ChattingLocalMediaPickerFeatureArguments"
        private val TARGET_CLASSES = listOf(
            "com.tencent.mm.plugin.gallery.ui.AlbumPreviewUI",
            "com.tencent.mm.plugin.gallery.ui.ImagePreviewUI"
        )
    }
}
