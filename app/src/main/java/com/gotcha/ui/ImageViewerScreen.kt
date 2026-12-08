package com.gotcha.ui

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.gotcha.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Full-screen viewer for an image shown in the chat.
 *
 * Pinch to zoom, double-tap to toggle between fit and 2x, drag to pan when
 * zoomed in. Two actions: **Save** writes a copy to the public Downloads folder
 * (so it appears in Files/Downloads and the gallery), **Share** opens the system
 * share sheet.
 *
 * The original always stays where it is — in the chat's assets — so saving is a
 * copy, never a move, and the chat keeps showing the image afterwards.
 */
@Composable
fun ImageViewerScreen(imageBase64: String, name: String, sourcePath: String?, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var status by remember { mutableStateOf<String?>(null) }

    // Decoded once: this is a big bitmap and recomposition happens on every
    // gesture frame.
    val bytes = remember(imageBase64) {
        runCatching { android.util.Base64.decode(imageBase64, android.util.Base64.DEFAULT) }.getOrNull()
    }
    val bitmap = remember(bytes) {
        bytes?.let { runCatching { BitmapFactory.decodeByteArray(it, 0, it.size) }.getOrNull() }
    }

    BackHandler { onClose() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            // Takes every touch, so none reaches the chat underneath even when
            // there is no image to catch it.
            .pointerInput(Unit) { detectTapGestures { } }
            .systemBarsPadding()
    ) {
        if (bitmap == null) {
            Text(
                text = stringResource(R.string.image_viewer_unreadable),
                color = Color.White,
                modifier = Modifier.align(Alignment.Center)
            )
        } else {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = name,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer(
                        scaleX = scale,
                        scaleY = scale,
                        translationX = offset.x,
                        translationY = offset.y
                    )
                    .pointerInput(Unit) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            // Clamp so the image cannot be shrunk into nothing or
                            // lost off-screen at extreme zoom.
                            scale = (scale * zoom).coerceIn(1f, 6f)
                            offset = if (scale <= 1f) Offset.Zero else offset + pan
                        }
                    }
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onDoubleTap = {
                                if (scale > 1f) {
                                    scale = 1f
                                    offset = Offset.Zero
                                } else {
                                    scale = 2f
                                }
                            }
                        )
                    }
            )
        }

        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.55f))
                .padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextButton(onClick = onClose) {
                Text(stringResource(R.string.image_viewer_close), color = Color.White)
            }
            // Nothing to save or share when the image could not be read.
            val usable = bitmap != null
            TextButton(
                enabled = usable,
                onClick = {
                    scope.launch {
                        status = withContext(Dispatchers.IO) {
                            shareableImage(bytes, name, sourcePath)?.let { saveToDownloads(context, it) }
                                ?: UNREADABLE
                        }
                    }
                }
            ) {
                Text(stringResource(R.string.image_viewer_save), color = if (usable) Color.White else Color.Gray)
            }
            TextButton(
                enabled = usable,
                onClick = {
                    scope.launch {
                        val image = withContext(Dispatchers.IO) { shareableImage(bytes, name, sourcePath) }
                        status = image?.let { share(context, it) } ?: UNREADABLE
                    }
                }
            ) {
                Text(stringResource(R.string.image_viewer_share), color = if (usable) Color.White else Color.Gray)
            }
        }

        status?.let { message ->
            Text(
                text = message,
                color = Color.White,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.6f))
                    .padding(12.dp)
            )
        }
    }
}

/**
 * Copy the image into the public Downloads folder and return a short status.
 *
 * Uses MediaStore on API 29+ so no storage permission is needed; the file lands
 * in Downloads and is visible in Files and in gallery apps.
 */
internal fun saveToDownloads(context: Context, image: ShareableImage): String {
    return try {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, image.name)
            put(MediaStore.Downloads.MIME_TYPE, image.type.mime)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: return "Could not save — storage is unavailable."
        resolver.openOutputStream(uri)?.use { out -> out.write(image.bytes) }
            ?: return "Could not save — storage is unavailable."
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        }
        "Saved to Downloads/${image.name}"
    } catch (e: Exception) {
        "Could not save: ${e.message ?: e::class.simpleName}"
    }
}

/**
 * Open the system share sheet.
 *
 * Shares go through the app's FileProvider, which needs a real file, so the
 * bytes are written to cache first. A generated image already lives in the
 * chat's assets, but a *user-sent* one only exists as base64 in the message —
 * one code path that works for both is cheaper than two.
 */
internal suspend fun share(context: Context, image: ShareableImage): String? {
    return withContext(Dispatchers.IO) {
        try {
            val file = File(File(context.cacheDir, "shared"), image.name).apply {
                parentFile?.mkdirs()
                writeBytes(image.bytes)
            }
            val uri = androidx.core.content.FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )
            val send = Intent(Intent.ACTION_SEND).apply {
                type = image.type.mime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(
                Intent.createChooser(send, image.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            null
        } catch (e: Exception) {
            // A share sheet that silently does nothing is the worst outcome:
            // tell the user, and keep the file in the chat so nothing is lost.
            "Could not share: ${e.message ?: e::class.simpleName}"
        }
    }
}

private const val UNREADABLE = "Could not read this image."

/** An image as the viewer opened it: the bubble's preview, its label and the original file, if any. */
internal data class ViewedImage(val base64: String, val name: String, val path: String?)

/** What Save and Share hand over: the bytes, a name whose extension matches them, and their type. */
internal class ShareableImage(val bytes: ByteArray, val name: String, val type: ImageType)

internal enum class ImageType(val mime: String, val extension: String) {
    PNG("image/png", "png"),
    JPEG("image/jpeg", "jpg"),
    WEBP("image/webp", "webp"),
    GIF("image/gif", "gif")
}

/**
 * The image Save and Share should hand over: the original file when it is still
 * there (a generated image), else the preview bytes. Either way the type comes
 * from the bytes, never from the name: the preview is a JPEG whatever its label.
 */
internal fun shareableImage(previewBytes: ByteArray?, name: String, sourcePath: String?): ShareableImage? {
    val original = sourcePath?.let(::File)?.takeIf { it.isFile }
    val bytes = original?.let { runCatching { it.readBytes() }.getOrNull() } ?: previewBytes
    if (bytes == null || bytes.isEmpty()) return null
    val type = imageTypeOf(bytes)
    return ShareableImage(bytes, withExtension(original?.name ?: name, type), type)
}

/** The format the bytes are in, read from their signature; JPEG when unrecognised. */
internal fun imageTypeOf(bytes: ByteArray): ImageType {
    fun at(offset: Int, vararg expected: Int) =
        bytes.size >= offset + expected.size &&
            expected.indices.all { bytes[offset + it].toInt() and 0xFF == expected[it] }
    return when {
        at(0, 0x89, 0x50, 0x4E, 0x47) -> ImageType.PNG
        at(0, 0xFF, 0xD8, 0xFF) -> ImageType.JPEG
        at(0, 0x52, 0x49, 0x46, 0x46) && at(8, 0x57, 0x45, 0x42, 0x50) -> ImageType.WEBP
        at(0, 0x47, 0x49, 0x46, 0x38) -> ImageType.GIF
        else -> ImageType.JPEG
    }
}

/** [name] with an extension for [type]: an image extension is replaced, anything else is kept. */
internal fun withExtension(name: String, type: ImageType): String {
    val ext = name.substringAfterLast('.', "").lowercase()
    val base = if (ext in IMAGE_EXTENSIONS) name.substringBeforeLast('.') else name
    return "$base.${type.extension}"
}

private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp", "gif")
