package org.echolinux.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.EncodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

private fun renderQr(data: String, mask: Int?): Pair<Int, IntArray> {
    val hints =
        mutableMapOf<EncodeHintType, Any>(
            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
            EncodeHintType.MARGIN to 4,
            EncodeHintType.CHARACTER_SET to "UTF-8",
        )
    if (mask != null) hints[EncodeHintType.QR_MASK_PATTERN] = mask
    val matrix = QRCodeWriter().encode(data, BarcodeFormat.QR_CODE, 0, 0, hints)
    val side = matrix.width
    val scale = (810 / side).coerceAtLeast(8)
    val size = side * scale
    val dark = 0xff111529.toInt()
    val bits = IntArray(size * size) { -1 }
    for (y in 0 until side) {
        for (x in 0 until side) {
            if (!matrix[x, y]) continue
            val y0 = y * scale
            val x0 = x * scale
            for (dy in 0 until scale) {
                val row = (y0 + dy) * size + x0
                for (dx in 0 until scale) bits[row + dx] = dark
            }
        }
    }
    return size to bits
}

// A small fraction of high-density payloads trigger false finder/alignment
// collisions in ZXing's detector under its default mask pattern. Retry explicit
// masks when self-verification fails so generated codes scan reliably.
internal fun qrPixels(data: String): Pair<Int, IntArray> {
    val reader = QRCodeReader()
    fun decodes(qr: Pair<Int, IntArray>): Boolean =
        runCatching {
                reader
                    .decode(
                        BinaryBitmap(
                            HybridBinarizer(RGBLuminanceSource(qr.first, qr.first, qr.second))
                        )
                    )
                    .text == data
            }
            .getOrDefault(false)
    val defaultQr = renderQr(data, null)
    if (decodes(defaultQr)) return defaultQr
    for (mask in 0..7) {
        val candidate = renderQr(data, mask)
        if (decodes(candidate)) return candidate
    }
    return defaultQr
}

internal fun qrBitmap(data: String): Bitmap {
    val (size, bits) = qrPixels(data)
    return Bitmap.createBitmap(bits, size, size, Bitmap.Config.ARGB_8888)
}

@Composable
internal fun LinkCode(link: String) {
    val ctx = LocalContext.current
    val resources = LocalResources.current
    val qr = remember(link) { qrBitmap(link).asImageBitmap() }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Image(
            qr,
            stringResource(R.string.qr_code),
            Modifier.widthIn(max = 310.dp)
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(RoundedCornerShape(24.dp)),
            filterQuality = FilterQuality.None,
        )
        Spacer(Modifier.height(18.dp))
        Primary(stringResource(R.string.share_link), icon = Icons.Default.Share) {
            val send =
                Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link)
            ctx.startActivity(
                Intent.createChooser(send, resources.getString(R.string.share_privately))
            )
        }
        TextButton(
            onClick = {
                copyText(ctx, resources.getString(R.string.app_brand), link, R.string.link_copied)
            }
        ) {
            Text(stringResource(R.string.copy_link))
        }
    }
}

@Composable
internal fun InvitationScreen(c: ChatView, back: () -> Unit) {
    Form(stringResource(if (c.group) R.string.invite_to_group else R.string.invitation), back) {
        Title(c.displayTitle())
        if (c.invite.isNotBlank()) {
            Note(stringResource(R.string.invitation_share_note))
            LinkCode(c.invite)
        } else {
            Note(stringResource(R.string.invitation_accepted))
        }
        OutlinedButton(onClick = back, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.go_to_chat))
        }
    }
}

@Composable
internal fun CreateScreen(vm: EchoModel, nav: (String) -> Unit, back: () -> Unit) {
    var label by remember { mutableStateOf("") }
    var group by remember { mutableStateOf(false) }
    Form(stringResource(R.string.new_chat), back) {
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            listOf(R.string.chat_type_direct, R.string.chat_type_group).forEachIndexed { i, title ->
                SegmentedButton(
                    selected = group == (i == 1),
                    onClick = { group = i == 1 },
                    shape = SegmentedButtonDefaults.itemShape(i, 2),
                ) {
                    Text(stringResource(title))
                }
            }
        }
        Entry(
            label,
            stringResource(if (group) R.string.group_name else R.string.contact_name),
            { label = it.take(60) },
        )
        Note(
            stringResource(if (group) R.string.create_group_note else R.string.create_direct_note)
        )
        Primary(
            stringResource(R.string.create_invitation),
            !group || label.clean().isNotBlank(),
            Icons.Default.QrCode,
        ) {
            vm.create(label, group)
        }
        HorizontalDivider()
        Option(
            Icons.Default.QrCodeScanner,
            stringResource(R.string.open_invitation),
            stringResource(R.string.have_link_or_qr),
        ) {
            nav("join")
        }
    }
}

@Composable
internal fun JoinScreen(
    link: String,
    device: Boolean,
    vm: EchoModel,
    s: Screen,
    back: () -> Unit,
) {
    var raw by remember(link) { mutableStateOf(link) }
    var scan by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val camera =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            scan = it
            if (!it)
                Toast.makeText(
                        context,
                        R.string.error_camera_permission_link,
                        Toast.LENGTH_LONG,
                    )
                    .show()
        }
    val linking = device || raw.contains("#l=")
    val inv = remember(raw) { runCatching { Invites.parse(raw) }.getOrNull() }
    val valid = if (linking) isDeviceLink(raw.trim()) else inv != null
    // Nothing goes to the network before the button, so a link of the other mode reveals nothing.
    val mode =
        remember(raw, linking) {
            if (!linking) "tor".takeIf { inv?.optBoolean("onion") == true }
            else runCatching { deviceOffer(raw.trim()).s("net") }.getOrNull()
        }
            ?.takeIf { it != s.net && it in listOf("tor", "clear") }
    var switching by remember(mode) { mutableStateOf(false) }
    if (switching && mode != null)
        SwitchMode(mode, { switching = false }) { vm.start(s.name, mode) }
    Form(stringResource(if (linking) R.string.link_device else R.string.open_invitation), back) {
        if (scan) {
            QrScanner(
                {
                    scan = false
                    raw = it.take(4096)
                },
                { scan = false },
            )
            TextButton(onClick = { scan = false }) { Text(stringResource(R.string.close_camera)) }
        } else {
            Option(Icons.Default.QrCodeScanner, stringResource(R.string.scan_qr_code)) {
                if (
                    ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                        PackageManager.PERMISSION_GRANTED
                )
                    scan = true
                else camera.launch(Manifest.permission.CAMERA)
            }
        }
        Entry(raw, stringResource(R.string.paste_link), { raw = it.take(4096) }, false)
        if (linking) Note(stringResource(R.string.link_device_note))
        else if (inv != null && inv.optBoolean("bot")) {
            if (inv.s("name").isNotBlank()) Title(inv.s("name"))
            Text(stringResource(R.string.bot), fontWeight = FontWeight.Bold)
            Text(stringResource(R.string.bot_warning_direct), color = colors.error)
        } else if (inv != null && inv.s("name").isNotBlank()) {
            Title(inv.s("name"))
            Note(stringResource(R.string.invite_name_note))
        } else if (inv == null && raw.isNotEmpty()) Note(stringResource(R.string.invalid_echo_link))
        if (mode != null) {
            Text(
                stringResource(
                    if (linking) R.string.link_device_other_mode else R.string.invite_needs_tor
                )
            )
            Primary(
                stringResource(
                    if (mode == "tor") R.string.connect_via_tor else R.string.connect_directly
                )
            ) {
                switching = true
            }
        } else Primary(
            stringResource(if (linking) R.string.compare_codes else R.string.accept_invitation),
            valid,
        ) {
            if (linking) vm.device(raw.trim()) else vm.accept(raw.trim())
        }
    }
}

private fun decode(image: ImageProxy): String? {
    val plane = image.planes.first()
    val w = image.width
    val h = image.height
    val y = ByteArray(w * h)
    val pixels = plane.buffer.duplicate()
    for (row in 0 until h) {
        pixels.position(row * plane.rowStride)
        pixels.get(y, row * w, w)
    }
    val source = PlanarYUVLuminanceSource(y, w, h, 0, 0, w, h, false)
    return try {
        QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text
    } catch (_: ReaderException) {
        null
    }
}

@Composable
internal fun QrScanner(scanned: (String) -> Unit, close: () -> Unit) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val display = remember {
        PreviewView(ctx).apply { implementationMode = PreviewView.ImplementationMode.COMPATIBLE }
    }
    AndroidView(
        { display },
        Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(20.dp)),
    )
    DisposableEffect(owner) {
        val executor = Executors.newSingleThreadExecutor()
        val main = ContextCompat.getMainExecutor(ctx)
        val done = AtomicBoolean(false)
        val future = ProcessCameraProvider.getInstance(ctx)
        val preview =
            Preview.Builder().build().also { it.surfaceProvider = display.surfaceProvider }
        val analyzer =
            ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
        analyzer.setAnalyzer(executor) { image ->
            try {
                val content = decode(image)
                if (content != null && done.compareAndSet(false, true))
                    main.execute { scanned(content) }
            } finally {
                image.close()
            }
        }
        var provider: ProcessCameraProvider? = null
        future.addListener(
            {
                if (!done.get())
                    try {
                        provider = future.get()
                        provider?.bindToLifecycle(
                            owner,
                            CameraSelector.DEFAULT_BACK_CAMERA,
                            preview,
                            analyzer,
                        )
                    } catch (_: Exception) {
                        Toast.makeText(
                                ctx,
                                R.string.error_camera_unavailable,
                                Toast.LENGTH_SHORT,
                            )
                            .show()
                        close()
                    }
            },
            main,
        )
        onDispose {
            done.set(true)
            analyzer.clearAnalyzer()
            provider?.unbind(preview, analyzer)
            executor.shutdown()
        }
    }
}
