package h.Hchat.hooks.items.shortvideo

import h.Hchat.hooks.core.MethodHook
import android.os.Looper
import h.Hchat.dexkit.DexMethodCache
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.api.media.WeChatInternalServices
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal class FinderFeedDetailResolver private constructor(
    val runtimeKey: String,
    private val requestDetail: (Long, String, Int) -> Any?
) {
    private val cache = ConcurrentHashMap<String, CachedFeed>()

    fun resolve(objectId: String, objectNonceId: String, commentScene: Int): Any? {
        if (objectId.isBlank() || objectNonceId.isBlank()) return null
        if (Looper.myLooper() == Looper.getMainLooper()) {
            HLog.e("$TAG 不能在主线程等待视频号详情: objectId=$objectId")
            return null
        }
        val cacheKey = "$objectId|$objectNonceId"
        cache[cacheKey]?.takeIf { System.currentTimeMillis() - it.savedAt < CACHE_TTL_MS }?.let {
            return it.finderObject
        }
        cache.remove(cacheKey)

        val feedId = parseObjectId(objectId) ?: run {
            HLog.e("$TAG 视频号 objectId 无效: $objectId")
            return null
        }
        val scene = commentScene.takeIf { it > 0 } ?: DEFAULT_COMMENT_SCENE
        return requestDetail(feedId, objectNonceId, scene)?.also {
            val now = System.currentTimeMillis()
            if (cache.size >= 64) {
                cache.entries.removeIf { entry -> now - entry.value.savedAt >= CACHE_TTL_MS }
                if (cache.size >= 64) cache.clear()
            }
            cache[cacheKey] = CachedFeed(it, now)
        }
    }

    private fun parseObjectId(value: String): Long? {
        return runCatching {
            if (value.startsWith('-')) value.toLong() else java.lang.Long.parseUnsignedLong(value)
        }.getOrNull()
    }

    private data class CachedFeed(val finderObject: Any, val savedAt: Long)

    companion object {
        private const val TAG = "[Hchat:FinderDetail]"
        private const val PREFS_NAME = "Hchat_finder_feed_detail_cache"
        private const val CACHE_SERVICE = "request_finder_object_v1"
        private const val CACHE_CONSTRUCTOR = "request_constructor_v2"
        private const val CACHE_CALLBACK = "request_callback_v2"
        private const val CGI_URI = "/cgi-bin/micromsg-bin/findergetcommentdetail"
        private const val FINDER_OBJECT_CLASS = "com.tencent.mm.protocal.protobuf.FinderObject"
        private const val FEED_OBJECT_FIELD_INDEX = 2
        private const val REF_OBJECT_LIST_FIELD_INDEX = 10
        private const val DEFAULT_COMMENT_SCENE = 20
        private const val DETAIL_TIMEOUT_SECONDS = 20L
        private const val CACHE_TTL_MS = 10 * 60_000L
        private val pending = ConcurrentHashMap<Any, PendingRequest>()
        private val hookedCallbacks = Collections.newSetFromMap(ConcurrentHashMap<Method, Boolean>())

        fun locate(context: FeatureContext): FinderFeedDetailResolver? {
            val hostContext = context.hostContext()
            val classLoader = context.hostClassLoader()
            val runtimeKey = DexMethodCache.runtimeKey(hostContext, classLoader)
            val prefs = DexMethodCache.prefs(hostContext, PREFS_NAME)
            DexMethodCache.load(prefs, runtimeKey, classLoader, CACHE_SERVICE)
                ?.takeIf(::isDetailMethod)
                ?.let { return serviceResolver(context, runtimeKey, it) }
            var constructor = DexMethodCache.loadConstructor(
                prefs,
                runtimeKey,
                classLoader,
                CACHE_CONSTRUCTOR
            )?.takeIf(::isRequestConstructor)
            var callback = constructor?.let { owner ->
                DexMethodCache.load(prefs, runtimeKey, classLoader, CACHE_CALLBACK)
                    ?.takeIf { isCallbackMethod(it, owner.declaringClass) }
                    ?: locateCallbackMethod(owner.declaringClass)
            }
            if (constructor == null || callback == null) {
                DexMethodCache.clear(prefs, runtimeKey, CACHE_CONSTRUCTOR)
                DexMethodCache.clear(prefs, runtimeKey, CACHE_CALLBACK)
                constructor = locateRequestConstructor(context) ?: run {
                    // 8.0.80 起旧网络场景已移除，交给微信的视频号服务构造和调度详情请求。
                    val method = locateDetailMethod(context) ?: return null
                    DexMethodCache.save(prefs, runtimeKey, CACHE_SERVICE, method)
                    return serviceResolver(context, runtimeKey, method)
                }
                callback = locateCallbackMethod(constructor.declaringClass) ?: return null
            }
            val resolvedConstructor = constructor
            val resolvedCallback = callback ?: return null
            if (!installCallbackHook(resolvedCallback)) return null
            DexMethodCache.saveConstructor(prefs, runtimeKey, CACHE_CONSTRUCTOR, resolvedConstructor)
            DexMethodCache.save(prefs, runtimeKey, CACHE_CALLBACK, resolvedCallback)
            return FinderFeedDetailResolver(runtimeKey) { feedId, nonce, scene ->
                requestLegacy(resolvedConstructor, feedId, nonce, scene)
            }
        }

        private fun serviceResolver(
            context: FeatureContext,
            runtimeKey: String,
            method: Method
        ): FinderFeedDetailResolver? {
            val finder = context.dexFinder()
            if (finder.serviceGetterMethod == null) finder.resolveServiceManagerApi()
            if (finder.serviceGetterMethod == null) return null
            return FinderFeedDetailResolver(runtimeKey) { feedId, nonce, scene ->
                runCatching {
                    val service = WeChatInternalServices.getService(finder, method.declaringClass)
                        ?: error("视频号服务未就绪")
                    // 已有数值 objectId 时，微信将第 4 个参数 encryptedObjectId 留空。
                    val result = KavaReflector.invokeOrThrow(method, service, feedId, nonce, scene, "")
                    result?.takeIf { isTargetFinderObject(it, feedId, allowUnknownId = false) }
                }.getOrElse {
                    if (it is InterruptedException || it.cause is InterruptedException) Thread.currentThread().interrupt()
                    HLog.e("$TAG 微信 ${WeChatApis.version()?.versionName()} 获取详情失败: $method", it)
                    null
                }
            }
        }

        private fun locateDetailMethod(context: FeatureContext): Method? {
            val candidates = runCatching {
                context.dexKitBridge().findMethod(FindMethod().apply {
                    matcher(MethodMatcher().apply {
                        usingEqStrings(
                            "Finder.FinderCommonFeatureService",
                            "requestFinderObject wait ",
                            "requestFinderObject notify "
                        )
                        returnType(FINDER_OBJECT_CLASS)
                    })
                }).mapNotNull { data ->
                    data.getMethodInstance(context.hostClassLoader()).takeIf(::isDetailMethod)
                }.distinct()
            }.getOrElse {
                HLog.e("$TAG 微信 ${WeChatApis.version()?.versionName()} 定位 requestFinderObject 失败", it)
                return null
            }
            if (candidates.size != 1) {
                HLog.e("$TAG 微信 ${WeChatApis.version()?.versionName()} 定位 requestFinderObject 失败: count=${candidates.size}")
            }
            return candidates.singleOrNull()
        }

        private fun isDetailMethod(method: Method): Boolean {
            return !KavaReflector.isStatic(method) && !KavaReflector.isAbstract(method) &&
                method.returnType.name == FINDER_OBJECT_CLASS &&
                method.parameterTypes.contentEquals(
                    arrayOf(java.lang.Long.TYPE, String::class.java, Integer.TYPE, String::class.java)
                )
        }

        private fun requestLegacy(
            requestConstructor: Constructor<*>,
            feedId: Long,
            objectNonceId: String,
            commentScene: Int
        ): Any? {
            val request = PendingRequest(feedId)
            val scene = KavaReflector.newInstance(
                requestConstructor,
                feedId,
                objectNonceId,
                commentScene,
                System.identityHashCode(request)
            ) ?: run {
                HLog.e("$TAG 创建视频号详情请求失败: objectId=$feedId")
                return null
            }
            pending[scene] = request
            val sent = runCatching { WeChatApis.network()?.sendRequest(scene) == true }
                .onFailure { request.failure = it }
                .getOrDefault(false)
            if (!sent) {
                pending.remove(scene)
                HLog.e("$TAG 发送视频号详情请求失败: objectId=$feedId")
                return null
            }
            val finished = runCatching {
                request.completed.await(DETAIL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            }.getOrElse {
                Thread.currentThread().interrupt()
                false
            }
            if (!finished) {
                pending.remove(scene)
                HLog.e("$TAG 等待视频号详情超时: objectId=$feedId")
                return null
            }
            request.failure?.let {
                HLog.e("$TAG 获取视频号详情失败: objectId=$feedId ${it.message}", it)
                return null
            }
            return request.finderObject
        }

        private fun locateCallbackMethod(owner: Class<*>): Method? {
            return KavaReflector.declaredMethods(owner)
                .singleOrNull { isCallbackMethod(it, owner) }
        }

        private fun locateRequestConstructor(context: FeatureContext): Constructor<*>? {
            val candidates = runCatching {
                context.dexKitBridge().findMethod(
                    FindMethod().apply {
                        matcher(MethodMatcher().apply { usingEqStrings(CGI_URI) })
                    }
                ).mapNotNull { data ->
                    if (!data.isConstructor) return@mapNotNull null
                    runCatching { data.getConstructorInstance(context.hostClassLoader()) }.getOrNull()
                }.filter(::isRequestConstructor)
                    .distinctBy { it.toGenericString() }
            }.onFailure {
                HLog.e("$TAG DexKit定位视频号详情请求失败: ${it.message}", it)
            }.getOrDefault(emptyList())
            if (candidates.size > 1) {
                HLog.e("$TAG 视频号详情请求候选数量异常: count=${candidates.size}")
            }
            return candidates.singleOrNull()
        }

        private fun isRequestConstructor(constructor: Constructor<*>): Boolean {
            return constructor.parameterTypes.contentEquals(
                arrayOf(
                    java.lang.Long.TYPE,
                    String::class.java,
                    java.lang.Integer.TYPE,
                    java.lang.Integer.TYPE
                )
            )
        }

        private fun isCallbackMethod(method: Method, owner: Class<*>): Boolean {
            val types = method.parameterTypes
            return method.declaringClass == owner &&
                method.returnType == Void.TYPE &&
                types.size == 6 &&
                types[0] == java.lang.Integer.TYPE &&
                types[1] == java.lang.Integer.TYPE &&
                types[2] == java.lang.Integer.TYPE &&
                types[3] == String::class.java &&
                !types[4].isPrimitive &&
                types[5] == ByteArray::class.java
        }

        private fun installCallbackHook(method: Method): Boolean {
            if (!hookedCallbacks.add(method)) return true
            return runCatching {
                HookRegistry.get().hook(method, object : MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val scene = param.thisObject ?: return
                        val request = pending.remove(scene) ?: return
                        val errType = (param.args.getOrNull(1) as? Number)?.toInt() ?: -1
                        val errCode = (param.args.getOrNull(2) as? Number)?.toInt() ?: -1
                        if (errType == 0 && errCode == 0) {
                            request.finderObject = extractFinderObject(
                                scene,
                                param.args.getOrNull(4),
                                param.args.getOrNull(5) as? ByteArray,
                                request.feedId
                            )
                            if (request.finderObject == null) {
                                request.failure = IllegalStateException("Finder detail response has no FinderObject")
                            }
                        } else {
                            request.failure = IllegalStateException(
                                "Finder detail request failed: errType=$errType errCode=$errCode"
                            )
                        }
                        request.completed.countDown()
                    }
                })
                true
            }.getOrElse {
                hookedCallbacks.remove(method)
                HLog.e("$TAG Hook视频号详情响应失败: ${it.message}", it)
                false
            }
        }

        private fun extractFinderObject(
            scene: Any,
            callbackResponse: Any?,
            rawResponse: ByteArray?,
            feedId: Long
        ): Any? {
            val responseObjects = sequenceOf(
                scene,
                callbackResponse
            ).filterNotNull()
                .flatMap { root ->
                    sequenceOf(root) + hierarchyFields(root.javaClass)
                        .filter { !KavaReflector.isStatic(it) }
                        .mapNotNull { field -> KavaReflector.readField(field, root) }
                }
                .distinctBy { it.javaClass.name + "@" + System.identityHashCode(it) }
                .toList()
            responseObjects.firstNotNullOfOrNull { findFinderObject(it, feedId) }?.let { return it }

            val responseBytes = rawResponse ?: return null
            if (responseBytes.isEmpty()) return null
            responseObjects.asSequence()
                .filter { hasProtobufParser(it.javaClass) }
                .mapNotNull { response -> parseResponse(response.javaClass, responseBytes) }
                .firstNotNullOfOrNull { findFinderObject(it, feedId) }
                ?.let { return it }
            return null
        }

        private fun parseResponse(responseClass: Class<*>, rawResponse: ByteArray): Any? {
            val constructor = KavaReflector.declaredConstructors(responseClass)
                .firstOrNull { it.parameterTypes.isEmpty() }
                ?: return null
            val parsed = KavaReflector.newInstance(constructor) ?: return null
            return KavaReflector.invokeMethod(parsed, "parseFrom", rawResponse) ?: parsed
        }

        private fun hasProtobufParser(clazz: Class<*>): Boolean {
            return KavaReflector.findMethodRecursive(clazz, "parseFrom", ByteArray::class.java) != null
        }

        private fun findFinderObject(response: Any, feedId: Long): Any? {
            return findFinderObject(
                response,
                feedId,
                depth = 4,
                visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
            )
        }

        private fun findFinderObject(
            response: Any,
            feedId: Long,
            depth: Int,
            visited: MutableSet<Any>
        ): Any? {
            if (depth < 0 || !visited.add(response)) return null
            if (isTargetFinderObject(response, feedId, allowUnknownId = false)) return response

            val feedObject = sequenceOf(
                KavaReflector.invokeMethod(response, "getCustom", FEED_OBJECT_FIELD_INDEX),
                KavaReflector.invokeMethod(response, "getOrDefault", FEED_OBJECT_FIELD_INDEX),
                KavaReflector.invokeMethod(response, "getFeedObject"),
                KavaReflector.readField(response, "feedObject")
            ).firstOrNull { value ->
                isTargetFinderObject(value, feedId, allowUnknownId = true)
            }
            if (feedObject != null) return feedObject

            val referenceObjects = sequenceOf(
                KavaReflector.invokeMethod(response, "getList", REF_OBJECT_LIST_FIELD_INDEX),
                KavaReflector.invokeMethod(response, "getCommonList", REF_OBJECT_LIST_FIELD_INDEX),
                KavaReflector.invokeMethod(response, "getLinkedList", REF_OBJECT_LIST_FIELD_INDEX),
                KavaReflector.invokeMethod(response, "getOrDefault", REF_OBJECT_LIST_FIELD_INDEX)
            )
            referenceObjects.forEach { value ->
                findFinderObjectInValue(value, feedId, depth - 1, visited)?.let { return it }
            }
            if (depth == 0) return null

            for (field in hierarchyFields(response.javaClass)) {
                if (KavaReflector.isStatic(field)) continue
                val value = KavaReflector.readField(field, response) ?: continue
                findFinderObjectInValue(value, feedId, depth - 1, visited)?.let { return it }
            }
            return null
        }

        private fun findFinderObjectInValue(
            value: Any?,
            feedId: Long,
            depth: Int,
            visited: MutableSet<Any>
        ): Any? {
            if (value == null) return null
            if (isFinderObject(value)) {
                return value.takeIf { isTargetFinderObject(it, feedId, allowUnknownId = false) }
            }
            if (depth < 0 || isTerminalValue(value)) return null
            when (value) {
                is Iterable<*> -> value.forEach { item ->
                    findFinderObjectInValue(item, feedId, depth, visited)?.let { return it }
                }
                is Map<*, *> -> value.values.forEach { item ->
                    findFinderObjectInValue(item, feedId, depth, visited)?.let { return it }
                }
                else -> return findFinderObject(value, feedId, depth, visited)
            }
            return null
        }

        private fun isTargetFinderObject(value: Any?, feedId: Long, allowUnknownId: Boolean): Boolean {
            if (!isFinderObject(value)) return false
            val rawId = KavaReflector.invokeMethod(value, "getId")
                ?: KavaReflector.readField(value, "id")
            val objectId = (rawId as? Number)?.toLong()
            return objectId?.let { it == feedId } ?: allowUnknownId
        }

        private fun isTerminalValue(value: Any): Boolean {
            return value is String ||
                value is Number ||
                value is Boolean ||
                value is Char ||
                value is ByteArray ||
                value.javaClass.isEnum ||
                value.javaClass.isArray
        }

        private fun isFinderObject(value: Any?): Boolean {
            val name = value?.javaClass?.name ?: return false
            return name == FINDER_OBJECT_CLASS || name.endsWith(".FinderObject")
        }

        private fun hierarchyFields(start: Class<*>?): Sequence<java.lang.reflect.Field> = sequence {
            var current = start
            while (current != null && current != Any::class.java) {
                yieldAll(KavaReflector.declaredFields(current))
                current = current.superclass
            }
        }

        private class PendingRequest(val feedId: Long) {
            val completed = CountDownLatch(1)
            @Volatile var finderObject: Any? = null
            @Volatile var failure: Throwable? = null
        }
    }
}
