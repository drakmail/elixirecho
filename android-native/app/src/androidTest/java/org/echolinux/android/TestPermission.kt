package org.echolinux.android

import android.Manifest
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry

/** UiAutomation.grantRuntimePermission is unavailable on API 26. */
internal fun grantCapturePermission(permission: String) {
    require(
        permission == Manifest.permission.CAMERA || permission == Manifest.permission.RECORD_AUDIO
    )
    grantTestPermission(permission)
}

internal fun grantTestPermission(permission: String) {
    val inst = InstrumentationRegistry.getInstrumentation()
    val ctx = inst.targetContext
    if (ctx.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) return
    val output =
        inst.uiAutomation.executeShellCommand("pm grant " + ctx.packageName + " " + permission)
    ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes() }
    check(ctx.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED)
}
