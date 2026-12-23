package jp.geobaro.app

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.roundToLong

internal data class Sample(val time:LocalDateTime,val value:Double,val interval:Int) {
    fun follows(previous:Sample):Boolean {
        val gap=ChronoUnit.MINUTES.between(previous.time,time)
        // The first hourly archive row is 01:00; 00:00 can come from a different source.
        val expected=if(time.hour==0 && time.minute==0) previous.interval else interval
        return gap==expected.toLong()
    }
}

internal fun timeline(stats:List<DailySummary>):List<Sample> {
    val byTime=sortedMapOf<LocalDateTime,Sample>()
    for(day in stats) for((clock,value) in day.samples) {
        val minutes=clock.take(2).toLong()*60+clock.takeLast(2).toLong()
        val time=day.day.atStartOfDay().plusMinutes(minutes)
        if((byTime[time]?.interval ?: 0)<day.interval) byTime[time]=Sample(time,value,day.interval)
    }
    return byTime.values.toList()
}

internal val lags=listOf(1,3,6,24)
internal fun Sample.change(hours:Int,index:Map<LocalDateTime,Sample>):Double? =
    index[time.minusHours(hours.toLong())]?.let { value-it.value }

private val timestamp=DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm",Locale.US)
private val shortStamp=DateTimeFormatter.ofPattern("MM/dd HH:mm",Locale.US)
private fun Double.precise()=String.format(Locale.US,"%.3f",this)
private fun Double.signedValue()=String.format(Locale.US,"%+.2f",this)

internal fun timelineCsv(days:List<SavedDay>,rows:List<Sample>,site:String?,metric:Metric):String {
    val latest=days.maxBy { it.day }
    val height=if(site==null && metric!=Metric.SEA) (latest.report.elevation+latest.report.offset).precise() else ""
    val coords=latest.location.split(",").map(String::trim)
    val index=rows.associateBy { it.time }
    val unit=if(metric==Metric.HUMIDITY) "ポイント" else metric.unit
    return buildString {
        append("\uFEFF日時(JST),").append(if(site==null) "緯度,経度,換算標高(m)" else "観測所")
        append(",${metric.label}(${metric.unit}),間隔(分)")
        lags.forEach { append(",${it}時間差($unit)") }
        append(",出典\r\n")
        for(r in rows) {
            val fields=buildList {
                add(timestamp.format(r.time))
                if(site==null) {
                    add(coords[0]); add(coords[1]); add(height)
                } else add(site)
                add(r.value.precise())
                add(r.interval.toString())
                lags.forEach { add(r.change(it,index)?.precise().orEmpty()) }
                add(if(site==null) "国土地理院・気象庁のデータを加工" else "気象庁のデータを加工")
            }
            append(csvLine(fields)).append("\r\n")
        }
    }
}

@Composable
internal fun TimelinePlot(rows:List<Sample>,metric:Metric,segment:Boolean=false) {
    if(rows.isEmpty()) {
        Text("この項目の値がありません。")
        return
    }
    val index=remember(rows) { rows.associateBy { it.time } }
    var hours by rememberSaveable { mutableIntStateOf(0) }
    var cursor by rememberSaveable { mutableStateOf<String?>(null) }
    val last=rows.last().time
    val first=if(hours==0) rows.first().time else maxOf(rows.first().time,last.minusHours(hours.toLong()))
    val span=ChronoUnit.MINUTES.between(first,last).coerceAtLeast(1)
    val visible=remember(rows,first) { rows.filter { it.time>=first } }
    val selected=visible.find { it.time.toString()==cursor } ?: visible.last()
    val at=visible.indexOf(selected)
    val low=visible.minBy { it.value }
    val high=visible.maxBy { it.value }
    val ink=MaterialTheme.colorScheme.onSurface
    val color=MaterialTheme.colorScheme.primary
    val deltaUnit=if(metric==Metric.HUMIDITY) "ポイント" else metric.unit
    fun choose(r:Sample) { cursor=r.time.toString() }
    fun pick(x:Float,w:Int) {
        val t=first.plusMinutes(((x/w).coerceIn(0f,1f)*span).roundToLong())
        val found=visible.binarySearchBy(t) { it.time }
        if(found>=0) choose(visible[found]) else {
            val right=(-found-1).coerceAtMost(visible.lastIndex)
            val left=(right-1).coerceAtLeast(0)
            choose(if(ChronoUnit.MINUTES.between(visible[left].time,t)<=ChronoUnit.MINUTES.between(t,visible[right].time))
                visible[left] else visible[right])
        }
    }
    Column(verticalArrangement=Arrangement.spacedBy(5.dp)) {
        if(!segment) Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            listOf(0 to "全期間",72 to "直近72時間",24 to "直近24時間").forEach { (h,label) ->
                FilterChip(hours==h,{hours=h},{Text(label)})
            }
        }
        Text("${metric.label} (${metric.unit})　${visible.size}件　横ドラッグで時刻選択",fontSize=12.sp)
        Row {
            Column(Modifier.height(156.dp),verticalArrangement=Arrangement.SpaceBetween) {
                Text(high.value.observed(),fontSize=11.sp)
                Text(low.value.observed(),fontSize=11.sp)
            }
            Canvas(Modifier.weight(1f).height(156.dp).padding(8.dp)
                .pointerInput(visible) { detectTapGestures { pick(it.x,size.width) } }
                .pointerInput(visible) { detectHorizontalDragGestures { event,_ -> event.consume();pick(event.position.x,size.width) } }) {
                fun xy(r:Sample)=Offset(size.width*ChronoUnit.MINUTES.between(first,r.time)/span,
                    if(low.value==high.value) size.height/2
                    else size.height*((high.value-r.value)/(high.value-low.value)).toFloat())
                for(i in 0..4) {
                    val y=size.height*i/4
                    drawLine(ink.copy(alpha=.14f),Offset(0f,y),Offset(size.width,y))
                    val x=size.width*i/4
                    drawLine(ink.copy(alpha=.12f),Offset(x,0f),Offset(x,size.height))
                }
                visible.forEachIndexed { i,r ->
                    if(i>0 && r.follows(visible[i-1])) drawLine(color,xy(visible[i-1]),xy(r),1.6.dp.toPx())
                    drawCircle(color,if(visible.size>150) 1.dp.toPx() else 2.dp.toPx(),xy(r))
                }
                val pos=xy(selected)
                drawLine(ink,Offset(pos.x,0f),Offset(pos.x,size.height))
                drawCircle(ink,4.dp.toPx(),pos)
            }
        }
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
            Text(first.format(shortStamp),fontSize=12.sp)
            Text(last.format(shortStamp),fontSize=12.sp)
        }
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceBetween) {
            TextButton({choose(visible[at-1])},enabled=at>0) { Text("‹ 前") }
            Column(horizontalAlignment=Alignment.CenterHorizontally) {
                Text(selected.time.format(timestamp)+" JST",fontSize=13.sp)
                Text("${selected.value.observed(2)} ${metric.unit}",style=MaterialTheme.typography.titleLarge,color=color)
            }
            TextButton({choose(visible[at+1])},enabled=at<visible.lastIndex) { Text("次 ›") }
        }
        for(pair in lags.chunked(2)) Row(Modifier.fillMaxWidth()) {
            pair.forEach { lag ->
                val delta=selected.change(lag,index)
                Text("${lag}時間差 "+(delta?.let { it.signedValue()+" "+deltaUnit } ?: "—"),
                    Modifier.weight(1f),fontSize=13.sp)
            }
        }
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceEvenly) {
            TextButton({choose(low)}) { Text("最低 ${low.value.observed(2)}") }
            TextButton({choose(high)}) { Text("最高 ${high.value.observed(2)}") }
        }
        if(!segment) Text("表示範囲は最終観測時刻が基準です。時間差とCSVは全期間の値を使います。24時は翌日0時として扱い、同時刻は毎時値を優先します。",
            style=MaterialTheme.typography.bodySmall)
    }
}
