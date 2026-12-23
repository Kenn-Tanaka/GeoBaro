package jp.geobaro.app

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.time.LocalDate
import java.util.Locale

internal data class DailySummary(
    val day:LocalDate, val interval:Int, val partial:Boolean, val available:Int,
    val samples:Map<String,Double>
) {
    val low=samples.minByOrNull { it.value }
    val high=samples.maxByOrNull { it.value }
    val mean=samples.values.takeIf { it.isNotEmpty() }?.average()
    val expected=1440/interval
    val coverage get()=when {
        available==0 -> "値なし"
        available<expected -> "一部のみ"
        partial -> "一部の局で欠測"
        else -> "全時刻"
    }
}

internal fun dailySummaries(days:List<SavedDay>,site:String?,metric:Metric,common:Boolean):List<DailySummary> {
    if(days.isEmpty()) return emptyList()
    val latest=days.maxBy { it.day }
    require(days.all { it.location==latest.location })
    val target=latest.report.elevation+latest.report.offset
    val adjust=site==null && metric in listOf(Metric.PRESSURE,Metric.TEMP)
    val raw=days.sortedBy { it.day }.map { day ->
        val report=if(adjust && day!==latest) day.report.atHeight(target-day.report.elevation) else day.report
        val values=linkedMapOf<String,Double>()
        for(row in report.rows) metric.value(row,site)?.let { values[row.time]=it }
        DailySummary(day.day,day.interval,report.partial,values.size,values)
    }
    if(!common) return raw
    val times=raw.map { it.samples.keys.toSet() }.reduce { a,b -> a.intersect(b) }
    return raw.map { day -> day.copy(samples=day.samples.filterKeys { it in times }) }
}

private fun Double?.number()=this?.let { String.format(Locale.US,"%.2f",it) }.orEmpty()

internal fun dailyCsv(days:List<SavedDay>,stats:List<DailySummary>,site:String?,metric:Metric,common:Boolean):String {
    val latest=days.maxBy { it.day }
    val height=if(site==null && metric!=Metric.SEA) (latest.report.elevation+latest.report.offset).number() else ""
    val coords=latest.location.split(",").map(String::trim)
    val mode=if(common) "共通時刻" else "全有効値"
    return buildString {
        append("\uFEFF日付,").append(if(site==null) "緯度,経度,換算標高(m)" else "観測所")
        append(",項目,単位,集計方法,間隔(分),有効件数,全日件数,集計件数,取得状況,最低,最低時刻(JST),平均,最高,最高時刻(JST),集計時刻(JST),出典\r\n")
        for(s in stats) {
            val fields=buildList {
                add(s.day.toString())
                if(site==null) {
                    add(coords[0]); add(coords[1]); add(height)
                } else add(site)
                add(metric.label); add(metric.unit); add(mode); add(s.interval.toString())
                add(s.available.toString()); add(s.expected.toString()); add(s.samples.size.toString())
                add(s.coverage); add(s.low?.value.number()); add(s.low?.key.orEmpty()); add(s.mean.number())
                add(s.high?.value.number()); add(s.high?.key.orEmpty()); add(s.samples.keys.joinToString(" "))
                add(if(site==null) "国土地理院・気象庁のデータを加工" else "気象庁のデータを加工")
            }
            append(csvLine(fields)).append("\r\n")
        }
    }
}

@Composable
internal fun DailyDialog(saved:List<SavedDay>,export:(String,String)->Unit,close:()->Unit) {
    val groups=remember(saved) { saved.groupBy { it.location } }
    var location by rememberSaveable { mutableStateOf(saved.first().location) }
    val days=groups.getValue(location)
    val latest=days.maxBy { it.day }
    val sites=remember(days) { days.flatMap { d -> d.report.rows.flatMap { r -> r.sources.map { it.name } } }.distinct() }
    var site by rememberSaveable { mutableStateOf<String?>(null) }
    var metric by rememberSaveable { mutableStateOf(Metric.PRESSURE) }
    var common by rememberSaveable { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var chart by rememberSaveable { mutableStateOf(false) }
    var changes by rememberSaveable { mutableStateOf(false) }
    var lag by rememberSaveable { mutableIntStateOf(3) }
    val filter=common && !chart && !changes
    val stats=remember(days,site,metric,filter) { dailySummaries(days,site,metric,filter) }
    val series=remember(stats) { timeline(stats) }
    val windows=remember(series,lag,changes) { if(changes) rankedChanges(series,lag) else emptyList() }
    val values=stats.flatMap { it.samples.values }
    val min=values.minOrNull() ?: 0.0
    val max=values.maxOrNull() ?: 0.0
    Dialog(onDismissRequest=close,properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Surface(Modifier.widthIn(max=680.dp).fillMaxWidth().fillMaxHeight(.88f).safeDrawingPadding(),
            shape=MaterialTheme.shapes.large) {
            Column(Modifier.padding(horizontal=16.dp,vertical=10.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Text("日別集計",Modifier.weight(1f),style=MaterialTheme.typography.titleLarge)
                    FilledTonalButton({
                        if(changes) export("GeoBaro-changes-${stats.first().day}-${latest.day}-${metric.label}-${lag}h.csv",
                            changesCsv(days,windows,site,metric,lag))
                        else if(chart) export("GeoBaro-series-${stats.first().day}-${latest.day}-${metric.label}.csv",
                            timelineCsv(days,series,site,metric))
                        else export("GeoBaro-daily-${stats.first().day}-${latest.day}-${metric.label}.csv",
                            dailyCsv(days,stats,site,metric,common))
                    },enabled=if(changes) windows.isNotEmpty() else values.isNotEmpty()) { Text("CSV保存") }
                    TextButton(close) { Text("閉じる") }
                }
                LazyColumn(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    item {
                        Box {
                            TextButton({menu=true}) { Text("$location　${days.size}日分 ▾") }
                            DropdownMenu(menu,{menu=false}) {
                                groups.forEach { (key,group) ->
                                    DropdownMenuItem({Text("$key　${group.size}日分")},{
                                        location=key; site=null; metric=Metric.PRESSURE; menu=false
                                    })
                                }
                            }
                        }
                        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                            FilterChip(site==null,{
                                site=null
                                if(metric==Metric.HUMIDITY) metric=Metric.PRESSURE
                            },{Text("地点の推定値")})
                            sites.forEach { name -> FilterChip(name==site,{site=name},{Text(name)}) }
                        }
                        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                            Metric.entries.filter { site!=null || it!=Metric.HUMIDITY }.forEach { m ->
                                FilterChip(m==metric,{metric=m},{Text(m.label)})
                            }
                        }
                        val label=when {
                            site!=null -> "$site 観測所の値"
                            metric==Metric.SEA -> "地点の推定海面気圧"
                            else -> "最新保存日の換算標高 ${(latest.report.elevation+latest.report.offset).number()} m に統一"
                        }
                        Text(label,style=MaterialTheme.typography.bodySmall)
                        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                            FilterChip(!chart && !changes,{chart=false;changes=false},{Text("日別の統計")})
                            FilterChip(chart,{chart=true;changes=false},{Text("時系列グラフ")})
                            FilterChip(changes,{changes=true;chart=false},{Text("変化量")})
                        }
                        if(changes) {
                            ChangePanel(series,metric,lag,windows) { lag=it }
                            return@item
                        }
                        if(chart) {
                            TimelinePlot(series,metric)
                            return@item
                        }
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            Text("全日に共通する時刻のみ",Modifier.weight(1f))
                            Switch(common,{common=it})
                        }
                        Text(if(common) "各日 ${stats.first().samples.size} 件を集計。全日で値のある同時刻だけを使います。"
                            else "各日の有効値の単純平均です。途中までのデータや欠測を含む日は、集計時刻が異なります。",
                            style=MaterialTheme.typography.bodySmall)
                        if(values.isEmpty()) Text(if(common) "共通時刻がありません。条件を切り替えてください。" else "この項目の値がありません。",
                            color=MaterialTheme.colorScheme.error)
                        else {
                            Text("${metric.label} (${metric.unit})　線は最低～最高、● は平均",style=MaterialTheme.typography.labelLarge)
                            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                                Text(min.number()); Text(max.number())
                            }
                        }
                    }
                    if(!chart && !changes) items(stats.asReversed(),key={it.day.toString()}) { s ->
                        DayRange(s,min,max)
                    }
                }
                Text(if(site==null) "CSVには緯度・経度を含みます" else "観測所の値は高さを補正せずに集計します",
                    style=MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun DayRange(day:DailySummary,min:Double,max:Double) {
    val color=MaterialTheme.colorScheme.primary
    val ink=MaterialTheme.colorScheme.onSurface
    Column(Modifier.fillMaxWidth()) {
        HorizontalDivider()
        Row(Modifier.fillMaxWidth().padding(top=8.dp),horizontalArrangement=Arrangement.SpaceBetween) {
            Text(day.day.toString(),style=MaterialTheme.typography.titleMedium)
            Text("${day.coverage}　${day.available}/${day.expected}件",style=MaterialTheme.typography.bodySmall)
        }
        val low=day.low ?: return@Column
        val high=day.high ?: return@Column
        val mean=day.mean ?: return@Column
        Canvas(Modifier.fillMaxWidth().height(26.dp).padding(horizontal=7.dp)) {
            fun pos(v:Double)=Offset(if(max==min) size.width/2 else size.width*((v-min)/(max-min)).toFloat(),size.height/2)
            drawLine(ink.copy(alpha=.15f),Offset(0f,size.height/2),Offset(size.width,size.height/2),2.dp.toPx())
            drawLine(color,pos(low.value),pos(high.value),6.dp.toPx(),StrokeCap.Round)
            drawCircle(ink,5.dp.toPx(),pos(mean))
        }
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
            Text("最低 ${low.value.number()}\n${low.key}",style=MaterialTheme.typography.bodySmall)
            Text("平均 ${mean.number()}\n${day.samples.size}件",style=MaterialTheme.typography.bodySmall)
            Text("最高 ${high.value.number()}\n${high.key}",style=MaterialTheme.typography.bodySmall)
        }
    }
}
