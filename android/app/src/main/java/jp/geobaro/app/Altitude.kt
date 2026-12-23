package jp.geobaro.app

import androidx.core.content.edit

import android.content.Context
import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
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
import kotlin.math.roundToInt
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

internal fun parseLocalPressure(input: String): Double? =
    input.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it in 300.0..1100.0 }

internal fun isAltitudeReferenceFresh(observed: Instant, measured: Instant): Boolean =
    Duration.between(observed, measured) in Duration.ofMinutes(-2)..Duration.ofMinutes(30)

internal data class AltitudeBaseline(val pressure: Double, val measured: Instant)

internal data class SensorCalibration(val correction: Double, val knownHeight: Double, val measured: Instant)

private fun Context.calibrationSettings() = getSharedPreferences("altitude_sensor",Context.MODE_PRIVATE)

internal fun Context.readSensorCalibration(): SensorCalibration? {
    val prefs = calibrationSettings()
    val correction = prefs.getString("correction",null)?.toDoubleOrNull()?.takeIf(Double::isFinite) ?: return null
    val height = prefs.getString("known_height",null)?.toDoubleOrNull()?.takeIf(Double::isFinite) ?: return null
    val time = prefs.getLong("time_ms",0L)
    return SensorCalibration(correction,height,Instant.ofEpochMilli(time))
}

private fun Context.saveSensorCalibration(calibration: SensorCalibration?) {
    calibrationSettings().edit {
        if (calibration == null) clear()
        else {
            putString("correction",calibration.correction.toString())
            putString("known_height",calibration.knownHeight.toString())
            putLong("time_ms",calibration.measured.toEpochMilli())
        }
    }
}

private data class AltitudeEstimate(
    val point: Point, val pointName: String, val pressure: Double, val altitude: Double,
    val measured: Instant, val observed: OffsetDateTime, val model: AmedasEstimate, val fromSensor: Boolean, val fix: FixInfo?,
    val correction: Double? = null
)

@Composable
internal fun AltitudePanel(
    point: Point, pointName: String, pendingQuery: Boolean, useSensor: Boolean?,
    onModeChange: (Boolean) -> Unit, onMap: () -> Unit,
    baseline: AltitudeBaseline?, onBaselineChange: (AltitudeBaseline?) -> Unit,
    sensorEnabled: Boolean, calibrationOnly: Boolean = false
) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val sensor = rememberPressureSensor(listen = sensorEnabled && useSensor != false, stabilize = true)
    val fromSensor = sensor.available && sensorEnabled && useSensor != false
    var manual by rememberSaveable { mutableStateOf("") }
    var result by remember(point) { mutableStateOf<AltitudeEstimate?>(null) }
    var message by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var calibration by remember(context) { mutableStateOf(context.readSensorCalibration()) }
    var calibrationOpen by rememberSaveable { mutableStateOf(false) }
    var knownHeightInput by rememberSaveable { mutableStateOf("") }
    var clockNanos by remember { mutableLongStateOf(SystemClock.elapsedRealtimeNanos()) }
    if (fromSensor) LaunchedEffect(Unit) {
        while (true) {
            clockNanos = SystemClock.elapsedRealtimeNanos()
            delay(500)
        }
    }

    fun estimate(calibrationOffset: Double? = null) {
        if (busy) return
        val input = if (fromSensor) null else parseLocalPressure(manual)
        if (!fromSensor && (input == null || pendingQuery)) {
            message = if (pendingQuery) "地図で測定地点を確定してください。" else "現地気圧を300～1100 hPaで入力してください。"
            return
        }
        focus.clearFocus()
        busy = true
        result = null
        message = ""
        notice = ""
        job = scope.launch {
            try {
                val location = if (fromSensor) freshLocation(context, if (calibrationOnly) 50f else 500f) else null
                if (fromSensor && location == null)
                    error(if (calibrationOnly) "校正に必要な精度で現在地を取得できません。屋外で再試行してください。"
                        else "精度のよい現在地を取得できません。屋外で再試行するか、手入力を選んでください。")
                val target = location?.let { Point(it.latitude,it.longitude) } ?: point
                check(target.lat in 20.0..46.0 && target.lon in 122.0..154.0) { "国内の地点を指定してください。" }

                // The permission dialog pauses the activity and clears the sensor filter.
                val sample = if (fromSensor) {
                    withTimeoutOrNull(5_000) {
                        snapshotFlow { sensor.sample }.first {
                            it?.isFresh(SystemClock.elapsedRealtimeNanos()) == true
                        }
                    } ?: error("新しいセンサー値を取得できません。測定画面を開いたまま再試行してください。")
                } else null
                val elapsed = SystemClock.elapsedRealtimeNanos()
                val measured = Instant.now().let { if (sample == null) it else it.minusNanos(elapsed - sample.elapsedNanos) }
                val pressure = sample?.hPa ?: requireNotNull(input)
                val observed = latestAmedasTime()
                check(isAltitudeReferenceFresh(observed.toInstant(),measured)) {
                    "測定時刻に近い気象庁データがありません。しばらく待って再試行してください。"
                }
                val model = estimateFromAmedasMap(target,0.0,observed)
                    ?: error("周辺観測所から有効な海面気圧・気温を取得できません。")
                if (calibrationOffset != null) {
                    val ground = groundElevation(target)
                        ?: error("地盤標高を取得できません。校正値を保存できませんでした。")
                    val knownHeight = ground + calibrationOffset
                    val expected = Core.adjust(model.sea,model.seaTemp,knownHeight)
                        ?.takeIf { it.size == 2 }?.get(0)
                        ?: error("指定した標高での気圧を算出できません。")
                    val saved = SensorCalibration(expected-pressure,knownHeight,measured)
                    context.saveSensorCalibration(saved)
                    calibration = saved
                    notice = "校正を保存しました。次の標高推定から適用します。\n" + requireNotNull(location).fixInfo().label
                    return@launch
                }
                val correction = if (fromSensor) calibration?.correction else null
                val altitude = Core.elevation(model.sea,model.seaTemp,pressure+(correction ?: 0.0))
                check(altitude.isFinite()) { "入力した気圧から標高を推定できません。" }
                result = AltitudeEstimate(target,if (fromSensor) "現在地" else pointName,pressure,altitude,
                    measured,observed,model,fromSensor,location?.fixInfo(),correction)
            } catch (e: CancellationException) {
                throw e
            } catch (_: SecurityException) {
                message = "現在地の権限をご確認ください。手入力も利用できます。"
            } catch (e: IllegalStateException) {
                message = e.message ?: "標高を推定できませんでした。"
            } catch (_: Exception) {
                message = "気象庁データを取得できませんでした。通信状態を確認して再試行してください。"
            } finally {
                busy = false
            }
        }
    }
    val liveSample = sensor.sample?.takeIf { it.isFresh(maxOf(clockNanos,SystemClock.elapsedRealtimeNanos())) }
    val livePressure = liveSample?.hPa
    if (calibrationOpen && fromSensor) {
        val height = knownHeightInput.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it in 0.0..1000.0 }
        AlertDialog(onDismissRequest={calibrationOpen=false},title={Text("地上高を入力して校正")},text={
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Text("屋外で端末を静止させ、地面から端末までの高さを入力してください。国土地理院の地盤標高と気象庁の観測値を使います。")
                OutlinedTextField(knownHeightInput,{knownHeightInput=it},singleLine=true,
                    label={Text("地上高 (m)")},supportingText={Text("0～1000 m")},
                    keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal))
            }
        },confirmButton={
            if (height != null) {
                LocationAction("現在地で校正して保存", {
                    calibrationOpen = false
                    estimate(height)
                }) {
                    calibrationOpen = false
                    message = "位置情報を利用できないため校正を中止しました。"
                }
            } else {
                TextButton({}, enabled = false) { Text("校正して保存") }
            }
        },dismissButton={TextButton({calibrationOpen=false}) { Text("取消") }})
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (!calibrationOnly && sensor.available && sensorEnabled) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(fromSensor,{if (!fromSensor) { onModeChange(true); focus.clearFocus(); result=null; message=""; notice="" }},
                    {Text("端末センサー")},enabled=!busy)
                FilterChip(!fromSensor,{if (fromSensor) { onModeChange(false); result=null; message=""; notice="" }},
                    {Text("手入力")},enabled=!busy)
            }
        }
        if (fromSensor) {
            Text("端末の気圧と現在地を使います。測定中は同じ場所に留まってください。")
            Text(when {
                sensor.registrationFailed -> "センサーを開始できません。手入力に切り替えられます。"
                livePressure == null -> "端末の気圧を測定中… 数秒待ってください。"
                else -> String.format(Locale.US,"端末実測（中央値） %.2f hPa",livePressure)
            },style=MaterialTheme.typography.titleMedium)
        } else if (!calibrationOnly) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(pointName.ifBlank { "地図で選んだ地点" },style=MaterialTheme.typography.titleMedium)
                    Text(String.format(Locale.US,"北緯 %.6f　東経 %.6f",point.lat,point.lon),
                        style=MaterialTheme.typography.bodySmall)
                }
                TextButton(onMap,enabled=!busy) { Text("地点を変更") }
            }
            Text("外部気圧計などで、この地点で測った現地気圧を入力してください。")
            OutlinedTextField(manual,{manual=it;result=null;message=""},Modifier.fillMaxWidth(),enabled=!busy,
                singleLine=true,label={Text("現地気圧 (hPa)")},keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal))
        }
        if (!calibrationOnly) {
            when {
                busy -> Button({ job?.cancel() }, Modifier.fillMaxWidth()) { Text("中止") }
                !fromSensor -> Button({ estimate() }, Modifier.fillMaxWidth()) { Text("標高を推定") }
                else -> LocationAction("現在地で標高を推定", { estimate() }) {
                    message = "位置情報を利用できません。手入力も利用できます。"
                }
            }
        }
        if (calibrationOnly && busy) TextButton({job?.cancel()}) { Text("校正を中止") }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (message.isNotBlank()) Text(message,color=MaterialTheme.colorScheme.error)
        if (notice.isNotBlank()) Text(notice,color=MaterialTheme.colorScheme.primary)
        result?.let { AltitudeCard(it) }
        if (fromSensor && !calibrationOnly) {
            RelativeAltitudeCard(baseline,livePressure,!busy,onSet={
                val now = SystemClock.elapsedRealtimeNanos()
                val sample = sensor.sample?.takeIf { it.isFresh(now) }
                if (sample != null)
                    onBaselineChange(AltitudeBaseline(sample.hPa,Instant.now().minusNanos(now-sample.elapsedNanos)))
            },onClear={onBaselineChange(null)})
        }
        if (fromSensor && calibrationOnly) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                    Text("センサー校正",style=MaterialTheme.typography.titleMedium)
                    val saved = calibration
                    if (saved == null) Text("未校正")
                    else Text(String.format(Locale.US,"補正 %+.2f hPa　基準標高 %.1f m\n%s JST",
                        saved.correction,saved.knownHeight,saved.measured.atZone(jst).format(altitudeTime)))
                    Row {
                        TextButton({calibrationOpen=true},enabled=!busy && livePressure!=null) { Text("地上高を入力して校正") }
                        if (saved != null) TextButton({
                            context.saveSensorCalibration(null)
                            calibration=null
                            result=null
                            notice="校正を解除しました。"
                            message=""
                        },enabled=!busy) { Text("校正を解除") }
                    }
                }
            }
        }
        if (!calibrationOnly) Text("気象庁の観測値を使用します。天候、空調、センサーの個体差によって推定値が変動します。",
            style=MaterialTheme.typography.bodySmall)
    }
}

private val altitudeTime = DateTimeFormatter.ofPattern("MM/dd HH:mm:ss",Locale.JAPAN)

@Composable
private fun RelativeAltitudeCard(
    baseline: AltitudeBaseline?, pressure: Double?, enabled: Boolean, onSet: () -> Unit, onClear: () -> Unit
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
            Text("基準点からの高低差",style=MaterialTheme.typography.titleMedium)
            if (baseline != null) {
                if (pressure == null) Text("センサーの更新待ち")
                else {
                    val difference = Core.elevation(baseline.pressure,15.0,pressure)
                    val value = if (kotlin.math.abs(difference) < 0.05) "0.0 m"
                        else String.format(Locale.US,"%+.1f m",difference)
                    Text(value,style=MaterialTheme.typography.headlineMedium)
                }
                Text("基準 ${baseline.measured.atZone(jst).format(altitudeTime)} JST",style=MaterialTheme.typography.bodySmall)
            }
            Text("通信なしで測る短時間の目安です。気圧が変わったら基準点を取り直してください。",
                style=MaterialTheme.typography.bodySmall)
            Row {
                FilledTonalButton(onSet,enabled=enabled && pressure!=null) {
                    Text(if (baseline==null) "ここを 0 m に設定" else "基準点を取り直す")
                }
                if (baseline!=null) TextButton(onClear,enabled=enabled) { Text("基準を解除") }
            }
        }
    }
}

@Composable
private fun AltitudeCard(estimate: AltitudeEstimate) {
    val observed = estimate.observed.atZoneSameInstant(jst).format(altitudeTime)
    val measured = estimate.measured.atZone(jst).format(altitudeTime)
    Card(colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.primaryContainer)) {
        Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(5.dp)) {
            Text("気圧から推定した標高",style=MaterialTheme.typography.titleMedium)
            Text("約 ${estimate.altitude.roundToInt()} m",style=MaterialTheme.typography.displaySmall)
            Text(estimate.pointName.ifBlank { "計算地点" } + String.format(Locale.US,"　%.5f, %.5f",estimate.point.lat,estimate.point.lon))
            estimate.fix?.let { Text(it.label, style = MaterialTheme.typography.bodySmall) }
            Text(String.format(Locale.US,"${if (estimate.fromSensor) "端末実測" else "入力"} %.2f hPa　%s JST",estimate.pressure,measured))
            if (estimate.fromSensor) Text(estimate.correction?.let { String.format(Locale.US,"校正補正 %+.2f hPa",it) } ?: "未校正",
                style=MaterialTheme.typography.bodySmall)
            Text("気象庁観測 $observed JST　・　${estimate.model.count}局",style=MaterialTheme.typography.bodySmall)
            Text(String.format(Locale.US,"補間海面気圧 %.2f hPa　海面換算気温 %.1f ℃",estimate.model.sea,estimate.model.seaTemp),
                style=MaterialTheme.typography.bodySmall)
        }
    }
}
