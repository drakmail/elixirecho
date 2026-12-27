package org.echolinux.android

import android.Manifest
import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class MediaTest {
    @Test
    fun imageAndInvitationCodes() {
        val a = Account().apply { profile("Яна", "tor") }
        for (link in listOf(a.newDirect("Test").s("link"), a.linkDevice().s("offer"))) {
            val qr = qrBitmap(link)
            val w = qr.width
            val pixels = IntArray(w * w)
            qr.getPixels(pixels, 0, w, 0, 0, w, w)
            val code =
                QRCodeReader()
                    .decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(w, w, pixels))))
            assertEquals(link, code.text)
        }
        val image = Bitmap.createBitmap(3000, 500, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.GREEN)
        val bytes =
            ByteArrayOutputStream()
                .apply { image.compress(Bitmap.CompressFormat.PNG, 100, this) }
                .toByteArray()
        val (meta, cipher) = Blobs.pack(bytes, obj("mime" to "image/png"))
        val decoded = decodePhoto(Blobs.unpack(meta, cipher))
        assertTrue(decoded.width <= 2048)
        assertEquals(Color.GREEN, decoded.getPixel(8, 8))
        assertTrue(runCatching { decodePhoto(byteArrayOf(1)) }.isFailure)
    }

    @Test
    fun grainyPhotoGetsPreviewOfLowestQuality() {
        val side = 420 // not scaled for the preview
        fun Bitmap.encoded(format: Bitmap.CompressFormat, quality: Int) =
            ByteArrayOutputStream().also { compress(format, quality, it) }.toByteArray()
        fun Bitmap.preview(quality: Int) =
            "data:image/jpeg;base64," + encoded(Bitmap.CompressFormat.JPEG, quality).b64()
        // Find a grain that is too strong for quality 42, but not for 30.
        val photo =
            (8..128 step 4).firstNotNullOf { grain ->
                val random = Random(1)
                val pixels = IntArray(side * side) {
                    val light = 128 + random.nextInt(-grain, grain)
                    Color.rgb(light, light, light)
                }
                Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888).takeIf {
                    !Posts.validThumb(it.preview(42)) && Posts.validThumb(it.preview(30))
                }
            }
        val (_, thumb) = encodePostPhoto(photo.encoded(Bitmap.CompressFormat.PNG, 100))
        assertEquals(photo.preview(30), thumb)
    }

    @Test
    fun orientationFromEncryptedJpeg() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("orientation-", ".jpg", ctx.cacheDir)
        try {
            val frame = Bitmap.createBitmap(280, 100, Bitmap.Config.ARGB_8888)
            frame.eraseColor(Color.MAGENTA)
            file.outputStream().use { frame.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            val exif = ExifInterface(file)
            exif.setAttribute(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_ROTATE_90.toString(),
            )
            exif.saveAttributes()
            val (meta, cipher) = Blobs.pack(file.readBytes(), obj("mime" to "image/jpeg"))
            val image = decodePhoto(Blobs.unpack(meta, cipher))
            assertEquals(100, image.width)
            assertEquals(280, image.height)
        } finally {
            file.delete()
        }
    }

    @Test
    fun encryptedVoiceAndPlayback() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val ctx = instrumentation.targetContext
        grantCapturePermission(Manifest.permission.RECORD_AUDIO)
        ActivityScenario.launch(ComponentActivity::class.java).use {
            Voice(ctx).use { voice ->
                voice.start()
                Thread.sleep(1400)
                val (bytes, duration) = voice.finish()
                assertTrue(duration > 0)
                assertTrue(bytes.size > 100)
                val (meta, cipher) = Blobs.pack(bytes, obj("mime" to "audio/mp4", "voice" to true))
                val copy = Blobs.unpack(meta, cipher)
                assertArrayEquals(bytes, copy)
                assertFalse(ctx.cacheDir.listFiles().orEmpty().any { it.name.startsWith("voice-") })
                voice.play(copy, "test")
                assertEquals("test", voice.playing.value)
                val until = now() + 8000
                while (voice.playing.value.isNotBlank() && now() < until) Thread.sleep(80)
                assertEquals("", voice.playing.value)
            }
        }
    }
}
