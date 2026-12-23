package jp.geobaro.app

import androidx.core.content.edit

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import java.time.LocalDate
import java.util.Locale
import org.json.JSONObject

class Workspace: ViewModel() {
    internal val batch=Batch(viewModelScope)
    private var store:Archive?=null
    internal fun archive(context:Context)=store ?: Archive(context.applicationContext).also { store=it }
    var point=mutableStateOf(Point(35.681236,139.767125))
    internal val pointFix = mutableStateOf<FixInfo?>(null)
    val pointName=mutableStateOf("東京駅")
    val day=mutableStateOf(LocalDate.now(jst))
    val manual=mutableStateOf("")
    val height=mutableStateOf("0")
    val query=mutableStateOf("")
    val zoom=mutableIntStateOf(14)
    val layer=mutableStateOf("std")
    val result=mutableStateOf<Report?>(null)
    val revision=mutableIntStateOf(0)
    val backupOpen=mutableStateOf(false)
    val comparison=mutableStateOf<SavedDay?>(null)
    val daily=mutableStateOf<List<SavedDay>?>(null)
    val archived=mutableStateOf(false)
    val station=mutableStateOf<String?>(null)
    val metric=mutableStateOf(Metric.PRESSURE)
    val chosen=mutableStateOf<String?>(null)
    val detail=mutableStateOf<String?>(null)
    val shortRange=mutableStateOf(false)
    val interval=mutableIntStateOf(60)
    internal val altitudeBaseline=mutableStateOf<AltitudeBaseline?>(null)
    internal val currentPressure=mutableStateOf<CurrentPressure?>(null)
    internal val currentLocationDraft=mutableStateOf<Point?>(null)
    var pending:String?=null

    fun write(context:Context,uri:android.net.Uri?) {
        val csv=pending
        pending=null
        if(uri==null) return
        viewModelScope.launch {
            val ok=withContext(Dispatchers.IO) {
                runCatching {
                    requireNotNull(csv)
                    requireNotNull(context.contentResolver.openOutputStream(uri,"wt")).bufferedWriter().use { it.write(csv) }
                }.isSuccess
            }
            Toast.makeText(context,if(ok) "CSVを保存しました" else "保存できませんでした。再度お試しください。",Toast.LENGTH_LONG).show()
        }
    }
}

private val numericCell = Regex("""^[+-]?[0-9]+(?:\.[0-9]+)?$""")

internal fun csvCell(value: String): String {
    val safe = if (value.isNotEmpty() && value[0] in charArrayOf('=', '+', '-', '@', '\t', '\r') && !numericCell.matches(value))
        "'$value" else value
    return if (safe.any { it in ",\"\r\n" }) "\"" + safe.replace("\"", "\"\"") + "\"" else safe
}

internal fun csvLine(fields: List<String>): String = fields.joinToString(",", transform = ::csvCell)

internal fun table(day:LocalDate,p:Point,height:Double,report:Report,csv:Boolean,site:String?=null):String {
    fun Double.num(d:Int=2)=String.format(Locale.US,"%.${d}f",this)
    fun line(fields:List<String>)=if(csv) csvLine(fields) else fields.joinToString("\t")
    return buildString {
        if(csv) append('\uFEFF')
        if(site!=null) {
            append(line(listOf("日付","時刻(JST)","観測所","選択地点からの距離(km)","観測所気圧(hPa)",
                "海面気圧(hPa)","気温(℃)","湿度(%)","出典"))).append("\r\n")
            for(r in report.rows) {
                val s=r.atStation(site)
                append(line(listOf(day.toString(),r.time,site,s?.km?.num().orEmpty(),s?.pressure?.num().orEmpty(),
                    s?.sea?.num().orEmpty(),s?.temperature?.num().orEmpty(),s?.humidity?.num(0).orEmpty(),
                    "気象庁のデータを加工"))).append("\r\n")
            }
            return@buildString
        }
        append(line(listOf("日付","時刻(JST)","緯度","経度","地盤標高(m)","地上高(m)","換算標高(m)",
            "推定現地気圧(hPa)","海面気圧(hPa)","差(hPa)","推定気温(℃)","使用局数","使用観測所","補間方法","東向き気圧傾度(hPa/km)","北向き気圧傾度(hPa/km)","最寄り使用局","局までの距離(km)","観測所気圧(hPa)","観測所海面気圧(hPa)","観測所気温(℃)","観測所湿度(%)","出典"))).append("\r\n")
        for(r in report.rows) {
            val station=r.closest()
            append(line(listOf(day.toString(),r.time,p.lat.num(6),p.lon.num(6),report.elevation.num(),
                height.num(),(report.elevation+height).num(),r.local.num(),r.sea.num(),(r.local-r.sea).num(),
                r.temp.num(),r.count.toString(),r.sources.joinToString("・") { it.name }.ifEmpty { report.names },
                r.method,r.gradient?.first?.num(5).orEmpty(),r.gradient?.second?.num(5).orEmpty(),
                station?.name.orEmpty(),station?.km?.num().orEmpty(),station?.pressure?.num().orEmpty(),
                station?.sea?.num().orEmpty(),station?.temperature?.num().orEmpty(),station?.humidity?.num(0).orEmpty(),"国土地理院・気象庁のデータを加工"))).append("\r\n")
        }
    }
}

@Composable
internal fun ExportTools(state:Workspace,report:Report,save:(String)->Unit) {
    val context=LocalContext.current
    val site=state.station.value
    fun text(csv:Boolean)=table(state.day.value,state.point.value,state.height.value.toDoubleOrNull() ?: report.offset,report,csv,site)
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        OutlinedButton({
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("GeoBaro",text(false)))
            if(android.os.Build.VERSION.SDK_INT<33) Toast.makeText(context,"表をコピーしました",Toast.LENGTH_SHORT).show()
        }) { Text("表をコピー") }
        FilledTonalButton({
            state.pending=text(true)
            save("GeoBaro-${state.day.value}"+(site?.let { "-$it" } ?: "")+".csv")
        }) { Text("CSV保存") }
    }
    Text(if(site==null) "全時刻の推定値と各時刻の最寄り使用局の観測値を出力します。緯度・経度を含みます。"
        else "$site 観測所の気圧・海面気圧・気温・湿度を出力します。欠測は空欄です。",style=MaterialTheme.typography.bodySmall)
}

internal fun place(raw:Any?):JSONObject =
    if(raw is String) runCatching { JSONObject(raw) }.getOrNull() ?: JSONObject() else JSONObject()

@Composable
internal fun Places(state:Workspace,select:(Point)->Unit) {
    val prefs=LocalContext.current.getSharedPreferences("places",0)
    val p=state.point.value
    val key=String.format(Locale.US,"%.6f,%.6f",p.lat,p.lon)
    var saved by remember(state.revision.intValue) { mutableStateOf(prefs.all.toMap()) }
    var open by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    Box {
        TextButton({open=true}) { Text("保存地点 ▾") }
        DropdownMenu(open,{open=false}) {
            DropdownMenuItem({Text(if(key in saved) "地点名・設定を更新" else "この地点を保存")},{
                name=place(saved[key]).optString("name",state.pointName.value).take(48)
                editing=true
                open=false
            })
            HorizontalDivider()
            saved.entries.sortedBy { place(it.value).optString("name",it.key) }.forEach { (id,raw) ->
                val data=place(raw)
                DropdownMenuItem({Column {
                    Text(data.optString("name",id))
                    if(raw is String) Text("$id　地上高 ${data.optString("height","0")} m",style=MaterialTheme.typography.bodySmall)
                }},{
                    val xy=id.split(",")
                    select(Point(xy[0].toDouble(),xy[1].toDouble()))
                    state.pointName.value=data.optString("name",id)
                    state.manual.value=data.optString("manual","")
                    state.height.value=data.optString("height","0")
                    state.layer.value=data.optString("layer","std")
                    state.zoom.intValue=data.optInt("zoom",14)
                    open=false
                })
            }
        }
    }
    if(editing) {
        val fits=key in saved || placesFit(saved.keys,setOf(key))
        val h=state.height.value.toDoubleOrNull()
        val m=state.manual.value.toDoubleOrNull()
        val valid=h!=null && h in 0.0..1000.0 && (state.manual.value.isBlank() || (m!=null && m in -500.0..5000.0))
        AlertDialog(onDismissRequest={editing=false},title={Text("地点の登録")},text={
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(name,{name=it.take(48)},label={Text("地点名")},singleLine=true)
                Text(key)
                Text("地上高・標高入力・検索語・地図の種類と倍率を保存します。")
                if(!valid) Text("標高と地上高を確認してください。")
                if(!fits) Text("保存地点は${PLACE_LIMIT}件までです。不要な地点を削除してください。",color=MaterialTheme.colorScheme.error)
                if(key in saved) TextButton({
                    prefs.edit { remove(key) }
                    saved=prefs.all.toMap()
                    editing=false
                }) { Text("この地点を削除",color=MaterialTheme.colorScheme.error) }
            }
        },confirmButton={TextButton({
            val data=JSONObject().put("name",name.trim().ifEmpty { key }).put("height",state.height.value)
                .put("manual",state.manual.value).put("query",state.query.value)
                .put("zoom",state.zoom.intValue).put("layer",state.layer.value)
            prefs.edit { putString(key,data.toString()) }
            state.pointName.value=data.getString("name")
            saved=prefs.all.toMap()
            editing=false
        },enabled=valid && fits) { Text("保存") }},dismissButton={TextButton({editing=false}) { Text("取消") }})
    }
}

@Composable
internal fun GeoBaroHelp(close: () -> Unit) {
    val context = LocalContext.current
    val version = remember(context) { context.packageManager.getPackageInfo(context.packageName, 0).versionName }
    AlertDialog(onDismissRequest=close,title={Text("GeoBaro $version")},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Text("測定",style=MaterialTheme.typography.titleMedium)
            Text("「現在地の気圧を取得」で気圧・地名・地図・地盤標高を表示します。地上高は気象庁の観測値から気圧を換算する際に使います。「地図で現在地を修正」で、実際にいる場所にピンを合わせると再計算します。")
            Text("「指定地点の気圧計算」で、地点と日付を選んで「気圧を計算」を押します。地盤標高を空欄にすると自動取得します。地上高を変えると、取得済みの気圧と気温を再換算します。")
            Text("「高度計」では端末センサー、またはその地点で測った現地気圧（hPa）の手入力から標高を推定できます。")
            Text("気圧センサー搭載機では、設定からセンサーの使用を切り替えたり、地面から端末までの高さを入力して校正したりできます。高度計では今いる場所を基準に高低差を測れます。")
            Text("地図",style=MaterialTheme.typography.titleMedium)
            Text("地名・座標の検索、地図のタップ、現在地から計算地点を選べます。よく使う地点は「保存地点」に登録できます。")
            Text("履歴・分析",style=MaterialTheme.typography.titleMedium)
            Text("測定画面で保存した結果を開きます。同じ地点の別日と比較したり、日別集計で時系列や変化量を確認したりできます。過去データは一括取得できます。")
            Text("保存結果は最大${ARCHIVE_LIMIT}件です。履歴を地点や取得状況で絞り込めます。速報や部分取得の結果は「再取得」できます。")
            Text("設定",style=MaterialTheme.typography.titleMedium)
            Text("通知、端末センサーの状態、バックアップと復元を確認できます。")
            Text("当日は10分値、過去日は毎時値を使用し、日本時間で表示します。欠測区間や高標高では推定誤差にご注意ください。")
        }
    },confirmButton={TextButton(close) { Text("閉じる") }})
}
