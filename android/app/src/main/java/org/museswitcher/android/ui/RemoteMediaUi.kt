package org.museswitcher.android.ui

import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.museswitcher.android.data.remote.RemoteController
import org.museswitcher.android.data.remote.RemoteGroupFile
import org.museswitcher.android.data.remote.sanitizeMediaFileName

/**
 * 1.13.11 media preview/download UI for remote group/direct files.
 * Bodies are pulled chunk-by-chunk over the bound-device E2E
 * channel (see RemoteController.downloadMedia) with progress,
 * resume and explicit failure + retry; images/videos save to the
 * gallery, other files to Downloads.
 */

/** Save a local file to gallery (image/video) or Downloads (file).
 *  Returns a user-facing destination label. Throws on failure. */
fun saveMediaFileToGalleryOrDownloads(
    context: Context,
    source: File,
    rawName: String,
    mimeType: String,
    kind: String,
    isEn: Boolean,
): String {
    val name = sanitizeMediaFileName(rawName)
    val mime = mimeType.ifBlank { "application/octet-stream" }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val (collection, relative) = when (kind) {
            "image" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to
                Environment.DIRECTORY_PICTURES + "/MuseMux"
            "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to
                Environment.DIRECTORY_MOVIES + "/MuseMux"
            else -> MediaStore.Downloads.EXTERNAL_CONTENT_URI to
                Environment.DIRECTORY_DOWNLOADS + "/MuseMux"
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relative)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(collection, values)
            ?: throw IllegalStateException(
                AppLang.bi(isEn, "无法创建相册/下载文件", "Cannot create gallery/download entry"),
            )
        try {
            context.contentResolver.openOutputStream(uri)?.use { out ->
                source.inputStream().use { it.copyTo(out) }
            } ?: throw IllegalStateException(
                AppLang.bi(isEn, "无法写入目标文件", "Cannot write destination"),
            )
            val done = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            context.contentResolver.update(uri, done, null, null)
        } catch (e: Exception) {
            runCatching { context.contentResolver.delete(uri, null, null) }
            throw e
        }
        return when (kind) {
            "image", "video" -> AppLang.bi(isEn, "已保存到相册（MuseMux）", "Saved to gallery (MuseMux)")
            else -> AppLang.bi(isEn, "已保存到下载目录（MuseMux）", "Saved to Downloads (MuseMux)")
        }
    }
    @Suppress("DEPRECATION")
    val dir = Environment.getExternalStoragePublicDirectory(
        when (kind) {
            "image" -> Environment.DIRECTORY_PICTURES
            "video" -> Environment.DIRECTORY_MOVIES
            else -> Environment.DIRECTORY_DOWNLOADS
        },
    )
    val destDir = File(dir, "MuseMux").apply { mkdirs() }
    var dest = File(destDir, name)
    var n = 1
    while (dest.exists()) {
        val stem = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        dest = File(destDir, if (ext.isEmpty()) "$stem-$n" else "$stem-$n.$ext")
        n++
    }
    source.inputStream().use { input ->
        dest.outputStream().use { input.copyTo(it) }
    }
    MediaScannerConnection.scanFile(
        context, arrayOf(dest.absolutePath), arrayOf(mime), null,
    )
    return when (kind) {
        "image", "video" -> AppLang.bi(isEn, "已保存到相册（MuseMux）", "Saved to gallery (MuseMux)")
        else -> AppLang.bi(isEn, "已保存到下载目录（MuseMux）", "Saved to Downloads (MuseMux)")
    }
}

private fun decodeSampledBitmap(file: File, maxDim: Int = 1600): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    if (bounds.outWidth <= 0) return null
    var sample = 1
    while (bounds.outWidth / sample > maxDim ||
        bounds.outHeight / sample > maxDim
    ) {
        sample *= 2
    }
    return BitmapFactory.decodeFile(
        file.absolutePath,
        BitmapFactory.Options().apply { inSampleSize = sample },
    )
}

/** Full-screen image with pinch zoom + save-original button. */
@Composable
fun LocalImagePreviewDialog(
    file: File,
    name: String,
    mimeType: String,
    isEn: Boolean,
    onDismiss: () -> Unit,
    onShowMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val bitmap = remember(file.absolutePath) { decodeSampledBitmap(file, 2400) }
    var scale by remember { mutableStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 220.dp, max = 540.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .pointerInput(Unit) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                scale = (scale * zoom).coerceIn(1f, 6f)
                                offset = if (scale <= 1f) {
                                    Offset.Zero
                                } else {
                                    offset + pan
                                }
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = null,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    scaleX = scale
                                    scaleY = scale
                                    translationX = offset.x
                                    translationY = offset.y
                                },
                        )
                    } else {
                        Text(
                            AppLang.bi(isEn, "图片解码失败", "Image decode failed"),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    AppLang.bi(isEn, "双指缩放查看原图", "Pinch to zoom"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Button(
                        onClick = {
                            scope.launch {
                                runCatching {
                                    withContext(Dispatchers.IO) {
                                        saveMediaFileToGalleryOrDownloads(
                                            context, file, name,
                                            mimeType, "image", isEn,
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
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(AppLang.bi(isEn, "保存原图到相册", "Save original"))
                    }
                    OutlinedButton(onClick = onDismiss) {
                        Text(AppLang.bi(isEn, "关闭", "Close"))
                    }
                }
            }
        }
    }
}

/** Video player dialog (downloaded file) + save button. */
@Composable
fun LocalVideoPreviewDialog(
    file: File,
    name: String,
    mimeType: String,
    isEn: Boolean,
    onDismiss: () -> Unit,
    onShowMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                AndroidView(
                    factory = { ctx ->
                        VideoView(ctx).apply {
                            setVideoPath(file.absolutePath)
                            setMediaController(
                                MediaController(ctx).also {
                                    it.setAnchorView(this)
                                },
                            )
                            setOnPreparedListener { it.start() }
                            setOnErrorListener { _, _, _ ->
                                onShowMessage(
                                    AppLang.bi(
                                        isEn,
                                        "视频播放失败（编码可能不受支持），可保存到相册用其他播放器打开",
                                        "Playback failed (unsupported codec); save it and open elsewhere",
                                    ),
                                )
                                true
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 220.dp, max = 480.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    name,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(10.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Button(
                        onClick = {
                            scope.launch {
                                runCatching {
                                    withContext(Dispatchers.IO) {
                                        saveMediaFileToGalleryOrDownloads(
                                            context, file, name,
                                            mimeType, "video", isEn,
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
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(AppLang.bi(isEn, "保存到相册", "Save to gallery"))
                    }
                    OutlinedButton(onClick = onDismiss) {
                        Text(AppLang.bi(isEn, "关闭", "Close"))
                    }
                }
            }
        }
    }
}

@Composable
fun RemoteMediaFileCard(
    file: RemoteGroupFile,
    controller: RemoteController,
    isEn: Boolean,
    onPreviewImage: (String) -> Unit,
    onShowMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember(file.mediaKey) { mutableStateOf(false) }
    var progress by remember(file.mediaKey) {
        mutableStateOf<Pair<Long, Long>?>(null)
    }
    var error by remember(file.mediaKey) { mutableStateOf<String?>(null) }
    var downloaded by remember(file.mediaKey) {
        mutableStateOf<RemoteController.DownloadedMedia?>(null)
    }
    var showImage by remember(file.mediaKey) { mutableStateOf(false) }
    var showVideo by remember(file.mediaKey) { mutableStateOf(false) }

    fun ensureDownloaded(
        then: (RemoteController.DownloadedMedia) -> Unit,
    ) {
        downloaded?.let { then(it); return }
        if (busy) return
        busy = true
        error = null
        scope.launch {
            runCatching {
                controller.downloadMedia(file) { done, total ->
                    progress = done to total
                }
            }.onSuccess { media ->
                downloaded = media
                busy = false
                progress = null
                then(media)
            }.onFailure { e ->
                busy = false
                error = e.message ?: AppLang.bi(isEn, "下载失败", "Download failed")
            }
        }
    }

    fun saveDownloaded() {
        ensureDownloaded { media ->
            scope.launch {
                runCatching {
                    withContext(Dispatchers.IO) {
                        saveMediaFileToGalleryOrDownloads(
                            context, media.file, media.name,
                            media.mimeType, media.kind, isEn,
                        )
                    }
                }.onSuccess { onShowMessage(it) }
                    .onFailure {
                        error = AppLang.bi(isEn, "保存失败：", "Save failed: ") +
                            (it.message ?: "")
                    }
            }
        }
    }

    val kindLabel = when (file.kind) {
        "image" -> AppLang.bi(isEn, "图片", "Image")
        "video" -> AppLang.bi(isEn, "视频", "Video")
        else -> AppLang.bi(isEn, "文件", "File")
    }
    val sizeText = if (file.sizeBytes > 0) {
        " · " + RemoteController.formatBytes(file.sizeBytes)
    } else {
        ""
    }

    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            // Inline small image: instant thumb, tap to preview.
            val inline = file.imageDataUrl
            val localBitmap = remember(downloaded?.file?.absolutePath) {
                downloaded?.takeIf { it.kind == "image" }
                    ?.let { decodeSampledBitmap(it.file, 800) }
            }
            if (file.kind == "image" && localBitmap != null) {
                Image(
                    bitmap = localBitmap.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .widthIn(max = 260.dp)
                        .heightIn(min = 90.dp, max = 300.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { showImage = true },
                )
                Spacer(Modifier.height(6.dp))
            } else if (file.kind == "image" && inline != null) {
                RemoteInlineImageThumb(
                    src = inline,
                    onClick = {
                        // Prefer the original once downloaded.
                        if (downloaded != null) {
                            showImage = true
                        } else {
                            onPreviewImage(inline)
                        }
                    },
                )
                Spacer(Modifier.height(6.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "$kindLabel · " +
                        file.name.ifBlank { kindLabel } + sizeText,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            when {
                !file.saveError.isNullOrBlank() -> Text(
                    AppLang.bi(isEn, "本体取回失败：", "Body unavailable: ") +
                        file.saveError,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
                busy -> {
                    val p = progress
                    Spacer(Modifier.height(6.dp))
                    if (p != null && p.second > 0) {
                        LinearProgressIndicator(
                            progress = {
                                (p.first.toFloat() / p.second).coerceIn(0f, 1f)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            AppLang.bi(isEn, "下载中 ", "Downloading ") +
                                "${RemoteController.formatBytes(p.first)} / " +
                                "${RemoteController.formatBytes(p.second)}" +
                                "（${(p.first * 100 / p.second)}%）",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 2.dp,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                AppLang.bi(isEn, "正在向 Mac 请求文件…", "Requesting from Mac…"),
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                }
                error != null -> {
                    Text(
                        error!!,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    TextButton(onClick = { saveDownloaded() }) {
                        Text(AppLang.bi(isEn, "重试（断点续传）", "Retry (resume)"))
                    }
                }
                file.hasDownloadRef -> {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        when (file.kind) {
                            "image" -> {
                                TextButton(onClick = {
                                    ensureDownloaded { showImage = true }
                                }) {
                                    Text(
                                        if (downloaded != null) {
                                            AppLang.bi(isEn, "查看原图", "View original")
                                        } else {
                                            AppLang.bi(isEn, "加载原图", "Load original")
                                        },
                                    )
                                }
                                TextButton(onClick = { saveDownloaded() }) {
                                    Text(AppLang.bi(isEn, "保存到相册", "Save"))
                                }
                            }
                            "video" -> {
                                TextButton(onClick = {
                                    ensureDownloaded { showVideo = true }
                                }) {
                                    Text(
                                        if (downloaded != null) {
                                            AppLang.bi(isEn, "播放", "Play")
                                        } else {
                                            AppLang.bi(isEn, "下载并播放", "Download & play")
                                        },
                                    )
                                }
                                TextButton(onClick = { saveDownloaded() }) {
                                    Text(AppLang.bi(isEn, "保存到相册", "Save"))
                                }
                            }
                            else -> {
                                TextButton(onClick = { saveDownloaded() }) {
                                    androidx.compose.material3.Icon(
                                        Icons.Default.Download,
                                        contentDescription = null,
                                        modifier = Modifier.size(15.dp),
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        AppLang.bi(
                                            isEn,
                                            "下载保存到下载目录",
                                            "Download to Downloads",
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
                file.url != null -> {
                    TextButton(onClick = {
                        downloadMediaUrl(
                            context, file.url,
                            sanitizeMediaFileName(
                                file.name.ifBlank { "musemux-file" },
                            ),
                        )
                        onShowMessage(
                            AppLang.bi(isEn, "已开始下载", "Download started"),
                        )
                    }) {
                        Text(AppLang.bi(isEn, "用链接下载", "Download via link"))
                    }
                }
                else -> Text(
                    AppLang.bi(
                        isEn,
                        "仅在 Mac 上（Mac 升级到 1.13.11 后可在此下载）",
                        "On Mac only (upgrade Mac to 1.13.11 to download here)",
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (showImage) {
        downloaded?.let { media ->
            LocalImagePreviewDialog(
                file = media.file,
                name = media.name,
                mimeType = media.mimeType,
                isEn = isEn,
                onDismiss = { showImage = false },
                onShowMessage = onShowMessage,
            )
        }
    }
    if (showVideo) {
        downloaded?.let { media ->
            LocalVideoPreviewDialog(
                file = media.file,
                name = media.name,
                mimeType = media.mimeType,
                isEn = isEn,
                onDismiss = { showVideo = false },
                onShowMessage = onShowMessage,
            )
        }
    }
}

private fun downloadMediaUrl(context: Context, url: String, fileName: String) {
    runCatching {
        val request = DownloadManager.Request(Uri.parse(url))
            .setTitle(fileName)
            .setNotificationVisibility(
                DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED,
            )
            .setDestinationInExternalPublicDir(
                Environment.DIRECTORY_DOWNLOADS, fileName,
            )
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE)
            as DownloadManager
        manager.enqueue(request)
    }.onFailure {
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}

/** Inline (small) image thumb from a data: URL. */
@Composable
fun RemoteInlineImageThumb(src: String, onClick: () -> Unit) {
    val bitmap = remember(src) {
        runCatching {
            val b64 = src.substringAfter("base64,", "")
            if (b64.isEmpty() || b64.length > 6_000_000) {
                null
            } else {
                val bytes = android.util.Base64.decode(
                    b64, android.util.Base64.DEFAULT,
                )
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        }.getOrNull()
    }
    Box(
        modifier = Modifier
            .widthIn(max = 260.dp)
            .heightIn(min = 90.dp, max = 300.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surface)
            .clickable { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .widthIn(max = 260.dp)
                    .heightIn(max = 300.dp),
            )
        } else {
            Text(
                "🖼",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
