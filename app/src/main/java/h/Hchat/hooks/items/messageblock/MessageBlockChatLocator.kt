package h.Hchat.hooks.items.messageblock

import android.database.Cursor
import h.Hchat.dexkit.DexMethodCache
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.utils.KavaReflector
import org.luckypray.dexkit.query.BatchFindMethodUsingStrings
import org.luckypray.dexkit.query.enums.StringMatchType
import java.lang.reflect.Method

internal object MessageBlockChatLocator {
    private const val CACHE = "Hchat_message_block_chat_methods"
    private const val METHODS = "methods_v1"
    private const val GROUPS = "groups_v1"

    private val anchors = mapOf(
        "result" to "LoadedResult{sourceArgs=",
        "finish" to "sourceFinish action:",
        "older" to "getMsgListBefore",
        "newer" to "getMsgListAfter",
        "mass" to "beforeNew fillItem size:",
        "refresh" to "[handleMsgChange] isLockNotify:",
        "fts" to "FTS5MetaMessage",
        "normal" to "MicroMsg.ChattingLoader.ChattingNormalDataSource",
        "biz" to "MicroMsg.ChattingLoader.ChattingBizDataSource",
        "legacy" to "MicroMsg.ChattingLoader.ChattingGetDataSource",
        "search" to "MicroMsg.ChattingLoader.ChattingSearchDataSource",
        "service" to "MicroMsg.ChattingLoader.ChattingServiceNotifyDataSource",
        "single" to "MicroMsg.ChattingLoader.ChattingSingleNotifyMsgDataSource"
    )

    fun locate(context: FeatureContext): Map<String, List<Method>> {
        val loader = context.hostClassLoader()
        val prefs = DexMethodCache.prefs(context.hostContext(), CACHE)
        val runtime = DexMethodCache.runtimeKey(context.hostContext(), loader)
        val cached = DexMethodCache.loadList(prefs, runtime, loader, METHODS)
        val labels = prefs.getString(GROUPS, null)?.split(',').orEmpty()
        if (cached.isNotEmpty() && cached.size == labels.size) {
            val byGroup = labels.zip(cached).groupBy({ it.first }, { it.second })
            if (complete(byGroup)) return byGroup
        }
        val matches = context.dexKitBridge().batchFindMethodUsingStrings(
            BatchFindMethodUsingStrings().apply {
                groups(anchors.mapValues { listOf(it.value) }, StringMatchType.Contains)
            }
        )
        fun methods(key: String): List<Method> = matches[key].orEmpty().mapNotNull {
            if (it.isConstructor) return@mapNotNull null
            runCatching { it.getMethodInstance(loader) }.getOrNull()
        }.filterNot { KavaReflector.isAbstract(it) || KavaReflector.isStatic(it) }.distinct()

        val targets = linkedMapOf<String, List<Method>>()
        targets["refresh"] = methods("refresh").filter {
            it.declaringClass.name.startsWith("com.tencent.mm.ui.chatting.adapter.") &&
                it.parameterCount == 0 && it.returnType == Void.TYPE
        }
        targets["fts"] = methods("fts").map { it.declaringClass }.distinct()
            .filter { it.name.substringBeforeLast('.') == "com.tencent.mm.plugin.fts" }
            .flatMap { KavaReflector.declaredMethods(it) }.filter {
                it.parameterTypes.contentEquals(arrayOf(String::class.java, Array<String>::class.java)) &&
                    it.returnType == Cursor::class.java && !KavaReflector.isAbstract(it) && !KavaReflector.isStatic(it)
            }
        // 49 先在数据源里填充列表，58 起统一在 sourceFinish 回调内预处理列表。
        val legacy = methods("legacy")
        if (legacy.isNotEmpty()) {
            targets["fill"] = listOf("normal", "biz", "legacy", "search", "service", "single")
                .flatMap { methods(it) }.filter {
                    it.parameterTypes.contentEquals(arrayOf(List::class.java)) && it.returnType == Void.TYPE
                }.distinct()
        } else {
            targets["result"] = methods("result").filter { it.name == "toString" && it.parameterCount == 0 }
            targets["finish"] = methods("finish").filter { it.returnType == Void.TYPE && it.parameterCount == 0 }
            for (group in listOf("older", "newer", "mass")) {
                targets[group] = methods(group).filter {
                    val types = it.parameterTypes
                    it.returnType == List::class.java && types.size == (if (group == "mass") 5 else 4) &&
                        types[0] == String::class.java && types[1] == Integer.TYPE &&
                        types[2] == java.lang.Long.TYPE && types[3] == java.lang.Long.TYPE
                }
            }
        }
        val normal = methods("normal").flatMap { marker ->
            // 新版日志位于 fillItem 的 lambda 中，真正取游标的是它持有的数据源对象。
            val owner = if (marker.name == "invoke") {
                KavaReflector.declaredFields(marker.declaringClass).firstOrNull {
                    KavaReflector.findConstructor(it.type, String::class.java, Integer.TYPE, Integer.TYPE, java.lang.Long.TYPE) != null
                }?.type
            } else marker.declaringClass
            KavaReflector.declaredMethods(owner).filter {
                it.parameterCount == 1 && it.parameterTypes[0].isInterface && it.parameterTypes[0] != List::class.java &&
                    !KavaReflector.isAbstract(it) && !KavaReflector.isStatic(it)
            }
        }
        targets["scope"] = (normal + legacy + methods("biz")).filter {
            it.returnType == Void.TYPE && it.parameterCount == 1 && it.parameterTypes[0].isInterface &&
                it.parameterTypes[0] != List::class.java
        }.distinct()
        if (complete(targets)) {
            DexMethodCache.saveList(prefs, runtime, METHODS, targets.values.flatten())
            val order = targets.flatMap { (key, values) -> values.map { key } }
            prefs.edit().putString(GROUPS, order.joinToString(",")).apply()
        }
        return targets
    }

    fun complete(targets: Map<String, List<Method>>): Boolean {
        if (targets["refresh"].isNullOrEmpty() || targets["fts"].isNullOrEmpty() || targets["scope"].isNullOrEmpty()) return false
        if (targets["result"].isNullOrEmpty()) return targets["fill"].orEmpty().size >= 4
        return targets["result"]?.size == 1 && !targets["finish"].isNullOrEmpty() &&
            !targets["older"].isNullOrEmpty() && !targets["newer"].isNullOrEmpty()
    }
}
