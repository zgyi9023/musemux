package org.museswitcher.android.ui

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import android.widget.MediaController
import android.widget.VideoView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.museswitcher.android.data.ATTACH_INLINE_MAX_BYTES
import org.museswitcher.android.data.ExternalAgentRecord
import org.museswitcher.android.data.GroupArtifact
import org.museswitcher.android.data.GroupChatAttachment
import org.museswitcher.android.data.MUSE_DEFAULT_MODEL_LABEL
import org.museswitcher.android.data.artifactKindLabel
import org.museswitcher.android.data.classifyAttachmentKind
import org.museswitcher.android.data.mimeForFileName
import org.museswitcher.android.data.resolveEffectiveModel
import org.museswitcher.android.group.ArtifactStore
import org.museswitcher.android.group.CheckpointStore
import org.museswitcher.android.group.ExternalTransport
import org.museswitcher.android.ui.theme.AtelierDanger
import java.io.File
import java.util.UUID

/**
 * P1 shared UI: attachment intake (copy to app-private storage, hash,
 * classify; large/video/file keep dataUrl=""), artifact preview /
 * playback / save, and the model selector (API /models fetch with
 * search + manual fallback, CLI presets, Muse default disabled).
 */

fun queryDisplayName(context: Context, uri: Uri): String? =
    runCatching {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
        }
    }.getOrNull()

/**
 * Copy a picked file into filesDir/attachments and build the record.
 * Returns null with [onError] message on failure (explicit, no drop).
 */
suspend fun intakeAttachment(
    context: Context,
    uri: Uri,
): Result<GroupChatAttachment> = withContext(Dispatchers.IO) {
    runCatching {
        val name = queryDisplayName(context, uri)
            ?: uri.lastPathSegment?.substringAfterLast('/') ?: "attachment"
        val mime = context.contentResolver.getType(uri)
            ?: mimeForFileName(name)
        val kind = classifyAttachmentKind(mime, name)
        val dir = File(context.filesDir, "attachments").apply { mkdirs() }
        ArtifactStore.restrictDir(dir)
        val id = UUID.randomUUID().toString().lowercase()
        val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)
            .ifEmpty { "attachment" }
        val dest = File(dir, "$id-$safeName")
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("无法读取所选文件：$name")
        input.use { ins ->
            dest.outputStream().use { out -> ins.copyTo(out) }
        }
        ArtifactStore.restrictFile(dest)
        val size = dest.length()
        if (size <= 0) {
            dest.delete()
            throw IllegalStateException("所选文件为空：$name")
        }
        // 1.13.10: phone-local attachments have no size cap (count
        // cap stays in the composers/validateAttachmentSet); the
        // official page may still reject oversized files at send.
        val sha = CheckpointStore.sha256Hex(dest)
        val dataUrl = if (kind == "image" && size <= ATTACH_INLINE_MAX_BYTES) {
            "data:$mime;base64," + Base64.encodeToString(dest.readBytes(), Base64.NO_WRAP)
        } else {
            ""
        }
        GroupChatAttachment(
            id = id, kind = kind, mimeType = mime, dataUrl = dataUrl,
            name = name.take(80), sizeBytes = size,
            localPath = dest.absolutePath, sha256 = sha,
        )
    }
}

fun formatBytes(bytes: Long?): String {
    val b = bytes ?: return "?B"
    return when {
        b < 1024 -> "${b}B"
        b < 1024 * 1024 -> "%.1fKB".format(b / 1024.0)
        else -> "%.1fMB".format(b / 1024.0 / 1024.0)
    }
}

/** Local body file for an attachment/artifact: the stored localPath
 *  when present, else the inline dataUrl decoded into cache.
 *  Null when the body is not on this device. */
fun localMediaBodyFile(
    context: Context,
    localPath: String?,
    dataUrl: String?,
    name: String?,
): File? {
    if (!localPath.isNullOrBlank()) {
        val f = File(localPath)
        if (f.isFile && f.length() > 0) return f
    }
    if (!dataUrl.isNullOrBlank() && dataUrl.contains(",")) {
        return runCatching {
            val bytes = Base64.decode(
                dataUrl.substringAfter(","), Base64.DEFAULT,
            )
            if (bytes.isEmpty()) return@runCatching null
            val dir = File(context.cacheDir, "local-media")
                .apply { mkdirs() }
            val ext = (name ?: "").substringAfterLast('.', "")
                .filter { it.isLetterOrDigit() }.take(8)
            val key = CheckpointStore.sha256Hex(bytes).take(24)
            val f = File(dir, if (ext.isEmpty()) key else "$key.$ext")
            if (!f.isFile || f.length() != bytes.size.toLong()) {
                f.writeBytes(bytes)
            }
            f
        }.getOrNull()
    }
    return null
}

@Composable
fun AttachmentPreview(
    att: GroupChatAttachment,
    isEn: Boolean,
    onShowMessage: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showImage by remember(att.id) { mutableStateOf(false) }
    val bodyFile = remember(att.id, att.localPath, att.dataUrl) {
        localMediaBodyFile(context, att.localPath, att.dataUrl, att.name)
    }
    Column {
        when {
            att.effectiveKind == "image" && att.dataUrl.isNotBlank() ->
                DataUrlImageView(
                    dataUrl = att.dataUrl,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 220.dp)
                        .clip(RoundedCornerShape(8.dp)),
                )
            att.effectiveKind == "image" && att.localPath != null ->
                LocalImageView(
                    path = att.localPath,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 220.dp)
                        .clip(RoundedCornerShape(8.dp)),
                )
            att.effectiveKind == "video" && att.localPath != null ->
                VideoPlayerView(path = att.localPath)
            else -> Text(
                AppLang.bi(
                    isEn,
                    "${artifactKindLabel(att.effectiveKind)}附件：${att.name ?: ""}（${formatBytes(att.sizeBytes)}）",
                    "${att.effectiveKind} attachment: ${att.name ?: ""} (${formatBytes(att.sizeBytes)})",
                ),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (att.effectiveKind != "file" || att.name != null) {
            Text(
                "${att.name ?: artifactKindLabel(att.effectiveKind)} · ${formatBytes(att.sizeBytes)}" +
                    (att.sha256?.let { " · sha256 ${it.take(12)}…" } ?: ""),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (bodyFile != null) {
            Row {
                if (att.effectiveKind == "image") {
                    TextButton(onClick = { showImage = true }) {
                        Text(AppLang.bi(isEn, "查看原图", "View original"))
                    }
                }
                TextButton(onClick = {
                    scope.launch {
                        runCatching {
                            withContext(Dispatchers.IO) {
                                saveMediaFileToGalleryOrDownloads(
                                    context, bodyFile,
                                    att.name ?: "musemux-file",
                                    att.mimeType, att.effectiveKind, isEn,
                                )
                            }
                        }.onSuccess { onShowMessage(it) }
                            .onFailure {
                                onShowMessage(
                                    AppLang.bi(isEn, "保存失败：", "Save failed: ") +
                                        (it.message ?: ""),
                                )
                            }
                    }
                }) {
                    Text(
                        if (att.effectiveKind == "file") {
                            AppLang.bi(isEn, "保存到下载目录", "Save to Downloads")
                        } else {
                            AppLang.bi(isEn, "保存到相册", "Save to gallery")
                        },
                    )
                }
            }
        } else {
            Text(
                AppLang.bi(
                    isEn,
                    "本体未在本机（开启产物同步或连 Mac 远程查看可下载）",
                    "Body not on this device (enable artifact sync or open via Mac remote)",
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    if (showImage && bodyFile != null) {
        LocalImagePreviewDialog(
            file = bodyFile,
            name = att.name ?: "musemux-image",
            mimeType = att.mimeType,
            isEn = isEn,
            onDismiss = { showImage = false },
            onShowMessage = onShowMessage,
        )
    }
}

@Composable
fun ArtifactPreview(
    art: GroupArtifact,
    isEn: Boolean,
    onShowMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showImage by remember(art.id) { mutableStateOf(false) }
    val bodyFile = remember(art.id, art.localPath, art.dataUrl) {
        localMediaBodyFile(context, art.localPath, art.dataUrl, art.name)
    }
    var pendingSave by remember { mutableStateOf<GroupArtifact?>(null) }
    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("*/*"),
    ) { uri ->
        val target = pendingSave
        pendingSave = null
        if (uri != null && target?.localPath != null) {
            val src = File(target.localPath)
            val ok = runCatching {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    src.inputStream().use { it.copyTo(out) }
                } ?: throw IllegalStateException("无法写入目标文件")
                // Verify the copy hashes to the recorded sha256.
                val written = context.contentResolver.openInputStream(uri)
                    ?.use { it.readBytes() }
                if (written != null && !target.sha256.isNullOrBlank()) {
                    require(
                        CheckpointStore.sha256Hex(written)
                            .equals(target.sha256, ignoreCase = true),
                    ) { "保存后哈希校验失败，文件可能损坏" }
                }
            }
            onShowMessage(
                ok.fold(
                    onSuccess = {
                        AppLang.bi(isEn, "产物已保存（哈希校验通过）", "Artifact saved (hash verified)")
                    },
                    onFailure = { e ->
                        AppLang.bi(isEn, "保存失败：${e.message}", "Save failed: ${e.message}")
                    },
                ),
            )
        }
    }
    Column {
        when {
            !art.saveError.isNullOrBlank() -> Text(
                AppLang.bi(
                    isEn,
                    "${artifactKindLabel(art.kind)}产物取回失败：${art.saveError}",
                    "${art.kind} artifact failed: ${art.saveError}",
                ),
                style = MaterialTheme.typography.bodySmall,
                color = AtelierDanger,
            )
            art.kind == "video" && art.localPath != null ->
                VideoPlayerView(path = art.localPath)
            !art.dataUrl.isNullOrBlank() -> DataUrlImageView(
                dataUrl = art.dataUrl,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 260.dp)
                    .clip(RoundedCornerShape(8.dp)),
            )
            art.kind == "image" && art.localPath != null -> LocalImageView(
                path = art.localPath,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 260.dp)
                    .clip(RoundedCornerShape(8.dp)),
            )
            else -> Text(
                AppLang.bi(
                    isEn,
                    "${artifactKindLabel(art.kind)}产物：${art.name ?: ""}（${formatBytes(art.sizeBytes)}）" +
                        if (art.localPath == null) "，本体未在本机（开启产物同步后可取回）" else "",
                    "${art.kind} artifact: ${art.name ?: ""} (${formatBytes(art.sizeBytes)})",
                ),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Text(
            "${art.name ?: artifactKindLabel(art.kind)} · ${formatBytes(art.sizeBytes)}" +
                (art.sha256?.let { " · sha256 ${it.take(12)}…" } ?: ""),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (bodyFile != null && art.saveError.isNullOrBlank()) {
            Row {
                if (art.kind == "image") {
                    TextButton(onClick = { showImage = true }) {
                        Text(AppLang.bi(isEn, "查看原图", "View original"))
                    }
                }
                TextButton(onClick = {
                    scope.launch {
                        runCatching {
                            withContext(Dispatchers.IO) {
                                saveMediaFileToGalleryOrDownloads(
                                    context, bodyFile,
                                    art.name ?: "musemux-file",
                                    art.mimeType ?: "application/octet-stream",
                                    art.kind, isEn,
                                )
                            }
                        }.onSuccess { onShowMessage(it) }
                            .onFailure {
                                onShowMessage(
                                    AppLang.bi(isEn, "保存失败：", "Save failed: ") +
                                        (it.message ?: ""),
                                )
                            }
                    }
                }) {
                    Text(
                        if (art.kind == "file") {
                            AppLang.bi(isEn, "保存到下载目录", "Save to Downloads")
                        } else {
                            AppLang.bi(isEn, "保存到相册", "Save to gallery")
                        },
                    )
                }
                if (art.localPath != null) {
                    TextButton(onClick = {
                        pendingSave = art
                        saveLauncher.launch(art.name ?: "artifact-${art.id}")
                    }) {
                        Text(AppLang.bi(isEn, "保存到…", "Save to…"))
                    }
                }
                TextButton(onClick = {
                    val file = bodyFile
                    runCatching {
                        val uri = FileProvider.getUriForFile(
                            context, "${context.packageName}.fileprovider", file,
                        )
                        val intent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, art.mimeType ?: "*/*")
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(
                            Intent.createChooser(
                                intent,
                                AppLang.bi(isEn, "打开产物", "Open artifact"),
                            ),
                        )
                    }.onFailure { e ->
                        onShowMessage(
                            AppLang.bi(
                                isEn,
                                "打开失败：${e.message}",
                                "Open failed: ${e.message}",
                            ),
                        )
                    }
                }) {
                    Text(AppLang.bi(isEn, "打开", "Open"))
                }
            }
        }
    }
    if (showImage && bodyFile != null) {
        LocalImagePreviewDialog(
            file = bodyFile,
            name = art.name ?: "musemux-image",
            mimeType = art.mimeType ?: "image/jpeg",
            isEn = isEn,
            onDismiss = { showImage = false },
            onShowMessage = onShowMessage,
        )
    }
}

@Composable
fun VideoPlayerView(path: String) {
    var playing by remember(path) { mutableStateOf(false) }
    Column {
        AndroidView(
            factory = { ctx ->
                VideoView(ctx).apply {
                    setVideoPath(path)
                    setMediaController(MediaController(ctx).also { it.setAnchorView(this) })
                    setOnPreparedListener { it.isLooping = false }
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 180.dp, max = 280.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        )
        Text(
            AppLang.bi(false, "点按视频使用播放控件播放/暂停", "Tap video for playback controls"),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        // Keep state referenced so recomposition does not drop the view.
        if (playing) Spacer(Modifier.height(0.dp))
    }
}

@Composable
fun LocalImageView(path: String, modifier: Modifier = Modifier) {
    val bitmap = remember(path) {
        runCatching {
            val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
            BitmapFactory.decodeFile(path, opts)
        }.getOrNull()
    }
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = modifier,
        )
    } else {
        Box(
            modifier = modifier.background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Text("🖼", style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
fun DataUrlImageView(dataUrl: String, modifier: Modifier = Modifier) {
    val bitmap = remember(dataUrl) {
        runCatching {
            val comma = dataUrl.indexOf(',')
            if (comma < 0) return@runCatching null
            val bytes = Base64.decode(dataUrl.substring(comma + 1), Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull()
    }
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = modifier,
        )
    } else {
        Box(
            modifier = modifier.background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Text("🖼", style = MaterialTheme.typography.bodySmall)
        }
    }
}

/**
 * Model selector. Muse: disabled 「默认模型」 (protocol has no model
 * field). API: fetch /models (searchable), failure falls back to
 * manual input with the error shown. CLI: config presets + manual.
 */
@Composable
fun ModelSelectorDialog(
    memberKind: String, // "muse" | "api" | "cli"
    memberLabel: String,
    chosenModel: String?,
    agent: ExternalAgentRecord?,
    isEn: Boolean,
    onDismiss: () -> Unit,
    onPick: (String?) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var manual by remember { mutableStateOf(chosenModel ?: "") }
    var query by remember { mutableStateOf("") }
    var fetched by remember { mutableStateOf<List<String>?>(null) }
    var fetching by remember { mutableStateOf(false) }
    var fetchError by remember { mutableStateOf<String?>(null) }
    val effective = resolveEffectiveModel(
        kind = memberKind, chosen = chosenModel,
        configModel = agent?.model, cliArgs = agent?.args ?: emptyList(),
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                AppLang.bi(
                    isEn,
                    "模型 · $memberLabel",
                    "Model · $memberLabel",
                ),
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 560.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                if (memberKind == "muse") {
                    Text(
                        MUSE_DEFAULT_MODEL_LABEL,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        AppLang.bi(
                            isEn,
                            "协议通道不支持指定模型，Muse 账号固定使用默认模型（不做假选择器）。",
                            "The protocol channel has no model field; Muse accounts always use the default model.",
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(
                        AppLang.bi(
                            isEn,
                            "当前生效：${effective.model.ifBlank { "（未配置）" }}" +
                                if (effective.note.isNotEmpty()) "（${effective.note}）" else "",
                            "Effective: ${effective.model}",
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(10.dp))
                    if (memberKind == "api" && agent != null) {
                        OutlinedButton(
                            enabled = !fetching,
                            onClick = {
                                fetching = true
                                fetchError = null
                                scope.launch {
                                    runCatching { ExternalTransport.fetchModels(agent) }
                                        .onSuccess { fetched = it }
                                        .onFailure { fetchError = it.message }
                                    fetching = false
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            if (fetching) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp), strokeWidth = 2.dp,
                                )
                                Spacer(Modifier.width(6.dp))
                            }
                            Text(
                                AppLang.bi(
                                    isEn,
                                    "从 API 拉取模型列表（/models）",
                                    "Fetch model list (/models)",
                                ),
                            )
                        }
                        fetchError?.let { err ->
                            Spacer(Modifier.height(6.dp))
                            Text(
                                AppLang.bi(
                                    isEn,
                                    "拉取失败：$err\n可直接在下方手输模型名。",
                                    "Fetch failed: $err\nType a model name below.",
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = AtelierDanger,
                            )
                        }
                    }
                    val presets = when {
                        fetched != null -> fetched!!
                        memberKind == "cli" -> agent?.modelPresets ?: emptyList()
                        else -> agent?.modelPresets ?: emptyList()
                    }
                    if (presets.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            label = { Text(AppLang.bi(isEn, "搜索模型", "Search models")) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(6.dp))
                        presets
                            .filter { query.isBlank() || it.contains(query, ignoreCase = true) }
                            .take(100)
                            .forEach { model ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { onPick(model) }
                                        .border(
                                            0.5.dp,
                                            if (model == effective.model) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.outlineVariant
                                            },
                                            RoundedCornerShape(8.dp),
                                        )
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                ) {
                                    Text(
                                        model,
                                        style = MaterialTheme.typography.bodyMedium,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (model == effective.model) {
                                        Text(
                                            AppLang.bi(isEn, "当前", "Current"),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                }
                                Spacer(Modifier.height(6.dp))
                            }
                    }
                    Spacer(Modifier.height(4.dp))
                    OutlinedTextField(
                        value = manual,
                        onValueChange = { manual = it },
                        label = {
                            Text(
                                AppLang.bi(
                                    isEn,
                                    "手输模型名（留空用配置模型）",
                                    "Manual model (blank = config model)",
                                ),
                            )
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            if (memberKind != "muse") {
                TextButton(onClick = { onPick(manual.trim().ifEmpty { null }) }) {
                    Text(AppLang.bi(isEn, "使用手输/配置模型", "Use manual/config"))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(AppLang.bi(isEn, "关闭", "Close"))
            }
        },
    )
}
