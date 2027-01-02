package h.Hchat.ui.miuix

import android.app.Activity
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.api.media.WeChatFavoriteItem
import h.Hchat.hooks.items.selectedmessages.SelectedMessagesSettings
import h.Hchat.hooks.items.voicepanel.VoiceClip
import h.Hchat.hooks.items.voicepanel.VoiceDraft
import h.Hchat.hooks.items.voicepanel.VoiceLibrarySnapshot
import h.Hchat.hooks.items.voicepanel.VoicePack
import h.Hchat.hooks.items.voicepanel.VoicePanelLibrary
import h.Hchat.hooks.items.voicepanel.VoicePanelSettings as Settings
import h.Hchat.hooks.items.voicepanel.voiceFileDurationMs
import h.Hchat.utils.HLog
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

private data class Studio(val mode: VoiceStudioMode, val input: File? = null, val name: String = "")
private data class Manage(val packId: String?, val clipId: String?)
private data class Save(val file: File, val title: String)

internal enum class FavoriteVoiceAction(val retryLabel: String) {
    PLAY("重试试听"), TRIM("重试裁剪"), SEND("重试发送")
}

private data class FavoriteRequest(val item: WeChatFavoriteItem, val action: FavoriteVoiceAction)

@Composable
internal fun VoicePanel(
    activity: Activity,
    account: String,
    talker: String,
    source: VoicePanelSource?,
    showing: () -> Boolean,
    close: () -> Unit,
    draft: VoiceDraft?
) {
    val prefs = remember { Settings.preferences(activity) }
    val panel = LocalView.current
    val scope = rememberCoroutineScope()
    val library = remember { VoicePanelLibrary(activity, account) }
    val media = remember { VoicePanelMedia(activity) }
    val playback = rememberVoicePlayback(activity)
    val state = remember { VoiceBrowserState(prefs, account, talker) }
    var originalDraft by remember { mutableStateOf(draft) }
    var snapshot by remember { mutableStateOf(VoiceLibrarySnapshot(emptyList(), emptyList())) }
    var local by remember { mutableStateOf<VoiceClip?>(null) }
    var studio by remember {
        mutableStateOf((source as? VoicePanelSource.Trim)?.let { Studio(VoiceStudioMode.TRIM, it.file) })
    }
    var manager by remember { mutableStateOf<Manage?>(null) }
    var save by remember { mutableStateOf((source as? VoicePanelSource.Save)?.let { Save(it.file, "聊天语音") }) }
    var batch by remember { mutableStateOf(false) }
    var retry by remember { mutableStateOf<FavoriteRequest?>(null) }
    var pending by remember { mutableStateOf("") }
    var task by remember { mutableStateOf<Job?>(null) }
    var sending by remember { mutableStateOf(false) }
    val busy = pending.isNotEmpty()
    fun toast(message: String) {
        if (showing()) Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
    }
    fun ready() = showing() && !activity.isDestroyed && !activity.isFinishing &&
        Settings.enabled(activity) && account == WeChatApis.account()?.selfWxId()
    fun canSend() = ready() && panel.hasWindowFocus() && talker.isNotBlank() &&
        WeChatApis.currentActivity()?.currentActivity() === activity && talker == WeChatApis.chatPage()?.currentTalker()

    fun runTask(label: String, submit: Boolean = false, action: suspend () -> Unit) {
        if (pending.isNotEmpty()) return
        if (!ready()) return close()
        if (submit && !canSend()) return toast("请返回原会话后重试")
        playback.stop()
        pending = label
        sending = submit
        retry = null
        task = scope.launch {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                HLog.e("[Hchat:VoicePanel] $label 失败", error)
                toast(if (error is IllegalArgumentException || error is IllegalStateException)
                    error.message ?: "操作失败" else "操作失败，请检查音频或文件权限")
            } finally {
                pending = ""
                sending = false
                if (source is VoicePanelSource.Video && studio == null) close()
            }
        }
    }

    suspend fun refresh() {
        snapshot = withContext(Dispatchers.IO) { library.snapshot() }
    }

    fun trimClip(clip: VoiceClip) {
        if (!ready()) return close()
        playback.stop()
        state.clearSelection()
        state.choosingTrim = false
        studio = Studio(VoiceStudioMode.TRIM, clip.file, clip.name)
    }

    fun preview(clip: VoiceClip, trim: Boolean = false) {
        local?.file?.delete()
        local = clip
        if (source == null) state.tabs.selectedIndex = 3
        if (trim) trimClip(clip) else studio = Studio(VoiceStudioMode.PREVIEW, clip.file, clip.name)
    }

    fun finishSending(count: Int, historyFailed: Boolean) {
        toast(if (historyFailed) "已发送 $count 条语音，部分记录保存失败" else "已发送 $count 条语音")
        state.clearSelection()
        batch = false
        if (source != null || prefs.getBoolean(Settings.CLOSE, false)) close() else studio = null
    }

    // 提交期间即使收到取消，也要先确认微信是否已接受这一条，再决定待发送列表。
    suspend fun send(file: File, name: String, duration: Int, temporary: Boolean, submitted: () -> Unit): Boolean {
        val job = currentCoroutineContext()
        job.ensureActive()
        check(canSend()) { "会话已变化，发送已停止" }
        return withContext(NonCancellable) {
            val accepted = withContext(Dispatchers.IO) {
                WeChatApis.media()?.voices()?.sendIf(talker, file.path, duration) { job.isActive && canSend() }
            }
            if (accepted != true) {
                job.ensureActive()
                error("语音发送失败，请检查当前会话和音频格式")
            }
            submitted()
            if (temporary && !prefs.getBoolean(Settings.RECORD_TEMP, true)) return@withContext true
            runCatching {
                snapshot = withContext(Dispatchers.IO) {
                    library.recordRecent(file, name)
                    library.snapshot()
                }
            }.onFailure { HLog.e("[Hchat:VoicePanel] 保存最近使用失败", it) }.isSuccess
        }
    }

    suspend fun sendOne(file: File, name: String, synthesizedText: String? = null) {
        val temporary = studio?.mode?.let { it != VoiceStudioMode.PREVIEW } ?: false
        val duration = checkVoiceFiles(listOf(file)).single()
        val recorded = send(file, name, duration, temporary || file == local?.file) {
            val captured = originalDraft
            if (captured != null && synthesizedText == captured.text.trim() && canSend() &&
                prefs.getBoolean(Settings.CLEAR_DRAFT, false)
            ) {
                runCatching { captured.clearIfUnchanged() }
                    .onFailure { HLog.e("[Hchat:VoicePanel] 清理草稿失败", it) }
                originalDraft = null
            }
        }
        finishSending(1, !recorded)
    }

    fun sendBatch(interval: Long) {
        val queue = state.selected
        if (queue.isEmpty()) return
        runTask("检查所选语音", submit = true) {
            val durations = checkVoiceFiles(queue.map { it.file })
            var historyFailed = false
            for ((index, clip) in queue.withIndex()) {
                pending = "发送语音 " + (index + 1) + "/" + queue.size
                if (index > 0) delay(interval)
                val recorded = send(clip.file, clip.name, durations[index], false) {
                    state.selected = state.selected.drop(1)
                }
                if (!recorded) historyFailed = true
            }
            finishSending(queue.size, historyFailed)
        }
    }

    fun useFavorite(item: WeChatFavoriteItem, action: FavoriteVoiceAction) {
        runTask("读取收藏语音", submit = action == FavoriteVoiceAction.SEND) {
            val clip = try {
                withContext(Dispatchers.IO) {
                    val file = WeChatApis.media()?.favorites()?.voiceFile(item.localId) { seconds ->
                        withContext(Dispatchers.Main) { pending = "等待微信下载收藏语音（$seconds 秒）" }
                    } ?: error("收藏语音尚未下载")
                    VoiceClip(item.localId.toString(), item.displayTitle(), file, voiceFileDurationMs(file))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                retry = FavoriteRequest(item, action)
                throw error
            }
            when (action) {
                FavoriteVoiceAction.PLAY -> if (ready() && panel.hasWindowFocus()) playback.toggle(clip)
                FavoriteVoiceAction.TRIM -> trimClip(clip)
                FavoriteVoiceAction.SEND -> {
                    pending = "发送收藏语音"
                    sendOne(clip.file, clip.name)
                }
            }
        }
    }

    fun importDocument(video: Boolean = false) {
        val trim = state.choosingTrim
        runTask(if (video) "提取视频音轨" else "读取本地音频") {
            val uri = pickVoiceDocuments(activity, if (video) "video/*" else "*/*").firstOrNull() ?: return@runTask
            preview(media.importDocument(uri, video), trim)
        }
    }

    fun tool(selected: VoiceTool) {
        if (selected == VoiceTool.RECORD || selected == VoiceTool.TTS) playback.stop()
        when (selected) {
            VoiceTool.RECORD -> studio = Studio(VoiceStudioMode.RECORD)
            VoiceTool.TTS -> studio = Studio(VoiceStudioMode.TTS)
            VoiceTool.IMPORT -> importDocument()
            VoiceTool.TRIM -> {
                val current = playback.active
                if (current == null) state.choosingTrim = true else trimClip(current)
            }
        }
    }

    DisposableEffect(Unit) {
        val events = WeChatApis.lifecycle()?.subscribe { event ->
            if (event.activity === activity && event.isPause && sending) task?.cancel()
        }
        onDispose {
            events?.unsubscribe()
            val current = task
            if (current == null) media.close() else {
                current.invokeOnCompletion { media.close() }
                current.cancel()
            }
        }
    }
    LaunchedEffect(Unit) {
        runTask(if (source is VoicePanelSource.Video) "提取视频音轨" else "读取语音包") {
            refresh()
            if (source is VoicePanelSource.Video) preview(media.extract(source.file, "聊天视频音轨"))
        }
    }
    LaunchedEffect(state.tabs.selectedIndex) {
        playback.stop()
        if (source == null && prefs.getBoolean(Settings.REMEMBER, true)) {
            prefs.edit().putInt(Settings.TAB, state.tabs.selectedIndex).apply()
        }
    }
    LaunchedEffect(state.selecting) { if (state.selecting) playback.stop() }
    fun back() {
        when {
            pending.isNotEmpty() -> task?.cancel()
            retry != null -> retry = null
            save != null && source?.saveOnly != true -> save = null
            studio?.mode == VoiceStudioMode.TRIM && studio?.input == local?.file && local != null ->
                studio = Studio(VoiceStudioMode.PREVIEW, local?.file, local?.name.orEmpty())
            source != null -> close()
            studio != null -> studio = null
            batch -> batch = false
            state.selecting -> state.clearSelection()
            state.choosingTrim -> state.choosingTrim = false
            else -> close()
        }
    }
    RegisterSettingsBackHandler(if (manager == null) ::back else null)

    Box(Modifier.fillMaxSize()) {
        val editor = studio
        val manage = manager
        val saving = save
        val failed = retry
        when {
            manage != null -> VoicePackManager(activity, library, manage.packId, manage.clipId) {
                manager = null
                runTask("刷新语音包") { refresh() }
            }
            editor != null -> VoiceStudioPage(activity, editor.mode, editor.input, busy || saving != null,
                initialText = originalDraft?.text.orEmpty(), inputName = editor.name,
                onSend = { result -> runTask("发送语音", submit = true) {
                    sendOne(result.file, result.title, result.synthesizedText)
                } },
                onSave = { file, name -> save = Save(file, name) },
                onExport = { file, name -> runTask("保存到本地") {
                    if (media.export(activity, file, name)) toast("已保存到本地")
                } },
                onTrim = { studio = editor.copy(mode = VoiceStudioMode.TRIM) }, onBack = ::back)
            batch -> VoiceBatch(state, remember { SelectedMessagesSettings.sendIntervalSeconds(activity) },
                ::back, ::sendBatch) { gap ->
                runTask("合并语音") {
                    val merged = media.merge(state.selected, gap)
                    batch = false
                    state.clearSelection()
                    preview(merged)
                }
            }
            saving == null && source == null -> VoiceBrowser(state, snapshot, local, originalDraft?.text, playback,
                onSend = { clip -> runTask("发送语音", submit = true) { sendOne(clip.file, clip.name) } },
                onTrim = ::trimClip, onFavorite = ::useFavorite, onTool = ::tool,
                onManage = { pack, clip ->
                    playback.stop()
                    state.clearSelection()
                    manager = Manage(pack, clip)
                },
                onSave = { clip ->
                    playback.stop()
                    save = Save(clip.file, clip.name)
                },
                onRemove = { clip -> runTask("移除最近记录") {
                    withContext(Dispatchers.IO) { library.removeRecent(clip.id) }
                    refresh()
                } },
                onImportVideo = { importDocument(video = true) }, onBatch = { batch = true })
        }
        if (saving != null) {
            SaveVoice(snapshot.packs, saving.title, prefs.getString(state.saveTargetKey, null), ::back) { pack, name ->
                runTask("保存语音") {
                    withContext(NonCancellable) {
                        withContext(Dispatchers.IO) { library.add(pack.id, saving.file, name) }
                        prefs.edit().putString(state.saveTargetKey, pack.id).apply()
                        toast("已添加到" + pack.name)
                        if (source?.saveOnly == true) close() else {
                            save = null
                            refresh()
                        }
                    }
                }
            }
        }
        if (busy || failed != null) {
            Box(Modifier.fillMaxSize().background(MiuixTheme.colorScheme.background.copy(alpha = 0.92f))
                .pointerInput(Unit) { detectTapGestures {} }, contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(if (busy) "$pending…" else "收藏语音读取失败", color = MiuixTheme.colorScheme.onSurface)
                    Row {
                        PanelAction("取消", ::back)
                        if (!busy && failed != null) PanelAction(failed.action.retryLabel) {
                            useFavorite(failed.item, failed.action)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SaveVoice(packs: List<VoicePack>, title: String, lastPack: String?, onBack: () -> Unit, save: (VoicePack, String) -> Unit) {
    var name by remember { mutableStateOf(title.take(80)) }
    var selected by remember { mutableStateOf(lastPack) }
    val target = packs.find { it.id == selected } ?: packs.firstOrNull()
    Column(Modifier.fillMaxSize().background(MiuixTheme.colorScheme.background)
        .pointerInput(Unit) { detectTapGestures {} }) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            Text("取消", modifier = Modifier.clickable(onClick = onBack).padding(10.dp))
            Text("添加到语音包")
            TextButton(text = "保存", enabled = target != null && name.isNotBlank(),
                onClick = { target?.let { save(it, name.trim()) } })
        }
        LazyColumn {
            item { InputRow("语音名称", "", name) { name = it.take(80) } }
            items(packs, key = { it.id }) { pack ->
                Row(Modifier.fillMaxWidth().clickable { selected = pack.id }.padding(14.dp)) {
                    Text(pack.name, modifier = Modifier.weight(1f))
                    if (target == pack) Text("已选", color = MiuixTheme.colorScheme.primary)
                }
            }
        }
    }
}
