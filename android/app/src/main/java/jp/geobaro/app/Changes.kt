package jp.geobaro.app

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

internal data class ChangeWindow(val start:Sample,val end:Sample) {
    val delta get()=end.value-start.value
    fun overlaps(other:ChangeWindow)=start.time<other.end.time && other.start.time<end.time
}

// Rows are in chronological order, with duplicate midnight values resolved by timeline().
internal fun rankedChanges(rows:List<Sample>,hours:Int):List<ChangeWindow> {
    require(hours in lags)
    val candidates=mutableListOf<ChangeWindow>()
    var start=0
    rows.forEachIndexed { i,end ->
        if(i>0 && !end.follows(rows[i-1])) start=i
        val target=end.time.minusHours(hours.toLong())
        while(start<i && rows[start].time<target) start++
        if(rows[start].time==target && rows[start].value!=end.value)
            candidates.add(ChangeWindow(rows[start],end))
    }
    val ordered=candidates.sortedByDescending { abs(it.delta) }
    val results=mutableListOf<ChangeWindow>()
    for(rising in listOf(false,true)) {
        val chosen=mutableListOf<ChangeWindow>()
        for(w in ordered) {
            if((w.delta>0)!=rising || chosen.any { it.overlaps(w) }) continue
            chosen.add(w)
            if(chosen.size==3) break
        }
        results+=chosen
    }
    return results
}

private val full=DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm",Locale.US)
private val compact=DateTimeFormatter.ofPattern("MM/dd HH:mm",Locale.US)
private val Metric.changeUnit get()=if(this==Metric.HUMIDITY) "ポイント" else unit
private fun Double.fixed()=String.format(Locale.US,"%.3f",this)
private fun Double.signed()=String.format(Locale.US,"%+.3f",this)

internal fun changesCsv(days:List<SavedDay>,windows:List<ChangeWindow>,site:String?,metric:Metric,hours:Int):String {
    val latest=days.maxBy { it.day }
    val height=if(site==null && metric!=Metric.SEA) (latest.report.elevation+latest.report.offset).fixed() else ""
    val coords=latest.location.split(",").map(String::trim)
    return buildString {
        append("\uFEFF方向,順位,開始(JST),終了(JST),時間幅(h),")
        append(if(site==null) "緯度,経度,換算標高(m)" else "観測所")
        append(",項目,開始値(${metric.unit}),終了値(${metric.unit}),変化量(${metric.changeUnit}),出典\r\n")
        for(rising in listOf(false,true)) {
            windows.filter { (it.delta>0)==rising }.forEachIndexed { i,w ->
                val fields=buildList {
                    add(if(rising) "上昇" else "下降")
                    add((i+1).toString())
                    add(full.format(w.start.time))
                    add(full.format(w.end.time))
                    add(hours.toString())
                    if(site==null) {
                        add(coords[0]); add(coords[1]); add(height)
                    } else add(site)
                    add(metric.label)
                    add(w.start.value.fixed())
                    add(w.end.value.fixed())
                    add(w.delta.fixed())
                    add(if(site==null) "国土地理院・気象庁のデータを加工" else "気象庁のデータを加工")
                }
                append(csvLine(fields)).append("\r\n")
            }
        }
    }
}

@Composable
internal fun ChangePanel(rows:List<Sample>,metric:Metric,hours:Int,windows:List<ChangeWindow>,onHours:(Int)->Unit) {
    var detail by rememberSaveable { mutableStateOf<String?>(null) }
    Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            lags.forEach { lag ->
                FilterChip(hours==lag,{onHours(lag)},{Text("${lag}時間")})
            }
        }
        Text("${metric.label}の変化量（${metric.changeUnit}）",style=MaterialTheme.typography.titleMedium)
        Text("指定した時間幅で終了値から開始値を引きます。途中に欠測がある区間を除き、同じ方向で重ならない上位3件を表示します。",style=MaterialTheme.typography.bodySmall)
        if(windows.isEmpty()) Text("この時間幅で連続した値の変化がありません。")
        else {
            val max=windows.maxOf { abs(it.delta) }
            for(up in listOf(false,true)) {
                val group=windows.filter { (it.delta>0)==up }
                val color=if(up) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                Text(if(up) "上昇" else "下降",color=color,style=MaterialTheme.typography.titleMedium)
                if(group.isEmpty()) Text("該当なし")
                group.forEachIndexed { i,w ->
                    Column(Modifier.fillMaxWidth().clickable { detail=w.start.time.toString() }.padding(vertical=6.dp)) {
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            Text("${i+1}. ${compact.format(w.start.time)} → ${compact.format(w.end.time)}",
                                Modifier.weight(1f),style=MaterialTheme.typography.bodySmall)
                            Text(w.delta.signed(),color=color,style=MaterialTheme.typography.titleMedium)
                        }
                        Spacer(Modifier.height(4.dp))
                        Box(Modifier.fillMaxWidth().height(5.dp).background(color.copy(alpha=.12f))) {
                            Box(Modifier.fillMaxHeight().fillMaxWidth((abs(w.delta)/max).toFloat()).background(color))
                        }
                    }
                }
            }
            Text("行をタップして区間のグラフを表示します。",style=MaterialTheme.typography.bodySmall)
        }
    }
    windows.firstOrNull { it.start.time.toString()==detail }?.let { w ->
        Dialog(onDismissRequest={detail=null}) {
            Surface(shape=MaterialTheme.shapes.large) {
                Column(Modifier.padding(14.dp)) {
                    Row(verticalAlignment=Alignment.CenterVertically) {
                        Text("${hours}時間で ${w.delta.signed()} ${metric.changeUnit}",
                            Modifier.weight(1f),style=MaterialTheme.typography.titleMedium)
                        TextButton({detail=null}) { Text("閉じる") }
                    }
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        Text("${full.format(w.start.time)}　${w.start.value.fixed()} ${metric.unit}")
                        Text("${full.format(w.end.time)}　${w.end.value.fixed()} ${metric.unit}")
                        Text("変化量は表示用に丸める前の値で計算します。",style=MaterialTheme.typography.bodySmall)
                        TimelinePlot(rows.filter { it.time in w.start.time..w.end.time },metric,segment=true)
                    }
                }
            }
        }
    }
}

