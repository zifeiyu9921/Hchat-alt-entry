package h.Hchat.hooks.items.notification

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.LruCache
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.items.customfriendavatar.CustomFriendAvatarStore
import h.Hchat.ui.miuix.avatarLocalPath
import h.Hchat.ui.miuix.loadAvatarSource
import h.Hchat.utils.HLog
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal object NotificationAvatarLoader {
    private const val RETRY_DELAY_MS = 60_000L
    private const val MAX_ICON_SIZE = 128
    private val cache = object : LruCache<String, Bitmap>(2 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }
    private val retryAfter = LruCache<String, Long>(256)
    private val pending = HashSet<String>()
    private var generation = 0L
    private val executor = ThreadPoolExecutor(
        2, 2, 30L, TimeUnit.SECONDS, ArrayBlockingQueue(32),
        { task -> Thread(task, "Hchat-NotifyAvatar").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy()
    ).apply { allowCoreThreadTimeOut(true) }

    // 调用方只取本地头像。网络结果供后续通知使用，后台任务只持有会话 ID 和清理代次。
    fun load(context: Context, talker: String): Bitmap? {
        if (talker.isBlank()) return null
        runCatching { CustomFriendAvatarStore.loadNotificationBitmap(context, talker) }
            .onFailure { HLog.e("[Hchat:NotifyAvatar] 读取自定义头像失败", it) }
            .getOrNull()?.let { return it }
        val token = synchronized(this) {
            cache.get(talker)?.takeUnless { it.isRecycled }?.let { return it }
            if (!pending.add(talker)) return null
            generation
        }
        val local = runCatching {
            val bitmap = avatarLocalPath(talker, hd = false)?.let(::loadAvatarSource)
                ?: avatarLocalPath(talker, hd = true)?.let(::loadAvatarSource)
            bitmap?.let(::notificationIcon)
        }.onFailure { HLog.e("[Hchat:NotifyAvatar] 读取本地头像失败", it) }.getOrNull()
        synchronized(this) {
            if (token != generation) return null
            if (local != null) {
                pending.remove(talker)
                retryAfter.remove(talker)
                cache.put(talker, local)
                return local
            }
            if ((retryAfter.get(talker) ?: 0L) > SystemClock.elapsedRealtime()) {
                pending.remove(talker)
                return null
            }
            try {
                executor.execute { prefetch(talker, token) }
            } catch (_: RejectedExecutionException) {
                pending.remove(talker)
            }
        }
        return null
    }

    private fun prefetch(talker: String, token: Long) {
        val icon = runCatching {
            val contacts = WeChatApis.contact().contacts() ?: return@runCatching null
            val small = contacts.getAvatarUrl(talker, false).orEmpty()
            val bitmap = small.takeIf { it.isNotBlank() }?.let(::loadAvatarSource)
                ?: contacts.getAvatarUrl(talker, true)?.takeIf { it.isNotBlank() && it != small }
                    ?.let(::loadAvatarSource)
            bitmap?.let(::notificationIcon)
        }.onFailure { HLog.e("[Hchat:NotifyAvatar] 预取头像失败", it) }.getOrNull()
        synchronized(this) {
            if (token != generation) return
            pending.remove(talker)
            if (icon == null) {
                retryAfter.put(talker, SystemClock.elapsedRealtime() + RETRY_DELAY_MS)
            } else {
                retryAfter.remove(talker)
                cache.put(talker, icon)
            }
        }
    }

    private fun notificationIcon(bitmap: Bitmap): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= MAX_ICON_SIZE) return bitmap
        val width = (bitmap.width * MAX_ICON_SIZE / longest).coerceAtLeast(1)
        val height = (bitmap.height * MAX_ICON_SIZE / longest).coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, width, height, true)
    }

    @Synchronized
    fun clear() {
        generation++
        executor.queue.clear()
        pending.clear()
        cache.evictAll()
        retryAfter.evictAll()
    }
}
