package org.echolinux.android

import android.Manifest
import android.location.Criteria
import android.location.Location
import android.location.LocationManager
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class LocationTrackerTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val ctx = inst.targetContext
    private val manager = ctx.getSystemService(LocationManager::class.java)
    private val both = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
    private val updates = mutableListOf<Double>()
    private var stopped = 0
    private var unavailable = 0
    private val tracker =
        LocationTracker(
            ctx,
            onUpdate = { _, _, lat, _, _ -> updates += lat },
            onStop = { _, _ -> stopped++ },
            onUnavailable = { unavailable++ },
        )

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(command))
            .use { it.readBytes().decodeToString() }

    @Before
    fun mockProviders() {
        grantTestPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
        grantTestPermission(Manifest.permission.ACCESS_FINE_LOCATION)
        shell("appops set ${ctx.packageName} android:mock_location allow")
        for (name in both) {
            manager.addTestProvider(
                name, false, false, false, false, false, false, false,
                Criteria.POWER_LOW, Criteria.ACCURACY_FINE,
            )
            manager.setTestProviderEnabled(name, true)
        }
    }

    @After
    fun removeProviders() {
        ui { tracker.clear() }
        for (name in both) runCatching { manager.removeTestProvider(name) }
        shell("appops set ${ctx.packageName} android:mock_location default")
    }

    private fun ui(work: () -> Unit) = inst.runOnMainSync(work)

    private fun fix(provider: String, lat: Double) {
        manager.setTestProviderLocation(
            provider,
            Location(provider).apply {
                latitude = lat
                longitude = 20.0
                accuracy = 5f
                time = System.currentTimeMillis()
                elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
            },
        )
    }

    private fun waitFor(limit: Long = 5000, ready: () -> Boolean): Boolean {
        val until = SystemClock.elapsedRealtime() + limit
        while (SystemClock.elapsedRealtime() < until) {
            if (ready()) return true
            Thread.sleep(50)
        }
        return ready()
    }

    @Test
    fun torChatIgnoresNetworkLocation() {
        ActivityScenario.launch(ComponentActivity::class.java).use {
            fix(LocationManager.NETWORK_PROVIDER, 10.0)
            ui { tracker.locate(tor = true) }
            fix(LocationManager.NETWORK_PROVIDER, 11.0)
            assertFalse(waitFor(2000) { !tracker.state.value.waiting })
            fix(LocationManager.GPS_PROVIDER, 12.0)
            assertTrue(waitFor { tracker.state.value.detected })
            assertEquals(12.0, tracker.state.value.lat!!, 0.001)

            ui { tracker.cancel() }
            manager.setTestProviderEnabled(LocationManager.GPS_PROVIDER, false)
            ui { tracker.locate(tor = true) }
            assertFalse(tracker.state.value.waiting)
            assertEquals(1, unavailable)
        }
    }

    @Test
    fun directChatUsesNetworkLocation() {
        ActivityScenario.launch(ComponentActivity::class.java).use {
            ui { tracker.locate(tor = false) }
            fix(LocationManager.NETWORK_PROVIDER, 11.0)
            assertTrue(waitFor { tracker.state.value.detected })
            assertEquals(11.0, tracker.state.value.lat!!, 0.001)
        }
    }

    /** Updates stop while the found point waits in the dialog and return for live sharing. */
    @Test
    fun liveSharingRestartsUpdates() {
        ActivityScenario.launch(ComponentActivity::class.java).use {
            ui { tracker.locate(tor = true) }
            fix(LocationManager.GPS_PROVIDER, 12.0)
            assertTrue(waitFor { tracker.state.value.detected })
            ui {
                assertNotNull(tracker.prepareSend("chat", 900))
                tracker.sent("message")
            }
            assertTrue(tracker.state.value.sharing)
            // Live points go out at most once in 20 seconds.
            Thread.sleep(20_500)
            fix(LocationManager.NETWORK_PROVIDER, 13.0)
            fix(LocationManager.GPS_PROVIDER, 14.0)
            assertTrue(waitFor { updates.isNotEmpty() })
            assertEquals(14.0, updates.single(), 0.001)
            assertEquals(0, stopped)
            manager.setTestProviderEnabled(LocationManager.GPS_PROVIDER, false)
            assertTrue(waitFor { stopped == 1 })
            assertEquals(1, unavailable)
        }
    }
}
