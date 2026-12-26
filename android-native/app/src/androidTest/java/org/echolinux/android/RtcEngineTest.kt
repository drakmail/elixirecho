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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
        described: (String) -> Unit = {},
    ) = RtcEngine(ctx, video, emptyList(), Listener(described), captureAudio)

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
