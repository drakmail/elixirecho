package org.echolinux.android

import android.content.Context
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import java.io.File
import java.io.RandomAccessFile

/**
 * Keep the recording in an unlinked file. Even a process crash cannot leave an unencrypted voice
 * note behind in the cache directory.
 */
internal class Voice(private val ctx: Context) : AutoCloseable {
    private var file: RandomAccessFile? = null
    private var recorder: MediaRecorder? = null
    private var player: MediaPlayer? = null
    private var began = 0L
    val playing = kotlinx.coroutines.flow.MutableStateFlow("")

    @Suppress("DEPRECATION")
    fun start() {
        close()
        val temp = File.createTempFile("voice-", ".m4a", ctx.cacheDir)
        val fp = RandomAccessFile(temp, "rw")
        file = fp
        check(temp.delete())
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(ctx) else MediaRecorder()
        recorder = r
        try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioEncodingBitRate(64000)
            r.setAudioSamplingRate(44100)
            r.setOutputFile(fp.fd)
            r.setMaxDuration(600000)
            r.prepare()
            r.start()
            began = now()
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    fun finish(): Pair<ByteArray, Int> {
        try {
            checkNotNull(recorder).stop()
            val fp = checkNotNull(file)
            require(fp.length() in 32..Blobs.LIMIT.toLong())
            fp.seek(0)
            val bytes = ByteArray(fp.length().toInt())
            fp.readFully(bytes)
            return bytes to ((now() - began) / 1000).toInt().coerceAtLeast(1)
        } finally {
            close()
        }
    }

    fun play(bytes: ByteArray, uid: String) {
        close()
        val p = MediaPlayer()
        player = p
        playing.value = uid
        p.setDataSource(
            object : MediaDataSource() {
                override fun getSize() = bytes.size.toLong()

                override fun readAt(
                    position: Long,
                    buffer: ByteArray,
                    offset: Int,
                    size: Int,
                ): Int {
                    if (position < 0 || position >= bytes.size) return -1
                    val n = minOf(size, bytes.size - position.toInt())
                    bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + n)
                    return n
                }

                override fun close() {
                    bytes.fill(0)
                }
            }
        )
        p.setOnPreparedListener { if (player === it) it.start() }
        p.setOnCompletionListener { if (player === it) close() }
        p.setOnErrorListener { v, _, _ ->
            if (player === v) close()
            true
        }
        p.prepareAsync()
    }

    override fun close() {
        playing.value = ""
        player?.release()
        player = null
        recorder?.release()
        recorder = null
        file?.close()
        file = null
    }
}
