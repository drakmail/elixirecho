package org.echolinux.android

import android.Manifest
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.webrtc.VideoSink

/** Requires tools/rtc-host and adb reverse. Android Virtual Device only. */
class DesktopCallsTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext

    @Test
    fun reachesEchoLinuxBothWays() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("desktopRtc") == "1")
        grantCapturePermission(Manifest.permission.RECORD_AUDIO)
        grantCapturePermission(Manifest.permission.CAMERA)
        ActivityScenario.launch(ComponentActivity::class.java).use {
            exercise(true)
            exercise(false)
        }
    }

    private fun exercise(fromLinux: Boolean) {
        val ready = CountDownLatch(1)
        val video = AtomicInteger()
        val local = AtomicInteger()
        val descriptions = LinkedBlockingQueue<String>()
        val issues = LinkedBlockingQueue<String>()
        val engine =
            RtcEngine(
                ctx,
                true,
                emptyList(),
                object : RtcEngine.Listener {
                    override fun failed(key: String) {
                        issues.add("connection failed")
                    }

                    override fun mediaError() {
                        issues.add("camera failed")
                    }

                    override fun description(key: String, sdp: String) {
                        descriptions.add(sdp)
                    }

                    override fun connected(key: String) = ready.countDown()

                    override fun remoteVideo(key: String, feed: VideoFeed) {
                        feed.attach(VideoSink { video.incrementAndGet() })
                    }
                },
            )
        Socket("127.0.0.1", 18127).use { socket ->
            socket.soTimeout = 12000
            val input = socket.getInputStream().bufferedReader()
            val output = socket.getOutputStream().bufferedWriter()
            fun send(op: String, body: String = "") {
                val filtered =
                    body
                        .lines()
                        .filterNot {
                            it.startsWith("a=candidate:") || it.startsWith("a=end-of-candidates")
                        }
                        .joinToString("\r\n")
                output.write(obj("op" to op, "sdp" to filtered).toString())
                output.newLine()
                output.flush()
            }
            fun receive(): Obj = Obj(checkNotNull(input.readLine()))
            fun remote(): String {
                // Emulator-only alias for host loopback. The actual ICE, DTLS,
                // SRTP, SDP negotiation and audio/video codecs run normally.
                val lines =
                    receive().s("sdp").lines().mapNotNull { line ->
                        if (!line.startsWith("a=candidate:")) line
                        else {
                            val fields = line.split(' ').toMutableList()
                            if (!fields[2].equals("udp", true) || ':' in fields[4]) null
                            else {
                                fields[4] = "10.0.2.2"
                                fields.joinToString(" ")
                            }
                        }
                    }
                assertTrue(lines.any { it.startsWith("a=candidate:") })
                return lines.joinToString("\r\n")
            }
            try {
                val offer =
                    if (fromLinux) {
                        send("start")
                        remote()
                    } else ""
                inst.runOnMainSync {
                    engine.start()
                    engine.preview?.attach(VideoSink { local.incrementAndGet() })
                    engine.connect("linux", offer)
                }
                val body = descriptions.poll(10, TimeUnit.SECONDS)
                assertNotNull("Missing SDP " + issues.toString(), body)
                send(if (fromLinux) "answer" else "start", body!!)
                if (!fromLinux) {
                    val answer = remote()
                    inst.runOnMainSync { engine.answer("linux", answer) }
                }
                assertTrue("WebRTC handshake failed. " + issues, ready.await(10, TimeUnit.SECONDS))
                val until = now() + 10000
                var status: Obj
                do {
                    Thread.sleep(200)
                    send("stats")
                    status = receive()
                } while (
                    now() < until &&
                        issues.isEmpty() &&
                        (video.get() < 2 ||
                            !status.optBoolean("video") ||
                            !status.optBoolean("audio"))
                )
                assertTrue(issues.toString(), issues.isEmpty())
                assertTrue("camera", local.get() > 0)
                assertTrue("EchoLinux Opus decoder", status.optBoolean("audio"))
                assertTrue("EchoLinux VP8 decoder", status.optBoolean("video"))
                assertTrue("Android video decoder", video.get() > 1)
            } finally {
                inst.runOnMainSync { engine.close() }
            }
        }
    }
}
