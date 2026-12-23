package jp.geobaro.app

import android.content.Context
import android.location.Geocoder
import android.os.Build
import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.coroutines.resume
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

internal enum class ObservationStatus { FRESH, DELAYED, EXPIRED, FUTURE }

internal fun observationStatus(age: Duration): ObservationStatus = when {
    age < Duration.ofMinutes(-2) -> ObservationStatus.FUTURE
    age > Duration.ofMinutes(90) -> ObservationStatus.EXPIRED
    age > Duration.ofMinutes(30) -> ObservationStatus.DELAYED
    else -> ObservationStatus.FRESH
}

internal data class CurrentPressure(
    val point: Point,
    val corrected: Boolean,
    val fix: FixInfo? = null,
    val placeName: String? = null,
    val measuredPressure: Double? = null,
    val correction: Double? = null,
    val measuredAt: Instant? = null,
    val ground: Double? = null,
    val observedAt: OffsetDateTime? = null,
    val model: AmedasEstimate? = null,
    val altitude: Double? = null
)

internal data class CurrentPressureControls(
    val busy: Boolean, val message: String, val action: () -> Unit,
    val denied: () -> Unit, val correct: (Point) -> Unit
)

@Composable
internal fun rememberCurrentPressure(state: Workspace, enabled: Boolean, useSensor: Boolean): CurrentPressureControls {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val sensor = rememberPressureSensor(listen = enabled && busy && useSensor, stabilize = true)
    var generation by remember { mutableIntStateOf(0) }
    LaunchedEffect(useSensor) {
        job?.cancel()
    }

    fun acquire(corrected: Point? = null) {
        if (corrected == null && (!enabled || busy)) return
        val request = ++generation
        job?.cancel()
        focus.clearFocus()
        state.currentPressure.value = corrected?.let { CurrentPressure(it, true) }
        message = if (corrected == null) "現在地を取得中…" else "修正した現在地の気圧を取得中…"
        busy = true
        job = scope.launch {
            try {
                val location = if (corrected == null) freshLocation(context)
                    ?: error("現在地を取得できません。位置情報を確認するか、地図で現在地を指定してください。") else null
                val point = corrected ?: requireNotNull(location).let { Point(it.latitude, it.longitude) }
                check(point.lat in 20.0..46.0 && point.lon in 122.0..154.0) {
                    "現在地の気圧取得は国内で利用できます。"
                }
                message = "現在地の気圧を取得中…"
                state.currentPressure.value = CurrentPressure(point, corrected != null, location?.fixInfo())
                fun update(change: (CurrentPressure) -> CurrentPressure) {
                    if (generation == request) state.currentPressure.value?.let { state.currentPressure.value = change(it) }
                }
                launch {
                    val name = withTimeoutOrNull(5_000) {
                        availableData { reversePlaceName(context, point, (location?.accuracy ?: 0f) > 100f) }
                    }
                    if (name != null) update { it.copy(placeName = name) }
                }
                val ground = async {
                    availableData { groundElevation(point) }.also { height -> update { it.copy(ground = height) } }
                }
                val weather = async {
                    availableData {
                        val observed = latestAmedasTime()
                        estimateFromAmedasMap(point, 0.0, observed)?.let { observed to it }
                    }
                }
                val sample = if (useSensor && sensor.available) withTimeoutOrNull(4_000) {
                    snapshotFlow { sensor.registrationFailed to sensor.sample }
                        .first { (failed, reading) ->
                            failed || reading?.isFresh(SystemClock.elapsedRealtimeNanos()) == true
                        }.second
                } else null
                val measuredAt = sample?.let {
                    Instant.now().minusNanos(SystemClock.elapsedRealtimeNanos() - it.elapsedNanos)
                }
                val correction = sample?.let { context.readSensorCalibration()?.correction }
                if (sample != null) update { it.copy(measuredPressure = sample.hPa, measuredAt = measuredAt, correction = correction) }
                val reference = weather.await()
                val groundHeight = ground.await()
                val altitude = if (sample != null && measuredAt != null && reference != null &&
                    isAltitudeReferenceFresh(reference.first.toInstant(), measuredAt)) {
                    Core.elevation(reference.second.sea, reference.second.seaTemp, sample.hPa + (correction ?: 0.0))
                        .takeIf(Double::isFinite)
                } else null
                update { it.copy(observedAt = reference?.first, model = reference?.second, altitude = altitude) }
                message = when {
                    sample == null && reference == null ->
                        "現在地の気圧を取得できません。通信状態を確認して再試行してください。"
                    sample != null && altitude == null ->
                        "測定時刻に近い気象庁の観測値を取得できず、標高を推定できません。"
                    groundHeight == null ->
                        "国土地理院の地盤標高を取得できません。"
                    useSensor && sensor.available && sample == null ->
                        "端末の気圧を測定できませんでした。"
                    else -> ""
                }
            } catch (e: CancellationException) {
                if (generation == request) message = ""
                throw e
            } catch (_: SecurityException) {
                message = "現在地の取得には位置情報の権限が必要です。"
            } catch (e: IllegalStateException) {
                message = e.message.orEmpty()
            } catch (_: Exception) {
                message = "現在地の気圧を取得できませんでした。再試行してください。"
            } finally {
                if (generation == request) busy = false
            }
        }
    }

    return CurrentPressureControls(busy, message,
        action = { if (busy) job?.cancel() else acquire() },
        denied = { message = "位置情報を利用できません。地図で現在地を指定できます。" },
        correct = { acquire(it) })

}

@Suppress("DEPRECATION")
private suspend fun reversePlaceName(context: Context, point: Point, approximate: Boolean): String? {
    if (!Geocoder.isPresent()) return null
    val geocoder = Geocoder(context, Locale.JAPAN)
    val address: android.location.Address? = if (Build.VERSION.SDK_INT >= 33) {
        suspendCancellableCoroutine { continuation ->
            geocoder.getFromLocation(point.lat, point.lon, 1, object : Geocoder.GeocodeListener {
                override fun onGeocode(addresses: MutableList<android.location.Address>) {
                    if (continuation.isActive) continuation.resume(addresses.firstOrNull())
                }
                override fun onError(errorMessage: String?) {
                    if (continuation.isActive) continuation.resume(null)
                }
            })
        }
    } else withContext(Dispatchers.IO) {
        geocoder.getFromLocation(point.lat, point.lon, 1)?.firstOrNull()
    }
    if (address == null || address.countryCode?.let { it != "JP" } == true) return null
    return listOfNotNull(address.adminArea, address.subAdminArea, address.locality,
        address.subLocality.takeUnless { approximate }).filter(String::isNotBlank).distinct()
        .joinToString("").ifBlank { null }
}

private suspend fun <T> availableData(read: suspend () -> T?): T? =
    try {
        read()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

@Composable
internal fun CurrentPressureCard(
    result: CurrentPressure?, heightInput: String, onHeightChange: (String) -> Unit,
    controls: CurrentPressureControls, useSensor: Boolean, state: Workspace, now: Instant, onEditLocation: () -> Unit
) {
    val height = heightInput.toDoubleOrNull()?.takeIf { it in 0.0..1000.0 }
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(heightInput, onHeightChange, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("換算に使う地上高 (m)") }, isError = height == null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                supportingText = { Text(if (height == null) "0～1000 mで入力してください。" else "地面からの高さ") })
            if (controls.busy) {
                Button(controls.action, Modifier.fillMaxWidth()) { Text("現在地の取得を中止") }
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else if (height != null || useSensor) {
                LocationAction("現在地の気圧を取得", controls.action, controls.denied)
            } else {
                Button({}, Modifier.fillMaxWidth(), enabled = false) { Text("現在地の気圧を取得") }
            }
            if (controls.message.isNotBlank()) {
                Text(controls.message, color = if (controls.busy) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.error)
            }
            TextButton(onEditLocation) { Text(if (result == null) "地図で現在地を指定" else "地図で現在地を修正") }
            if (result != null) {
                Text(result.placeName ?: if (result.corrected) "地図で指定した現在地" else "現在地",
                    style = MaterialTheme.typography.titleMedium)
                Text("北緯 ${result.point.lat.pressureText(6)}　東経 ${result.point.lon.pressureText(6)}",
                    style = MaterialTheme.typography.bodySmall)
                result.fix?.let { Text(it.label, style = MaterialTheme.typography.bodySmall) }
                result.measuredPressure?.let { pressure ->
                    val correction = result.correction
                    val label = if (correction == null) "端末の実測気圧" else "端末の現地気圧（校正適用）"
                    Text("$label ${(pressure + (correction ?: 0.0)).pressureText(2)} hPa", style = MaterialTheme.typography.titleMedium)
                    if (correction != null) Text("補正前 ${pressure.pressureText(2)} hPa", style = MaterialTheme.typography.bodySmall)
                    result.measuredAt?.let { Text(it.atZone(jst).format(currentTime) + " JST", style = MaterialTheme.typography.bodySmall) }
                }
                val age = result.observedAt?.let { Duration.between(it.toInstant(), now) }
                val status = age?.let(::observationStatus)
                val usable = status == ObservationStatus.FRESH || status == ObservationStatus.DELAYED
                val estimatedPressure = remember(result, height, usable) {
                    val model = result.model
                    if (usable && model != null && result.ground != null && height != null) {
                        Core.adjust(model.sea, model.seaTemp, result.ground + height)
                            ?.takeIf { it.size == 2 }?.get(0)?.takeIf(Double::isFinite)
                    } else null
                }
                if (estimatedPressure != null) {
                    Text("推定現地気圧 ${estimatedPressure.pressureText()} hPa", style = MaterialTheme.typography.titleMedium)
                    result.measuredPressure?.let { measured ->
                        val difference = measured + (result.correction ?: 0.0) - estimatedPressure
                        Text("端末値 − 推定値 ${String.format(Locale.US, "%+.2f", difference)} hPa")
                    }
                    Text("使用観測所 ${result.model?.count}局" + if (result.model?.count == 1) "（1局のみの推定）" else "")
                }
                result.ground?.let {
                    Text("地盤標高 ${it.pressureText()} m（国土地理院）")
                    if (height != null)
                        Text("換算標高 ${(it + height).pressureText()} m（地盤標高＋地上高）")
                }
                result.altitude?.let { altitude ->
                    Text("推定標高 約 ${altitude.pressureText()} m", style = MaterialTheme.typography.titleMedium)
                    result.ground?.let {
                        Text("推定地上高 約 ${(altitude - it).pressureText()} m", style = MaterialTheme.typography.titleMedium)
                    }
                }
                if (age != null) {
                    val elapsed = if (age.isNegative) "端末時刻より先" else "${age.toMinutes()}分前"
                    Text("気象庁観測 ${result.observedAt.atZoneSameInstant(jst).format(currentTime)} JST（$elapsed）",
                        style = MaterialTheme.typography.bodySmall)
                    val warning = when (status) {
                        ObservationStatus.DELAYED -> "観測から30分を超えています。推定値は参考値です。"
                        ObservationStatus.EXPIRED -> "観測から90分を超えたため推定気圧を表示できません。再取得してください。"
                        ObservationStatus.FUTURE -> "観測時刻が未来です。端末の日時を確認してください。"
                        else -> null
                    }
                    if (warning != null) Text(warning, color = MaterialTheme.colorScheme.error)
                }
                MapPanel(result.point, state, {}, interactive = false)
            }
        }
    }
}

private val currentTime = DateTimeFormatter.ofPattern("MM/dd HH:mm:ss", Locale.JAPAN)

private fun Double.pressureText(decimals: Int = 1): String = String.format(Locale.US, "%.${decimals}f", this)
