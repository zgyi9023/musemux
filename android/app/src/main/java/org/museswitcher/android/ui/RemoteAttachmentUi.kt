package org.museswitcher.android.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.museswitcher.android.data.remote.REMOTE_ATTACHMENT_TYPES
import org.museswitcher.android.data.remote.RemoteAttachmentChannel
import org.museswitcher.android.data.remote.RemoteAttachmentDraft
import org.museswitcher.android.data.remote.RemoteAttachmentLimits
import org.museswitcher.android.data.remote.RemoteAttachmentProgress
import org.museswitcher.android.data.remote.remoteAttachmentKind
import org.museswitcher.android.data.remote.remoteAttachmentMime
import org.museswitcher.android.data.remote.remoteAttachmentRejection
import org.museswitcher.android.data.remote.remoteLargeFileHint
import org.museswitcher.android.data.remote.remoteImageNeedsCompression

/**
 * 1.13.9 remote-mode attachment draft state shared by the remote
 * single-chat, group and dispatch composers. Prepared bytes live in
 * app-private cache; [clientRequestId] stays stable across retries
 * (Mac dedupes the final send) and rotates after a successful send.
 * Local mode keeps its own official attachment entry — untouched.
 */
class RemoteAttachmentDraftState {
    var drafts by mutableStateOf<List<RemoteAttachmentDraft>>(emptyList())
    var compressImages by mutableStateOf(true)
    var progress by mutableStateOf<RemoteAttachmentProgress?>(null)
    var preparing by mutableStateOf(false)
    var clientRequestId by mutableStateOf(UUID.randomUUID().toString())

    val totalBytes: Long get() = drafts.sumOf { it.sizeBytes }
    val isEmpty: Boolean get() = drafts.isEmpty()

    fun add(draft: RemoteAttachmentDraft) {
        drafts = drafts + draft
    }

    fun remove(draft: RemoteAttachmentDraft) {
        drafts = drafts.filterNot { it.uploadId == draft.uploadId }
        runCatching { File(draft.localPath).delete() }
    }

    /** After a confirmed send: drop cache copies, rotate idempotency key. */
    fun clearAfterSuccess() {
        drafts.forEach { runCatching { File(it.localPath).delete() } }
        drafts = emptyList()
        progress = null
        clientRequestId = UUID.randomUUID().toString()
    }
}

@Composable
fun rememberRemoteAttachmentDraftState(key: Any? = null): RemoteAttachmentDraftState =
    remember(key) { RemoteAttachmentDraftState() }

private fun queryDisplayNameAndSize(context: Context, uri: Uri): Pair<String?, Long> {
    var name: String? = null
    var size = -1L
    runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null, null, null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                    name = cursor.getString(nameIdx)
                }
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    size = cursor.getLong(sizeIdx)
                }
            }
        }
    }
    return name to size
}

private fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private fun decodeSampledBitmap(
    context: Context,
    uri: Uri,
    maxDimension: Int,
): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    context.contentResolver.openInputStream(uri)?.use {
        BitmapFactory.decodeStream(it, null, bounds)
    }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxDimension) {
        sample *= 2
    }
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    var bitmap = context.contentResolver.openInputStream(uri)?.use {
        BitmapFactory.decodeStream(it, null, options)
    } ?: return null
    // Honor EXIF orientation so compressed photos are not sideways.
    runCatching {
        val exif = context.contentResolver.openInputStream(uri)?.use {
            ExifInterface(it)
        }
        val orientation = exif?.getAttributeInt(
            ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL,
        ) ?: ExifInterface.ORIENTATION_NORMAL
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
        }
        if (!matrix.isIdentity) {
            val rotated = Bitmap.createBitmap(
                bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true,
            )
            if (rotated !== bitmap) bitmap.recycle()
            bitmap = rotated
        }
    }
    val longest = maxOf(bitmap.width, bitmap.height)
    if (longest > maxDimension) {
        val scale = maxDimension.toFloat() / longest
        val scaled = Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1),
            true,
        )
        if (scaled !== bitmap) bitmap.recycle()
        bitmap = scaled
    }
    return bitmap
}

/**
 * Copy (and optionally compress) one picked item into app-private
 * cache and validate it against the remote limits. Rejections carry
 * a user-facing reason; nothing is uploaded here.
 */
suspend fun prepareRemoteAttachment(
    context: Context,
    uri: Uri,
    compressImages: Boolean,
    existingCount: Int,
    existingTotalBytes: Long,
    isEn: Boolean,
    channel: RemoteAttachmentChannel = RemoteAttachmentChannel.RELAY,
): Result<RemoteAttachmentDraft> = withContext(Dispatchers.IO) {
    runCatching {
        val (queriedName, queriedSize) = queryDisplayNameAndSize(context, uri)
        val rawName = (queriedName
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: "attachment").take(120)
        val resolverMime = context.contentResolver.getType(uri)?.lowercase()
        val isImage = resolverMime?.startsWith("image/") == true ||
            remoteAttachmentMime(rawName)?.startsWith("image/") == true

        val dir = File(context.cacheDir, "remote-attachments").apply { mkdirs() }
        val uploadId = UUID.randomUUID().toString()
        var name = rawName
        var compressed = false
        val dest: File

        // Image bounds first: compression can rescue an over-limit
        // original, so decide before the size rejection.
        var boundsWidth = 0
        var boundsHeight = 0
        if (isImage) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            runCatching {
                context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, bounds)
                }
            }
            boundsWidth = bounds.outWidth
            boundsHeight = bounds.outHeight
        }
        val originalSize = if (queriedSize > 0) queriedSize else -1L
        val wantCompress = isImage && compressImages &&
            (remoteImageNeedsCompression(
                rawName,
                if (originalSize > 0) originalSize else Long.MAX_VALUE,
                boundsWidth, boundsHeight, compressEnabled = true,
            ) || remoteAttachmentMime(rawName) == null)

        if (wantCompress) {
            val bitmap = decodeSampledBitmap(
                context, uri, RemoteAttachmentLimits.COMPRESS_MAX_DIMENSION,
            ) ?: throw IllegalStateException(
                if (isEn) "Could not decode image: $rawName"
                else "图片解码失败，无法压缩：$rawName",
            )
            name = rawName.substringBeforeLast('.', rawName) + ".jpg"
            dest = File(dir, "$uploadId.jpg")
            try {
                FileOutputStream(dest).use { out ->
                    check(bitmap.compress(Bitmap.CompressFormat.JPEG, 82, out)) {
                        "图片压缩失败：$rawName"
                    }
                }
            } finally {
                bitmap.recycle()
            }
            compressed = true
        } else {
            // Fast rejection when the provider reports a size.
            if (originalSize > 0) {
                remoteAttachmentRejection(
                    rawName, originalSize, existingCount, existingTotalBytes,
                    isEn, channel,
                )?.let { throw IllegalStateException(it) }
            } else if (remoteAttachmentMime(rawName) == null) {
                throw IllegalStateException(
                    remoteAttachmentRejection(
                        rawName, 1, existingCount, existingTotalBytes,
                        isEn, channel,
                    ) ?: "不支持的附件类型：$rawName",
                )
            }
            val ext = rawName.substringAfterLast('.', "bin").lowercase()
                .filter { it.isLetterOrDigit() }.take(8).ifEmpty { "bin" }
            dest = File(dir, "$uploadId.$ext")
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException(
                    if (isEn) "Could not read file: $rawName"
                    else "无法读取所选文件：$rawName",
                )
            var copied = 0L
            try {
                input.use { ins ->
                    dest.outputStream().use { out ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val n = ins.read(buffer)
                            if (n < 0) break
                            copied += n
                            val maxSingle =
                                RemoteAttachmentLimits.maxSingleBytes(channel)
                            if (maxSingle != null && copied > maxSingle) {
                                throw IllegalStateException(
                                    if (isEn) {
                                        "Over the relay 50MB per-file limit: $rawName " +
                                            "(switch to LAN direct — no size limit)"
                                    } else {
                                        "附件超过中继单文件 50MB 上限：$rawName" +
                                            "（大图可开启「大图压缩」，或切到局域网直连发送）"
                                    },
                                )
                            }
                            out.write(buffer, 0, n)
                        }
                    }
                }
            } catch (e: Exception) {
                dest.delete()
                throw e
            }
        }

        val size = dest.length()
        remoteAttachmentRejection(
            name, size, existingCount, existingTotalBytes, isEn, channel,
        )?.let {
            dest.delete()
            throw IllegalStateException(it)
        }
        val mime = remoteAttachmentMime(name)
            ?: run {
                dest.delete()
                throw IllegalStateException("不支持的附件类型：$name")
            }
        RemoteAttachmentDraft(
            uploadId = uploadId,
            name = name,
            mimeType = mime,
            kind = remoteAttachmentKind(mime),
            sizeBytes = size,
            sha256 = sha256Hex(dest),
            localPath = dest.absolutePath,
            originalSizeBytes = if (originalSize > 0) originalSize else size,
            compressed = compressed,
        )
    }
}

private fun formatRemoteBytes(bytes: Long): String = when {
    bytes < 1024 -> "${bytes}B"
    bytes < 1024 * 1024 -> "%.1fKB".format(bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> "%.1fMB".format(bytes / 1024.0 / 1024.0)
    else -> "%.2fGB".format(bytes / 1024.0 / 1024.0 / 1024.0)
}

/**
 * Attachment entry + tray for remote composers: album/file pickers,
 * preview chips with removal, 大图压缩 toggle, limits hint and
 * upload progress. Sending is owned by each composer.
 */
@Composable
fun RemoteAttachmentTray(
    state: RemoteAttachmentDraftState,
    isEn: Boolean,
    enabled: Boolean,
    onShowMessage: (String) -> Unit,
    onRemoveDraft: (RemoteAttachmentDraft) -> Unit = {},
    transport: String = "relay",
) {
    val channel = RemoteAttachmentChannel.fromTransport(transport)
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showPickerChoice by remember { mutableStateOf(false) }
    // Persistent inline rejection reason: a snackbar alone can be
    // missed (or queued behind another message), and an over-limit
    // pick must always explain itself next to the attachment entry.
    var intakeError by remember { mutableStateOf<String?>(null) }

    fun intake(uris: List<Uri>) {
        if (uris.isEmpty()) return
        scope.launch {
            state.preparing = true
            intakeError = null
            try {
                for (uri in uris) {
                    val result = prepareRemoteAttachment(
                        context = context,
                        uri = uri,
                        compressImages = state.compressImages,
                        existingCount = state.drafts.size,
                        existingTotalBytes = state.totalBytes,
                        isEn = isEn,
                        channel = channel,
                    )
                    result
                        .onSuccess { state.add(it) }
                        .onFailure {
                            val reason = it.message
                                ?: AppLang.bi(isEn, "附件读取失败", "Attachment failed")
                            intakeError = reason
                            onShowMessage(reason)
                        }
                }
            } finally {
                state.preparing = false
            }
        }
    }

    val photoLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(
            RemoteAttachmentLimits.MAX_COUNT,
        ),
    ) { uris -> intake(uris) }
    val fileLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris -> intake(uris) }

    if (showPickerChoice) {
        AlertDialog(
            onDismissRequest = { showPickerChoice = false },
            title = { Text(AppLang.bi(isEn, "添加附件", "Add attachment")) },
            text = {
                Column {
                    Text(
                        if (channel == RemoteAttachmentChannel.LAN) {
                            AppLang.bi(
                                isEn,
                                "当前局域网直连：最多 ${RemoteAttachmentLimits.MAX_COUNT} 个，" +
                                    "单文件与总大小不限制（大文件传输可能耗时）。" +
                                    "经绑定设备加密通道分片传到 Mac 后随消息发出；" +
                                    "可执行文件/脚本/安装包会被拒绝。",
                                "LAN direct: up to ${RemoteAttachmentLimits.MAX_COUNT} files, " +
                                    "no per-file or total size limit (large files may " +
                                    "take a while). Sent to the Mac over the bound-device " +
                                    "encrypted channel; executables/scripts are refused.",
                            )
                        } else {
                            AppLang.bi(
                                isEn,
                                "当前公网中继：最多 ${RemoteAttachmentLimits.MAX_COUNT} 个，" +
                                    "单文件 ≤50MB、总计 ≤100MB；切到局域网直连则不限制大小。" +
                                    "经绑定设备加密通道分片传到 Mac 后随消息发出；" +
                                    "可执行文件/脚本/安装包会被拒绝。",
                                "Relay: up to ${RemoteAttachmentLimits.MAX_COUNT} files, " +
                                    "≤50MB each, ≤100MB total; LAN direct has no size " +
                                    "limit. Sent to the Mac over the bound-device " +
                                    "encrypted channel; executables/scripts are refused.",
                            )
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                AppLang.bi(isEn, "大图压缩", "Compress large images"),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                AppLang.bi(
                                    isEn,
                                    if (channel == RemoteAttachmentChannel.LAN) {
                                        "长边缩到 2048px、JPEG 82；关则发原图（局域网不限制大小）"
                                    } else {
                                        "长边缩到 2048px、JPEG 82；关则发原图（中继单文件 ≤50MB）"
                                    },
                                    if (channel == RemoteAttachmentChannel.LAN) {
                                        "Max 2048px, JPEG 82; off sends originals (no LAN size limit)"
                                    } else {
                                        "Max 2048px, JPEG 82; off sends originals (relay 50MB cap)"
                                    },
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = state.compressImages,
                            onCheckedChange = { state.compressImages = it },
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showPickerChoice = false
                        photoLauncher.launch(
                            PickVisualMediaRequest(
                                ActivityResultContracts.PickVisualMedia.ImageOnly,
                            ),
                        )
                    },
                ) { Text(AppLang.bi(isEn, "相册选图", "Photos")) }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { showPickerChoice = false }) {
                        Text(AppLang.bi(isEn, "取消", "Cancel"))
                    }
                    TextButton(
                        onClick = {
                            showPickerChoice = false
                            fileLauncher.launch(
                                REMOTE_ATTACHMENT_TYPES.values.distinct()
                                    .toTypedArray(),
                            )
                        },
                    ) { Text(AppLang.bi(isEn, "选择文件", "Files")) }
                }
            },
        )
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        if (state.drafts.isNotEmpty()) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 6.dp),
            ) {
                state.drafts.forEach { draft ->
                    RemoteAttachmentChip(
                        draft = draft,
                        isEn = isEn,
                        enabled = enabled,
                        onRemove = {
                            onRemoveDraft(draft)
                            state.remove(draft)
                        },
                    )
                }
            }
        }
        intakeError?.let { reason ->
            Text(
                reason,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
            )
        }
        remoteLargeFileHint(state.totalBytes, channel, isEn)?.let { hint ->
            Text(
                hint,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
            )
        }
        state.progress?.let { progress ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            ) {
                LinearProgressIndicator(
                    progress = { progress.fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    AppLang.bi(
                        isEn,
                        "正在加密传输附件 ${progress.fileIndex + 1}/${progress.fileCount}" +
                            "「${progress.fileName}」" +
                            " ${formatRemoteBytes(progress.sentBytes)}/" +
                            formatRemoteBytes(progress.totalBytes),
                        "Uploading attachment ${progress.fileIndex + 1}/" +
                            "${progress.fileCount} ${progress.fileName} " +
                            "${formatRemoteBytes(progress.sentBytes)}/" +
                            formatRemoteBytes(progress.totalBytes),
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp),
        ) {
            TextButton(
                onClick = { showPickerChoice = true },
                enabled = enabled && !state.preparing &&
                    state.drafts.size < RemoteAttachmentLimits.MAX_COUNT,
            ) {
                Icon(
                    Icons.Default.AttachFile,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    when {
                        state.preparing ->
                            AppLang.bi(isEn, "处理附件中…", "Preparing…")
                        state.drafts.isEmpty() ->
                            AppLang.bi(isEn, "照片/附件", "Photo / file")
                        else -> AppLang.bi(
                            isEn,
                            "附件 ${state.drafts.size}/${RemoteAttachmentLimits.MAX_COUNT}" +
                                " · ${formatRemoteBytes(state.totalBytes)}",
                            "Files ${state.drafts.size}/" +
                                "${RemoteAttachmentLimits.MAX_COUNT} · " +
                                formatRemoteBytes(state.totalBytes),
                        )
                    },
                )
            }
            if (state.drafts.any { it.kind == "image" }) {
                Text(
                    if (state.compressImages) {
                        AppLang.bi(isEn, "大图压缩开", "Compression on")
                    } else {
                        AppLang.bi(isEn, "原图", "Originals")
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun RemoteAttachmentChip(
    draft: RemoteAttachmentDraft,
    isEn: Boolean,
    enabled: Boolean,
    onRemove: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.border(
            0.5.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp),
        ),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 6.dp, end = 2.dp, top = 6.dp, bottom = 6.dp),
        ) {
            val thumbnail = remember(draft.localPath) {
                if (draft.kind != "image") {
                    null
                } else {
                    runCatching {
                        val bounds = BitmapFactory.Options()
                            .apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(draft.localPath, bounds)
                        var sample = 1
                        while (maxOf(bounds.outWidth, bounds.outHeight) /
                            (sample * 2) >= 160
                        ) {
                            sample *= 2
                        }
                        BitmapFactory.decodeFile(
                            draft.localPath,
                            BitmapFactory.Options().apply { inSampleSize = sample },
                        )
                    }.getOrNull()
                }
            }
            if (thumbnail != null) {
                Image(
                    bitmap = thumbnail.asImageBitmap(),
                    contentDescription = draft.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(8.dp)),
                )
            } else {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surface),
                ) {
                    Icon(
                        Icons.Default.AttachFile,
                        contentDescription = draft.name,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.width(110.dp)) {
                Text(
                    draft.name,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    formatRemoteBytes(draft.sizeBytes) +
                        if (draft.compressed) {
                            AppLang.bi(
                                isEn,
                                " · 已压缩（原 ${formatRemoteBytes(draft.originalSizeBytes)}）",
                                " · compressed",
                            )
                        } else {
                            ""
                        },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(
                onClick = onRemove,
                enabled = enabled,
                modifier = Modifier.size(32.dp),
            ) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(20.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surface),
                ) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = AppLang.bi(isEn, "移除附件", "Remove"),
                        modifier = Modifier.size(14.dp),
                    )
                }
            }
        }
    }
}
