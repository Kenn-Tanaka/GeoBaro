package jp.geobaro.app

import android.app.DatePickerDialog
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.coroutines.*

internal data class ValidationRow(
    val time: String, val measured: Double, val estimated: Double, val gaugeHeight: Double,
    val estimatedAltitude: Double, val stationNames: List<String>, val coordinates: Point
) {
    val pressureError get() = estimated - measured
    val altitudeError get() = estimatedAltitude - gaugeHeight
}

internal data class ValidationResult(
    val rows: List<ValidationRow>, val expected: Int, val requestFailed: Boolean
) {
    val meanError get() = rows.map { it.pressureError }.average()
    val meanAbsoluteError get() = rows.map { abs(it.pressureError) }.average()
    val rootMeanSquareError get() = sqrt(rows.map { it.pressureError * it.pressureError }.average())
    val altitudeAbsoluteError get() = rows.map { abs(it.altitudeError) }.average()
}

private fun validationTargets(point: Point, day: LocalDate, realtime: Boolean): List<StationAtTime> {
    val slots = observationSlots(day,OffsetDateTime.now(jst).takeIf { realtime && it.toLocalDate()==day })
    return slots.flatMap { nearbyAt(point,it.date,it.hhmm,realtime,reference=true) }
        .distinctBy { it.id }
        .sortedBy { (it.point.lat - point.lat)*(it.point.lat - point.lat) +
            (it.point.lon - point.lon)*(it.point.lon - point.lon) }
}

private suspend fun validate(day: LocalDate, realtime: Boolean, targetId: Int): ValidationResult =
    withContext(Dispatchers.Default) {
        val schedule = observationDay(day,realtime)
        val candidates = schedule.slots.mapNotNull { slot ->
            val target = stationAt(targetId,slot)?.takeIf { it.barometer != null } ?: return@mapNotNull null
            val neighbors = nearbyAt(target.point,slot.date,slot.hhmm,realtime,excluded=target.id)
            Triple(slot,target,neighbors)
        }
        val observations = schedule.load(candidates.map { (slot,target,neighbors) -> slot to (neighbors+target) })
        val rows = candidates.mapNotNull { (slot,target,neighbors) ->
            val measured = observations.value(slot,target)?.pressure ?: return@mapNotNull null
            val altitude = requireNotNull(target.barometer)
            val reading = observations.estimate(target.point,altitude,slot,neighbors) ?: return@mapNotNull null
            val inferred = Core.elevation(reading.sea,reading.seaTemp,measured)
            if (!inferred.isFinite()) return@mapNotNull null
            ValidationRow(slot.clock,measured,reading.local,altitude,inferred,reading.sources.map { it.name },target.point)
        }
        ValidationResult(rows,schedule.slots.size,observations.requestFailed)
    }

@Composable
internal fun ValidationDialog(point: Point, day: LocalDate, close: () -> Unit) {
    val context = LocalContext.current
    var chosenDate by rememberSaveable(day) { mutableStateOf(day.toString()) }
    val date = LocalDate.parse(chosenDate)
    key(date) {
        ValidationContent(point,date,onDate={
            DatePickerDialog(context,{_,y,m,d ->
                chosenDate=LocalDate.of(y,m+1,d).coerceIn(earliestBatchDay,LocalDate.now(jst)).toString()
            },date.year,date.monthValue-1,date.dayOfMonth).show()
        },close=close)
    }
}

@Composable
private fun ValidationContent(point: Point, day: LocalDate, onDate: () -> Unit, close: () -> Unit) {
    val realtime = remember(day) { day == LocalDate.now(jst) }
    var targets by remember(point,day,realtime) { mutableStateOf<List<StationAtTime>?>(null) }
    LaunchedEffect(point,day,realtime) {
        targets=withContext(Dispatchers.Default) { validationTargets(point,day,realtime) }
    }
    var selected by remember(targets) { mutableStateOf(targets?.firstOrNull()) }
    var menu by remember { mutableStateOf(false) }
    var running by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<ValidationResult?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    Dialog(onDismissRequest=close,properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Surface(Modifier.widthIn(max=680.dp).fillMaxWidth().fillMaxHeight(.88f).safeDrawingPadding(),
            shape=MaterialTheme.shapes.large) {
            Column(Modifier.padding(horizontal=16.dp,vertical=10.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Text("推定精度の検証",Modifier.weight(1f),style=MaterialTheme.typography.titleLarge)
                    TextButton(close) { Text("閉じる") }
                }
                LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    item {
                        OutlinedButton(onDate,enabled=!running) { Text(day.toString()) }
                        Text(if (realtime) "速報・10分値（JST）" else "過去データ・毎時値（JST）")
                        Text("選んだ観測所を補間から外し、同時刻の現地気圧を周辺局だけで推定します。",
                            style=MaterialTheme.typography.bodySmall)
                        Box {
                            OutlinedButton({menu=true},enabled=!targets.isNullOrEmpty() && !running) {
                                Text(selected?.name?.let { "検証局　$it" }
                                    ?: if (targets == null) "観測所を確認中…" else "対象の観測所なし")
                            }
                            DropdownMenu(menu,{menu=false}) {
                                targets.orEmpty().forEach { target ->
                                    DropdownMenuItem({Text(target.name)},{
                                        selected=target
                                        result=null
                                        message=""
                                        menu=false
                                    })
                                }
                            }
                        }
                        if (targets?.isEmpty() == true) Text("100 km以内に気圧計の標高が分かる観測所がありません。")
                        if (running) LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (message.isNotBlank()) Text(message,color=MaterialTheme.colorScheme.error)
                    }
                    result?.let { report ->
                        item {
                            Text("比較できた時刻　${report.rows.size} / ${report.expected}",style=MaterialTheme.typography.titleMedium)
                            if (report.requestFailed) Text("一部の取得に失敗しました。")
                            if (report.rows.size < report.expected) Text("実測値や気圧計の標高、周辺局のデータが揃わない時刻は集計から除きます。",
                                style=MaterialTheme.typography.bodySmall)
                            if (report.rows.isNotEmpty()) {
                                Text(String.format(Locale.US,"気圧の平均誤差 %+.2f hPa",report.meanError))
                                Text(String.format(Locale.US,"気圧の平均絶対誤差 %.2f hPa",report.meanAbsoluteError))
                                Text(String.format(Locale.US,"気圧の二乗平均平方根誤差 %.2f hPa",report.rootMeanSquareError))
                                Text(String.format(Locale.US,"標高換算の平均絶対誤差 %.1f m",report.altitudeAbsoluteError))
                                Text("標高換算には観測所の実測気圧を使います。端末センサーの誤差は含みません。",
                                    style=MaterialTheme.typography.bodySmall)
                            }
                        }
                        items(report.rows,key={it.time}) { row ->
                            HorizontalDivider()
                            Text(String.format(Locale.US,"%s　誤差 %+.2f hPa",row.time,row.pressureError),
                                style=MaterialTheme.typography.titleSmall)
                            Text(String.format(Locale.US,"実測 %.1f / 推定 %.1f hPa",row.measured,row.estimated),
                                style=MaterialTheme.typography.bodySmall)
                            Text(String.format(Locale.US,"気圧計 %.1f m　%.5f, %.5f",row.gaugeHeight,row.coordinates.lat,row.coordinates.lon),
                                style=MaterialTheme.typography.bodySmall)
                            Text("使用局 " + row.stationNames.joinToString("・"),style=MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(top=8.dp),horizontalArrangement=Arrangement.End) {
                    TextButton({
                        if (running) job?.cancel()
                        else {
                            val station = selected ?: return@TextButton
                            result=null
                            message=""
                            running=true
                            job=scope.launch {
                                try { result=validate(day,realtime,station.id) }
                                catch (e: CancellationException) { throw e }
                                catch (e: IllegalStateException) { message=e.message ?: "検証を実行できませんでした。" }
                                catch (_: Exception) { message="観測データを取得できませんでした。" }
                                finally { running=false }
                            }
                        }
                    },enabled=selected!=null) { Text(if (running) "中止" else "検証する") }
                }
            }
        }
    }
}
