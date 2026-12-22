package org.echolinux.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun decodePhoto(bytes: ByteArray): Bitmap {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    val w = options.outWidth
    val h = options.outHeight
    require(w in 1..32768 && h in 1..32768 && w.toLong() * h <= 100000000)
    while (maxOf(w, h) / options.inSampleSize.coerceAtLeast(1) > 2048) {
        options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
    }
    options.inJustDecodeBounds = false
    val bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
    val exif = runCatching { ExifInterface(bytes.inputStream()) }.getOrNull() ?: return bitmap
    if (!exif.isFlipped && exif.rotationDegrees == 0) return bitmap
    val rotated =
        Bitmap.createBitmap(
            bitmap,
            0,
            0,
            bitmap.width,
            bitmap.height,
            Matrix().apply {
                if (exif.isFlipped) postScale(-1f, 1f)
                postRotate(exif.rotationDegrees.toFloat())
            },
            true,
        )
    if (rotated !== bitmap) bitmap.recycle()
    return rotated
}

internal fun encodePostPhoto(bytes: ByteArray): Pair<ByteArray, String> {
    val decoded = decodePhoto(bytes)
    val maxSide = 1600
    val mainBitmap =
        if (maxOf(decoded.width, decoded.height) > maxSide) {
            val scale = maxSide.toFloat() / maxOf(decoded.width, decoded.height).toFloat()
            Bitmap.createScaledBitmap(
                decoded,
                (decoded.width * scale).toInt().coerceAtLeast(1),
                (decoded.height * scale).toInt().coerceAtLeast(1),
                true,
            )
        } else decoded
    val photoOut = java.io.ByteArrayOutputStream()
    mainBitmap.compress(Bitmap.CompressFormat.JPEG, 82, photoOut)
    val thumbMax = 420
    val thumbBitmap =
        if (maxOf(mainBitmap.width, mainBitmap.height) > thumbMax) {
            val scale = thumbMax.toFloat() / maxOf(mainBitmap.width, mainBitmap.height).toFloat()
            Bitmap.createScaledBitmap(
                mainBitmap,
                (mainBitmap.width * scale).toInt().coerceAtLeast(1),
                (mainBitmap.height * scale).toInt().coerceAtLeast(1),
                true,
            )
        } else mainBitmap
    val thumbOut = java.io.ByteArrayOutputStream()
    var quality = 72
    var thumbUri = ""
    while (quality >= 30) {
        thumbOut.reset()
        thumbBitmap.compress(Bitmap.CompressFormat.JPEG, quality, thumbOut)
        val candidate = "data:image/jpeg;base64," + thumbOut.toByteArray().b64()
        if (Posts.validThumb(candidate)) {
            thumbUri = candidate
            break
        }
        quality -= 15
    }
    if (thumbBitmap !== mainBitmap) thumbBitmap.recycle()
    if (mainBitmap !== decoded) mainBitmap.recycle()
    decoded.recycle()
    val jpeg = photoOut.toByteArray()
    require(jpeg.isNotEmpty() && jpeg.size <= Blobs.LIMIT)
    return jpeg to thumbUri
}

internal fun decodeDataUri(dataUri: String): Bitmap? {
    val prefix = "data:image/jpeg;base64,"
    if (!dataUri.startsWith(prefix)) return null
    return runCatching {
            val raw = dataUri.substring(prefix.length).un64()
            BitmapFactory.decodeByteArray(raw, 0, raw.size)
        }
        .getOrNull()
}

internal class SaveDocumentContract : ActivityResultContract<Pair<String, String>, Uri?>() {
    override fun createIntent(context: Context, input: Pair<String, String>): Intent =
        Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(input.second.ifBlank { "*/*" })
            .putExtra(Intent.EXTRA_TITLE, input.first)

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
        intent?.data.takeIf { resultCode == Activity.RESULT_OK }
}

internal fun saveDocument(ctx: Context, uri: Uri, data: ByteArray) {
    require(uri.scheme == "content")
    requireNotNull(ctx.contentResolver.openOutputStream(uri, "wt")).use { it.write(data) }
}

/** Decrypt on demand and display from memory. Saving a copy is explicit. */
@Composable
internal fun Photo(photo: UiEvent.Photo, close: () -> Unit) =
    key(photo) {
        val ctx = LocalContext.current
        val resources = LocalResources.current
        val scope = rememberCoroutineScope()
        var image by remember { mutableStateOf<Bitmap?>(null) }
        var failed by remember { mutableStateOf(false) }
        var zoom by remember { mutableFloatStateOf(1f) }
        var pan by remember { mutableStateOf(Offset.Zero) }
        LaunchedEffect(Unit) {
            image =
                withContext(Dispatchers.IO) { runCatching { decodePhoto(photo.bytes) }.getOrNull() }
            failed = image == null
        }
        val save =
            rememberLauncherForActivityResult(SaveDocumentContract()) { dest ->
                if (dest != null)
                    scope.launch {
                        val ok =
                            withContext(Dispatchers.IO) {
                                runCatching { saveDocument(ctx, dest, photo.bytes) }.isSuccess
                            }
                        Toast.makeText(
                                ctx,
                                if (ok) R.string.file_saved else R.string.error_file_save,
                                Toast.LENGTH_SHORT,
                            )
                            .show()
                    }
            }
        Dialog(
            onDismissRequest = close,
            properties =
                DialogProperties(
                    usePlatformDefaultWidth = false,
                    securePolicy = SecureFlagPolicy.SecureOn,
                ),
        ) {
            Surface(Modifier.fillMaxSize(), color = Color(0xff10121a), contentColor = Color.White) {
                Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                    Row(
                        Modifier.fillMaxWidth().padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ActionIcon(
                            Icons.Default.Close,
                            stringResource(R.string.close_photo),
                            action = close,
                        )
                        Text(
                            photo.name.ifBlank { stringResource(R.string.photo) },
                            Modifier.weight(1f).padding(horizontal = 10.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        ActionIcon(Icons.Default.Download, stringResource(R.string.save_copy)) {
                            save.launch(
                                photo.name
                                    .substringAfterLast('/')
                                    .ifBlank { resources.getString(R.string.photo) } to
                                    photo.mime.ifBlank { "image/*" }
                            )
                        }
                    }
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        val bitmap = image
                        when {
                            failed -> Text(stringResource(R.string.error_image_open))
                            bitmap == null -> CircularProgressIndicator()
                            else ->
                                Image(
                                    bitmap.asImageBitmap(),
                                    photo.name,
                                    Modifier.fillMaxSize()
                                        .pointerInput(Unit) {
                                            detectTransformGestures { _, change, factor, _ ->
                                                zoom = (zoom * factor).coerceIn(1f, 5f)
                                                val x = size.width * (zoom - 1f) / 2
                                                val y = size.height * (zoom - 1f) / 2
                                                pan =
                                                    Offset(
                                                        (pan.x + change.x).coerceIn(-x, x),
                                                        (pan.y + change.y).coerceIn(-y, y),
                                                    )
                                            }
                                        }
                                        .graphicsLayer {
                                            translationX = pan.x
                                            translationY = pan.y
                                            scaleX = zoom
                                            scaleY = zoom
                                        },
                                )
                        }
                    }
                }
            }
        }
    }
