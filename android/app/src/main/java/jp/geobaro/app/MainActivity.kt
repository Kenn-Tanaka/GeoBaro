package jp.geobaro.app

import androidx.core.content.edit

import android.app.DatePickerDialog
import android.os.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.viewModels
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.*
import java.time.LocalDate
import java.time.ZonedDateTime
import java.util.Locale
import kotlinx.coroutines.*

class MainActivity : ComponentActivity() {
    private val workspace by viewModels<Workspace>()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme=if(isSystemInDarkTheme()) darkColorScheme(primary=Color(0xff82dbcc)) else lightColorScheme(primary=Color(0xff00675f),secondaryContainer=Color(0xffd4efea))) {
                Surface(Modifier.fillMaxSize()) { Screen(workspace) }
            }
        }
    }
}

private fun Double.f(d: Int=1) = String.format(Locale.US,"%.${d}f",this)

private enum class Page(val label: String) {
    MEASURE("測定"), MAP("地図"), HISTORY("履歴・分析"), SETTINGS("設定")
}

private enum class MeasurePage { CURRENT, TARGET, ALTITUDE }

@Composable
private fun Screen(state: Workspace) {
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val measurementScroll = rememberLazyListState()
    val targetScroll = rememberLazyListState()
    val altitudeScroll = rememberLazyListState()
    val mapScroll = rememberLazyListState()
    val historyScroll = rememberLazyListState()
    val settingsScroll = rememberLazyListState()
    var page by rememberSaveable { mutableStateOf(Page.MEASURE) }
    var measurePage by rememberSaveable { mutableStateOf(MeasurePage.CURRENT) }
    var altitudeUseSensor by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var showObservations by rememberSaveable { mutableStateOf(false) }
    var showPrivacy by rememberSaveable { mutableStateOf(false) }
    var showHelp by rememberSaveable { mutableStateOf(false) }
    var pendingDeletion by remember { mutableStateOf<SavedDay?>(null) }
    var pendingRetry by remember { mutableStateOf<SavedDay?>(null) }
    var pendingOverwrite by remember { mutableStateOf<SavedDay?>(null) }
    var showValidation by rememberSaveable { mutableStateOf(false) }
    var historyLocation by rememberSaveable { mutableStateOf<String?>(null) }
    var historyPartialOnly by rememberSaveable { mutableStateOf(false) }
    var historyNewestFirst by rememberSaveable { mutableStateOf(true) }
    val measurementPreferences = remember(context) { context.getSharedPreferences("current_measurement", 0) }
    val hasPressureSensor = rememberPressureSensor(listen = false).available
    var sensorEnabled by remember { mutableStateOf(measurementPreferences.getBoolean("use_sensor", true)) }
    var currentHeight by remember { mutableStateOf(measurementPreferences.getString("ground_offset", "0") ?: "0") }
    var locationDraft by state.currentLocationDraft
    fun navigate(destination: Page) {
        focus.clearFocus()
        if (destination != Page.MAP) locationDraft = null
        page = destination
    }
    fun openMeasurement(destination: MeasurePage) {
        measurePage = destination
        navigate(Page.MEASURE)
    }
    BackHandler(page != Page.MEASURE || measurePage != MeasurePage.CURRENT) {
        if (page != Page.MEASURE) navigate(Page.MEASURE)
        else openMeasurement(MeasurePage.CURRENT)
    }
    val currentPressure = rememberCurrentPressure(state, page == Page.MEASURE && measurePage == MeasurePage.CURRENT, sensorEnabled)
    var now by remember { mutableStateOf(ZonedDateTime.now(jst)) }
    LaunchedEffect(Unit) {
        while (true) {
            now = ZonedDateTime.now(jst)
            delay(15_000)
        }
    }

    val archive=state.archive(context)
    BatchDialog(state,archive)
    BackupPanel(state,archive)
    var p by state.point
    var day by state.day
    var manual by state.manual
    var height by state.height
    var query by state.query
    var matches by remember { mutableStateOf(listOf<Pair<String,Point>>()) }
    var message by remember { mutableStateOf("") }
    var archived by state.archived
    var original by state.result
    val result=remember(original,height) {
        height.toDoubleOrNull()?.takeIf { it in 0.0..1000.0 }?.let {
            original?.atHeight(it)?.takeIf { adjusted -> adjusted.rows.isNotEmpty() }
        }
    }
    var job by remember { mutableStateOf<Job?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val history = remember(archive, scope) { HistoryState(archive, scope) }
    LaunchedEffect(state.revision.intValue) { history.update() }
    val entries = history.entries.orEmpty()
    val historyLocations = remember(entries) { entries.map { it.location }.distinct().sorted() }
    val selectedHistoryLocation = historyLocation?.takeIf { it in historyLocations }
    val today = now.toLocalDate()
    val visibleHistory = remember(entries,selectedHistoryLocation,historyPartialOnly,historyNewestFirst,today) {
        val filtered = entries.filter {
            (selectedHistoryLocation == null || it.location == selectedHistoryLocation) &&
                (!historyPartialOnly || it.needsRetry(today))
        }
        if (historyNewestFirst) filtered.sortedByDescending { it.day } else filtered.sortedBy { it.day }
    }
    var locating by remember { mutableStateOf(false) }

    fun cancelTask() {
        locating = false
        job?.cancel()
        busy = false
        message = ""
    }
    fun reset() {
        cancelTask()
        state.comparison.value=null
        archived=false
        state.station.value=null
        state.metric.value=Metric.PRESSURE
        original=null
        state.chosen.value=null
        state.shortRange.value=false
        state.detail.value=null
        showObservations=false
    }
    fun select(point: Point) {
        reset()
        manual=""
        state.pointFix.value = null
        p=point
        state.pointName.value=""
        query=""
        matches=emptyList()
    }
    fun runTask(task: suspend ()->Unit) {
        cancelTask()
        busy=true
        job=scope.launch {
            try { task() }
            catch (e: CancellationException) { throw e }
            catch (e: IllegalStateException) { message=e.message.orEmpty() }
            catch (_: Exception) { message="取得できませんでした。通信状態を確認して再試行してください。" }
            finally { if (isActive) { busy=false; locating=false } }
        }
    }
    fun locate() {
        focus.clearFocus()
        runTask {
            locating = true
            val loc = try { freshLocation(context) }
                catch (_: SecurityException) { error("位置情報の権限をご確認ください。") }
            if (loc == null || loc.latitude !in 20.0..46.0 || loc.longitude !in 122.0..154.0)
                error("新しい国内の測位結果を取得できません。選択地点は変更していません。")
            select(Point(loc.latitude, loc.longitude))
            state.pointName.value = "取得した現在地"
            state.pointFix.value = loc.fixInfo()
        }
    }

    LaunchedEffect(result,archived) {
        if(archived) return@LaunchedEffect
        val data=result ?: return@LaunchedEffect
        delay(350)
        if (day==LocalDate.now(jst) && !context.monitor().contains("target")) {
            val latest=data.rows.last()
            context.snapshot(p,data.elevation+data.offset,day.toString().takeLast(5)+" "+latest.time,latest.local)
        }
    }
    val saveCsv=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) {
        state.write(context.applicationContext,it)
    }
    val active=result?.let { SavedDay(day,p,it,state.interval.intValue,manual) }
    pendingDeletion?.let { saved ->
        AlertDialog(onDismissRequest={pendingDeletion=null}, title={Text("保存結果を削除しますか？")},
            text={Text(saved.key)},
            confirmButton={TextButton({history.update(saved,delete=true);pendingDeletion=null}) { Text("削除") }},
            dismissButton={TextButton({pendingDeletion=null}) { Text("取消") }})
    }
    pendingRetry?.let { saved ->
        AlertDialog(onDismissRequest={pendingRetry=null},title={Text("保存結果を再取得しますか？")},text={
            val detail = if (saved.interval == 10 && saved.day < today)
                "全24時刻の毎時値が揃った場合、速報を毎時値に置き換えます。"
            else "取得できた時刻や使用局数が改善した場合に更新します。"
            Text("${saved.day}　${saved.location}\n$detail")
        },confirmButton={TextButton({history.retry(saved);pendingRetry=null}) { Text("再取得") }},
            dismissButton={TextButton({pendingRetry=null}) { Text("取消") }})
    }
    pendingOverwrite?.let { saved ->
        AlertDialog(onDismissRequest={pendingOverwrite=null},title={Text("保存結果を上書きしますか？")},
            text={Text("${saved.day}　${saved.location}\n表示中の結果で置き換えます。")},
            confirmButton={TextButton({history.update(saved);pendingOverwrite=null}) { Text("上書き") }},
            dismissButton={TextButton({pendingOverwrite=null}) { Text("取消") }})
    }
    if (showPrivacy) PrivacyPolicy { showPrivacy=false }
    if (showHelp) GeoBaroHelp { showHelp=false }
    if (showValidation) ValidationDialog(p,day) { showValidation=false }
    state.daily.value?.let { saved ->
        DailyDialog(saved,{ filename,csv ->
            state.pending=csv
            saveCsv.launch(filename)
        }) { state.daily.value=null }
    }
    state.comparison.value?.let { other ->
        if(active!=null) CompareDialog(active,other,state.station.value,state.metric.value,{ filename,csv ->
            state.pending=csv
            saveCsv.launch(filename)
        }) { state.comparison.value=null }
    }
    result?.rows?.find { it.time==state.detail.value }?.let { selected ->
        ReadingDetails(selected,state.station.value) { state.detail.value=null }
    }
    fun confirmCoordinates(): Boolean {
        if (query.isBlank()) return true
        val entered = coordinateInput(query)
        if (entered == null) {
            navigate(Page.MAP)
            message = "検索して候補から計算地点を選んでください。"
            return false
        }
        if (entered != p) select(entered) else query = ""
        return true
    }
    fun calculate() {
        if (busy) {
            cancelTask()
            return
        }
        if (!confirmCoordinates()) return
        val h = height.toDoubleOrNull()
        val e = manual.toDoubleOrNull()
        if (h == null || h !in 0.0..1000.0 || (manual.isNotBlank() && (e == null || e !in -500.0..5000.0))) {
            message = "標高は −500～5000 m、地上高は 0～1000 m で入力してください。"
            return
        }
        focus.clearFocus()
        val target = p
        val date = day
        val interval = if (date == LocalDate.now(jst)) 10 else 60
        runTask {
            val updated = report(target, date, h, e, today = interval == 10)
            state.interval.intValue = interval
            archived = false
            original = updated
            state.detail.value = null
            state.comparison.value = null
            state.chosen.value = null
            if (state.station.value?.let { name -> updated.rows.none { row -> row.sources.any { it.name == name } } } == true)
                state.station.value = null
        }
    }
    val scroll = when (page) {
        Page.MEASURE -> when (measurePage) {
            MeasurePage.CURRENT -> measurementScroll
            MeasurePage.TARGET -> targetScroll
            MeasurePage.ALTITUDE -> altitudeScroll
        }
        Page.MAP -> mapScroll
        Page.HISTORY -> historyScroll
        Page.SETTINGS -> settingsScroll
    }
    val current = result?.takeIf { !archived && day == now.toLocalDate() }
    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
        Surface(color = MaterialTheme.colorScheme.surface) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("GeoBaro", style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.primary)
                if (page == Page.MEASURE) {
                    TextButton({
                        openMeasurement(if (measurePage == MeasurePage.CURRENT) MeasurePage.ALTITUDE else MeasurePage.CURRENT)
                    }) { Text(if (measurePage == MeasurePage.CURRENT) "高度計" else "現在地の測定に戻る") }
                } else Text(page.label, style = MaterialTheme.typography.labelLarge)
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = scroll,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when (page) {
                Page.MEASURE -> {
                    if (measurePage == MeasurePage.ALTITUDE) {
                        item("altitude") {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("高度計",style=MaterialTheme.typography.headlineSmall)
                                AltitudePanel(p,state.pointName.value,query.isNotBlank(),altitudeUseSensor,
                                    onModeChange={altitudeUseSensor=it},onMap={navigate(Page.MAP)},
                                    baseline=state.altitudeBaseline.value,onBaselineChange={state.altitudeBaseline.value=it},
                                    sensorEnabled=sensorEnabled)
                            }
                        }
                    } else if (measurePage == MeasurePage.CURRENT) {
                        item("open-target") {
                            OutlinedButton({ openMeasurement(MeasurePage.TARGET) }, Modifier.fillMaxWidth()) {
                                Text("指定地点の気圧計算")
                            }
                        }
                        item("current-pressure") {
                            CurrentPressureCard(state.currentPressure.value, currentHeight, {
                                currentHeight=it
                                measurementPreferences.edit { putString("ground_offset",it) }
                            }, currentPressure, sensorEnabled && hasPressureSensor, state, now.toInstant()) {
                                locationDraft=state.currentPressure.value?.point ?: p
                                navigate(Page.MAP)
                                scope.launch { mapScroll.scrollToItem(0) }
                            }
                        }
                    } else {
                        item("target-title") {
                            Text("指定地点の気圧計算", style = MaterialTheme.typography.headlineSmall)
                        }
                        item {
                            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceVariant) {
                                Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text("計算地点", style = MaterialTheme.typography.labelMedium)
                                            Text(state.pointName.value.ifBlank { "地図で選んだ地点" },
                                                style = MaterialTheme.typography.titleMedium)
                                        }
                                        TextButton({ navigate(Page.MAP) }) { Text("地点を変更") }
                                    }
                                    Text("北緯 ${p.lat.f(6)}　東経 ${p.lon.f(6)}",
                                        style = MaterialTheme.typography.bodySmall)
                                    state.pointFix.value?.let { Text(it.label, style = MaterialTheme.typography.bodySmall) }
                                }
                            }
                        }
                        item {
                            OutlinedTextField(manual, { reset(); manual=it }, Modifier.fillMaxWidth(), singleLine=true,
                                label={Text("計算地点の地盤標高 (m)")}, placeholder={Text("自動取得")},
                                keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal))
                            OutlinedTextField(height, { height=it; message="" }, Modifier.fillMaxWidth(), singleLine=true,
                                label={Text("計算地点の地上高 (m)")},
                                keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal))
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton({
                                    DatePickerDialog(context, { _, y, m, d ->
                                        val selected = LocalDate.of(y,m+1,d).coerceIn(earliestBatchDay,LocalDate.now(jst))
                                        if (day != selected) {
                                            reset()
                                            day = selected
                                        }
                                    }, day.year,day.monthValue-1,day.dayOfMonth).show()
                                }) { Text(day.toString()) }
                                Button(::calculate, Modifier.weight(1f)) {
                                    Text(if (busy) "中止" else if (result != null) "気圧を再計算" else "気圧を計算")
                                }
                            }
                            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                            if (message.isNotBlank()) Text(message, color = MaterialTheme.colorScheme.error)
                        }
                        if (result == null) {
                            item {
                                OutlinedCard(Modifier.fillMaxWidth()) {
                                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text("推定現地気圧", style = MaterialTheme.typography.titleMedium)
                                        Text("気圧を計算すると、ここに観測時刻と推定値を表示します。",
                                            style = MaterialTheme.typography.bodyMedium)
                                    }
                                }
                            }
                        } else {
                            item { PressureSummary(result, day, now, state.interval.intValue, archived) }
                            item {
                                val exists = history.entries?.any { it.key == active?.key } == true
                                if (active != null) {
                                    FilledTonalButton({ if (exists) pendingOverwrite=active else history.update(active) },
                                        enabled = !history.working && history.entries != null) {
                                        Text(if (exists) "結果を上書き" else "結果を保存")
                                    }
                                }
                                if (history.notice.isNotBlank()) Text(history.notice, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        item {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                                val today = now.toLocalDate()
                                TextButton({reset();day=day.minusDays(1)},enabled=day>earliestBatchDay) { Text("‹ 前日") }
                                TextButton({reset();day=today},enabled=day!=today) { Text("今日") }
                                TextButton({reset();day=day.plusDays(1)},enabled=day<today) { Text("翌日 ›") }
                            }
                        }
                        if (result != null) {
                            val rows = result.rows
                            val comparable = current?.rows?.last()?.takeIf {
                                observationAgeMinutes(day,it.time,now) in 0..30 && query.isBlank()
                            }
                            if (sensorEnabled) item { SensorReading(comparable?.local, showUnavailable = false) }
                            item { HorizontalDivider(); Spacer(Modifier.height(8.dp)); StationPicker(rows,state) }
                            item { Trend(rows,state) }
                            item { ExportTools(state,result) { saveCsv.launch(it) } }
                            item {
                                TextButton({ showObservations = !showObservations }) {
                                    Text(if (showObservations) "観測データの表を閉じる" else "観測データの表を開く")
                                }
                            }
                            if (showObservations) {
                                item { Text("観測所　${result.names}"); StationHeader(state.station.value) }
                                items(rows.asReversed(), key = { it.time }) { row ->
                                    Box(Modifier.fillMaxWidth().clickable { state.detail.value=row.time }.padding(vertical=8.dp)) {
                                        StationLine(row,state.station.value)
                                    }
                                }
                            }
                        }
                    }
                }
                Page.MAP -> {
                    val draft = locationDraft
                    if (draft != null) {
                        item("correct-location") {
                            Text("現在地を修正", style=MaterialTheme.typography.titleMedium)
                            Text("地図のピンを実際にいる場所に合わせてください。")
                            MapPanel(draft,state,{ locationDraft=it })
                            Text("北緯 ${draft.lat.f(6)}　東経 ${draft.lon.f(6)}")
                            Button({
                                openMeasurement(MeasurePage.CURRENT)
                                currentPressure.correct(draft)
                                scope.launch { measurementScroll.scrollToItem(0) }
                            }, Modifier.fillMaxWidth()) { Text("ここを現在地として使う") }
                            TextButton({ openMeasurement(MeasurePage.CURRENT) }) { Text("取消") }
                        }
                    } else {
                    item {
                        Column(Modifier.fillMaxWidth()) {
                            Places(state,::select)
                            if (locating) {
                                Button(::cancelTask, Modifier.fillMaxWidth()) { Text("測位中… 中止") }
                            } else LocationAction("地図を現在地に移動", ::locate) {
                                message="位置情報を利用できません。地図から地点を選択できます。"
                            }
                        }
                    }
                    item {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(query,{query=it;matches=emptyList();message=""},Modifier.weight(1f),
                                singleLine=true,label={Text("住所・地名・緯度,経度")})
                            TextButton({
                                val q=query.trim()
                                val coordinates=coordinateInput(q)
                                focus.clearFocus()
                                if (coordinates!=null) select(coordinates)
                                else runTask {
                                    val found=search(q)
                                    if(query.trim()==q) {
                                        matches=found
                                        if(matches.isEmpty()) message="該当する地点がありません。"
                                    }
                                }
                            },enabled=query.isNotBlank() && !busy) { Text("検索") }
                        }
                        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (message.isNotBlank()) Text(message, color = MaterialTheme.colorScheme.error)
                    }
                    items(matches) { (name,pt) ->
                        TextButton({ select(pt); state.pointName.value=name }) { Text(name) }
                    }
                    item {
                        Text(if (locating) "測位前の選択地点" else state.pointName.value.ifBlank { "計算地点" }, style = MaterialTheme.typography.titleMedium)
                        Text("北緯 ${p.lat.f(6)}　東経 ${p.lon.f(6)}", style = MaterialTheme.typography.bodySmall)
                        if (!locating) state.pointFix.value?.let { Text(it.label, style = MaterialTheme.typography.bodySmall) }
                    }
                    item { MapPanel(p,state,::select) }
                    item {
                        Button({
                            if (confirmCoordinates()) {
                                val destination = if (measurePage == MeasurePage.ALTITUDE) MeasurePage.ALTITUDE else MeasurePage.TARGET
                                openMeasurement(destination)
                                scope.launch { (if (destination == MeasurePage.ALTITUDE) altitudeScroll else targetScroll).scrollToItem(0) }
                            }
                        }, Modifier.fillMaxWidth(), enabled = !busy) {
                            Text(if (measurePage == MeasurePage.ALTITUDE) "この地点を高度計に設定" else "この地点を計算に使う")
                        }
                    }
                    }
                }
                Page.HISTORY -> {
                    item {
                        OutlinedButton({
                            state.batch.show(day,archive)
                        },enabled=!busy && !history.working && query.isBlank(),modifier=Modifier.fillMaxWidth()) {
                            Text("過去データを一括取得")
                        }
                        if (query.isNotBlank()) Text("地図で計算地点を確定してください。",
                            style = MaterialTheme.typography.bodySmall)
                        OutlinedButton({showValidation=true},enabled=query.isBlank(),modifier=Modifier.fillMaxWidth()) {
                            Text("推定精度の検証")
                        }
                    }
                    item {
                        HistoryFilters(historyLocations,selectedHistoryLocation,{historyLocation=it},
                            historyPartialOnly,{historyPartialOnly=it},historyNewestFirst,{historyNewestFirst=it})
                    }
                    historyItems(history, visibleHistory, today, active, onCompare = { state.comparison.value=it },
                        onDaily = { state.daily.value=it }, onOpen = { saved ->
                            select(saved.point)
                            day=saved.day
                            manual=saved.manual
                            height=saved.report.offset.toString()
                            state.interval.intValue=saved.interval
                            archived=true
                            original=saved.report
                            openMeasurement(MeasurePage.TARGET)
                            scope.launch { targetScroll.scrollToItem(0) }
                        }, onDelete = { pendingDeletion=it }, onRetry = { pendingRetry=it })
                }
                Page.SETTINGS -> {
                    item {
                        Text("通知・ウィジェット", style = MaterialTheme.typography.titleMedium)
                        val targetHeight = current?.takeIf { query.isBlank() }?.let { it.elevation + it.offset }
                        if (targetHeight == null && !context.monitor().contains("target"))
                            Text("測定画面で今日の気圧を計算すると通知を設定できます。",
                                style = MaterialTheme.typography.bodyMedium)
                        WatchOptions(p,targetHeight)
                    }
                    item {
                        HorizontalDivider()
                        Text("端末の気圧センサー", Modifier.padding(top=12.dp), style = MaterialTheme.typography.titleMedium)
                        if (hasPressureSensor) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement=Arrangement.SpaceBetween,
                                verticalAlignment=Alignment.CenterVertically) {
                                Text("気圧センサーを使用する", Modifier.weight(1f))
                                Switch(sensorEnabled, {
                                    sensorEnabled=it
                                    measurementPreferences.edit { putBoolean("use_sensor",it) }
                                    state.currentPressure.value=null
                                    if (!it) state.altitudeBaseline.value=null
                                })
                            }
                            if (sensorEnabled) AltitudePanel(p,"",false,true,{}, {},null,{},true,calibrationOnly=true)
                        } else Text("端末の気圧センサーは利用できません")
                    }
                    item {
                        HorizontalDivider()
                        TextButton({state.backupOpen.value=true}) { Text("バックアップと復元") }
                        TextButton({showPrivacy=true}) { Text("プライバシーポリシー") }
                        TextButton({showHelp=true}) { Text("使い方・バージョン") }
                    }
                    item {
                        Text("国土地理院の地図・標高・住所検索と、気象庁のアメダス・過去の気象データを加工しています。",
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        val keyboardVisible = WindowInsets.ime.getBottom(androidx.compose.ui.platform.LocalDensity.current) > 0
        if (!keyboardVisible) {
            NavigationBar(windowInsets = WindowInsets(0,0,0,0)) {
                Page.entries.forEach { destination ->
                    NavigationBarItem(selected = page == destination, onClick = {
                        if (destination == Page.MEASURE && measurePage != MeasurePage.CURRENT) openMeasurement(MeasurePage.CURRENT)
                        else if (page == destination) scope.launch { scroll.animateScrollToItem(0) }
                        else navigate(destination)
                    }, icon = {
                        val icon = when (destination) {
                            Page.MEASURE -> Icons.Filled.Home
                            Page.MAP -> Icons.Filled.Place
                            Page.HISTORY -> Icons.AutoMirrored.Filled.List
                            Page.SETTINGS -> Icons.Filled.Settings
                        }
                        Icon(icon, contentDescription = null)
                    }, label = { Text(destination.label, maxLines = 1) })
                }
            }
        }
    }
}

@Composable
private fun PressureSummary(report: Report, day: LocalDate, now: ZonedDateTime, interval: Int, archived: Boolean) {
    val latest = report.rows.last()
    val kind = if (interval == 10) "速報・10分値" else "過去データ・毎時値"
    val ageMinutes = if (day == now.toLocalDate()) observationAgeMinutes(day, latest.time, now) else null
    Card(colors=CardDefaults.cardColors(containerColor=Color(0xff004c49),contentColor=Color.White)) {
        Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(5.dp)) {
            Text("推定現地気圧",style=MaterialTheme.typography.titleMedium)
            Row(verticalAlignment=Alignment.Bottom,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                Text(latest.local.f(),style=MaterialTheme.typography.displayMedium)
                Text("hPa",Modifier.padding(bottom=7.dp),style=MaterialTheme.typography.titleMedium)
            }
            Text(if (archived) "保存結果（$kind）" else kind,style=MaterialTheme.typography.labelMedium)
            val age = ageMinutes?.takeIf { it >= 0 }?.let {
                if (it == 0L) " ・ 1分未満" else " ・ ${it}分前"
            }.orEmpty()
            Text("$day ${latest.time} JST$age　・　${latest.count}局")
            if (report.partial) {
                Text(if (report.requestFailed) "取得エラーあり・取得できた値を表示"
                    else if (report.expectedRows != null) "一部の時刻または観測所で有効値なし"
                    else "一部データなし・理由の記録なし")
            }
            if (ageMinutes != null && ageMinutes > 30) Text("最新の有効値は30分以上前です")
            val total = report.expectedRows?.let { " / $it 時刻" } ?: " 時刻"
            Text("有効 ${report.rows.size}$total　最低 ${report.rows.minOf { it.local }.f()}　最高 ${report.rows.maxOf { it.local }.f()} hPa",
                style=MaterialTheme.typography.bodySmall)
            Text("海面との差 ${(latest.local-latest.sea).f()} hPa　推定 ${latest.temp.f()} ℃",
                style=MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun TableRow(fields: List<String>) {
    Row(Modifier.fillMaxWidth()) {
        fields.forEach { Text(it,Modifier.weight(1f),fontSize=14.sp) }
    }
}
