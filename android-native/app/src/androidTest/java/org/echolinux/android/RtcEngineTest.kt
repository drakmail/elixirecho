package org.echolinux.android

import android.Manifest
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.webrtc.VideoSink

/** Hanging up must not wait for the camera, and must still give it back. */
class RtcEngineTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val cameras = ctx.getSystemService(CameraManager::class.java)
    private val audio = ctx.getSystemService(AudioManager::class.java)
    private val busy = ConcurrentHashMap.newKeySet<String>()
    private val issues = ConcurrentLinkedQueue<String>()
    private val connected = AtomicInteger()
    private val received = AtomicInteger()
    private lateinit var activity: ActivityScenario<ComponentActivity>

    private val availability =
        object : CameraManager.AvailabilityCallback() {
            override fun onCameraAvailable(id: String) {
                busy.remove(id)
            }

            override fun onCameraUnavailable(id: String) {
                busy.add(id)
            }
        }

    private inner class Listener(val described: (String) -> Unit) : RtcEngine.Listener {
        override fun description(key: String, sdp: String) = described(sdp)

        override fun connected(key: String) {
            connected.incrementAndGet()
        }

        override fun remoteVideo(key: String, feed: VideoFeed) {
            feed.attach(VideoSink { received.incrementAndGet() })
        }

        override fun failed(key: String) {
            issues.add("connection failed")
        }

        override fun mediaError() {
            issues.add("media failed")
        }
    }

    @Before
    fun open() {
        grantCapturePermission(Manifest.permission.RECORD_AUDIO)
        grantCapturePermission(Manifest.permission.CAMERA)
        activity = ActivityScenario.launch(ComponentActivity::class.java)
        cameras.registerAvailabilityCallback(availability, Handler(Looper.getMainLooper()))
        // The system applies the mode late, so a call of another test may still hold it.
        waitFor("Another call is on") { audio.mode == AudioManager.MODE_NORMAL }
    }

    @After
    fun close() {
        cameras.unregisterAvailabilityCallback(availability)
        activity.close()
    }

    private fun engine(
        video: Boolean,
        captureAudio: Boolean = true,
        servers: List<IceServerSpec> = emptyList(),
        described: (String) -> Unit = {},
    ) = RtcEngine(ctx, video, servers, Listener(described), captureAudio)

    private fun waitFor(label: String, ms: Long = 10000, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + ms
        while (SystemClock.elapsedRealtime() < deadline && !predicate()) Thread.sleep(20)
        assertTrue(label, predicate())
    }

    /** Runs on the main thread and returns how long it was blocked. */
    private fun onMain(block: () -> Unit): Long {
        var ms = 0L
        inst.runOnMainSync {
            val from = SystemClock.elapsedRealtime()
            block()
            ms = SystemClock.elapsedRealtime() - from
        }
        return ms
    }

    private fun cameraThreads() =
        Thread.getAllStackTraces().keys.filter { it.name == "echo-camera" && it.isAlive }

    private fun assertReleased(mode: Int) {
        waitFor("The camera is still open") { busy.isEmpty() }
        waitFor("The camera thread is still running") { cameraThreads().isEmpty() }
        assertEquals("Audio mode", mode, audio.mode)
        assertTrue(issues.toString(), issues.isEmpty())
    }

    /** Hangs up while the camera does not answer. It answers when the block returns. */
    private fun withStuckCamera(block: () -> Unit) {
        val mode = audio.mode
        val gate = CountDownLatch(1)
        try {
            val stuck = engine(true)
            onMain { stuck.start() }
            // Camera callbacks arrive on this thread. While it is held, the camera never opens.
            val thread = cameraThreads().single() as HandlerThread
            Handler(thread.looper).post { gate.await(20, TimeUnit.SECONDS) }
            Thread.sleep(300)
            val blocked = onMain { stuck.close() }
            assertTrue("Hanging up blocked the main thread for $blocked ms", blocked < 1000)
            assertEquals("Audio mode", mode, audio.mode)
            block()
        } finally {
            gate.countDown()
        }
        assertReleased(mode)
    }

    @Test
    fun hangupDoesNotWaitForCamera() = withStuckCamera {
        // A voice call must not depend on that camera.
        val offers = AtomicInteger()
        val next = engine(false) { offers.incrementAndGet() }
        onMain {
            next.start()
            next.connect("peer", "")
        }
        waitFor("The next call did not start") { offers.get() == 1 }
        onMain { next.close() }
    }

    @Test
    fun videoCallReportsCameraThatIsStillBusy() = withStuckCamera {
        val next = engine(true)
        onMain { next.start() }
        waitFor("The next call hides the missing camera", 12000) { issues.isNotEmpty() }
        onMain { next.close() }
        assertEquals("media failed", issues.single())
        issues.clear()
    }

    @Test
    fun hangupStopsMicrophoneAtOnce() {
        val mode = audio.mode
        lateinit var caller: RtcEngine
        lateinit var recipient: RtcEngine
        caller = engine(true) { recipient.connect("caller", it) }
        // One camera and, before Android 10, one microphone per device.
        recipient = engine(true, captureAudio = false) { caller.answer("recipient", it) }
        onMain {
            caller.start()
            recipient.start(cameraOn = false)
            caller.connect("recipient", "")
        }
        waitFor("No video. $issues") { connected.get() == 2 && received.get() > 5 }
        waitFor("No microphone") { audio.activeRecordingConfigurations.isNotEmpty() }
        var recording = true
        val blocked = onMain {
            caller.close()
            recording = audio.activeRecordingConfigurations.isNotEmpty()
        }
        assertFalse("The microphone is still on", recording)
        assertTrue("Hanging up blocked the main thread for $blocked ms", blocked < 1000)
        onMain { recipient.close() }
        assertReleased(mode)
    }

    /** A STUN server on this device. It answers late, always with the same public address. */
    private inner class Stun : AutoCloseable {
        private val socket = DatagramSocket(0, address())
        val spec = IceServerSpec("stun:${socket.localAddress.hostAddress}:${socket.localPort}")

        private fun address() =
            NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
                .first { it is Inet4Address && !it.isLoopbackAddress }

        private val thread =
            thread(name = "test-stun") {
                val bytes = ByteArray(1500)
                while (true) {
                    val packet = DatagramPacket(bytes, bytes.size)
                    if (runCatching { socket.receive(packet) }.isFailure) break
                    if (packet.length < 20 || bytes[0] != 0.toByte() || bytes[1] != 1.toByte())
                        continue
                    Thread.sleep(150)
                    // Success, 12 bytes: MAPPED-ADDRESS with IPv4, a port and 203.0.113.7
                    val reply =
                        byteArrayOf(1, 1, 0, 12) +
                            bytes.copyOfRange(4, 20) +
                            byteArrayOf(0, 1, 0, 8, 0, 1, 0x30, 0x39, 203.toByte(), 0, 113, 7)
                    runCatching {
                        socket.send(DatagramPacket(reply, reply.size, packet.socketAddress))
                    }
                }
            }

        override fun close() {
            socket.close()
            thread.join()
        }
    }

    @Test
    fun descriptionsWaitForPublicAddress() {
        Stun().use { stun ->
            repeat(3) {
                val sent = LinkedBlockingQueue<String>()
                val servers = listOf(stun.spec)
                val caller = engine(false, servers = servers) { sent.add(it) }
                val recipient =
                    engine(false, captureAudio = false, servers = servers) { sent.add(it) }
                onMain {
                    caller.start()
                    recipient.start()
                    caller.connect("recipient", "")
                }
                val offer = checkNotNull(sent.poll(10, TimeUnit.SECONDS)) { "No offer. $issues" }
                assertTrue(offer, "203.0.113.7" in offer)
                // Without addresses. A connection on this device would end the search early.
                val bare = offer.lines().filterNot { it.startsWith("a=candidate:") }
                onMain { recipient.connect("caller", bare.joinToString("\n")) }
                val answer = checkNotNull(sent.poll(10, TimeUnit.SECONDS)) { "No answer. $issues" }
                assertTrue(answer, "203.0.113.7" in answer)
                onMain {
                    caller.close()
                    recipient.close()
                }
            }
        }
    }

    @Test
    fun quickRedialGetsCamera() {
        val mode = audio.mode
        repeat(8) { step ->
            val dropped = engine(true)
            onMain { dropped.start() }
            // From closing before the camera has opened to closing while it sends frames.
            Thread.sleep(step * 100L)
            val blocked = onMain { dropped.close() }
            assertTrue("Hanging up blocked the main thread for $blocked ms", blocked < 1000)
        }
        val frames = AtomicInteger()
        val last = engine(true)
        onMain {
            last.start()
            last.preview!!.attach(VideoSink { frames.incrementAndGet() })
        }
        waitFor("The camera did not start after quick redials. $issues") { frames.get() > 2 }
        assertFalse(busy.isEmpty())
        onMain { last.close() }
        assertReleased(mode)
    }
}
