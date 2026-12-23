package jp.geobaro.app

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import androidx.core.location.LocationListenerCompat
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull

private val fixClock = DateTimeFormatter.ofPattern("MM/dd HH:mm:ss", Locale.JAPAN).withZone(jst)

internal data class FixInfo(val accuracy: Float, val time: Instant) {
    val label get() = String.format(Locale.JAPAN, "水平精度 約%.1f m　測位 %s JST", accuracy, fixClock.format(time))
}

internal fun Location.fixInfo() = FixInfo(accuracy, Instant.ofEpochMilli(time))

// Compare monotonic timestamps. Wall time is only for the displayed fix time.
internal fun acceptFix(start: Long, fix: Long, now: Long, accuracy: Float, limit: Float) =
    fix in start..now && now - fix <= 5_000_000_000L && accuracy in 0f..limit

internal suspend fun freshLocation(context: Context, maxAccuracy: Float = 500f): Location? {
    val fine = context.checkSelfPermission(ACCESS_FINE_LOCATION) == PERMISSION_GRANTED
    if (!fine && context.checkSelfPermission(ACCESS_COARSE_LOCATION) != PERMISSION_GRANTED) return null
    val manager = context.getSystemService(LocationManager::class.java)
    val providers = if (fine) listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
        else listOf(LocationManager.NETWORK_PROVIDER)
    for (provider in providers) {
        if (!manager.isProviderEnabled(provider)) continue
        val start = SystemClock.elapsedRealtimeNanos()
        val result = withTimeoutOrNull(12_000L) {
            callbackFlow {
                val listener = object : LocationListenerCompat {
                    override fun onLocationChanged(location: Location) {
                        if (location.hasAccuracy() && location.time > 0 && acceptFix(
                                start, location.elapsedRealtimeNanos, SystemClock.elapsedRealtimeNanos(),
                                location.accuracy, maxAccuracy
                            )) trySend(location)
                    }
                    override fun onProviderDisabled(provider: String) { close() }
                }
                manager.requestLocationUpdates(provider, 1000L, 0f, listener, Looper.getMainLooper())
                awaitClose { manager.removeUpdates(listener) }
            }.firstOrNull()
        }
        if (result != null) return result
    }
    return null
}
