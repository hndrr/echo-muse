package jp.nuits.echomuse.weather

import android.Manifest
import android.content.ContextWrapper
import android.content.pm.PackageManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class WeatherSourceTest {
    // Unit tests have no Android location service.
    private fun source(result: Int) = WeatherSource(object : ContextWrapper(null) {
        override fun checkSelfPermission(permission: String): Int {
            assertEquals(Manifest.permission.ACCESS_COARSE_LOCATION, permission)
            return result
        }
    })

    @Test fun deniedPermissionIsReportedBeforeTryingToLocate() {
        val weather = source(PackageManager.PERMISSION_DENIED)
        assertThrows(SecurityException::class.java) { runBlocking { weather.locate() } }
    }

    @Test fun missingProviderWithPermissionIsAnUnavailableLocation() {
        val weather = source(PackageManager.PERMISSION_GRANTED)
        assertNull(runBlocking { weather.locate() })
    }
}
