package jp.geobaro.app

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.abs

internal fun Reading.minute()=time.take(2).toInt()*60+time.takeLast(2).toInt()
internal fun nearest(rows:List<Reading>,minute:Float)=rows.minBy { abs(it.minute()-minute) }
internal fun deltaAt(rows:List<Reading>,r:Reading,hours:Int,value:(Reading)->Double={it.local}):Double? =
    rows.firstOrNull { it.minute()==r.minute()-hours*60 }?.let { value(r)-value(it) }
private fun Double.decimals(n:Int=1)=String.format(Locale.US,"%.${n}f",this)
private fun Double.signed()=String.format(Locale.US,"%+.1f",this)

@Composable
internal fun Trend(all:List<Reading>,state:Workspace) {
    val site=state.station.value
    val metric=state.metric.value
    val rows=remember(all,site,metric) { all.filter { metric.value(it,site)!=null } }
    if(rows.isEmpty()) {
        Text("この日の"+metric.label+"は取得できていません。別の項目を選択してください。")
        return
    }
    fun value(r:Reading)=requireNotNull(metric.value(r,site))
    val unit=metric.unit
    val diffUnit=if(metric==Metric.HUMIDITY) "ポイント" else unit
    val high=rows.maxBy { value(it) }
    val low=rows.minBy { value(it) }
    
    val color=MaterialTheme.colorScheme.primary
    val step=state.interval.intValue
    
    val latest=rows.last().minute()
    val start=if(state.shortRange.value) (latest-360).coerceAtLeast(0) else 0
    val end=if(state.shortRange.value) latest.coerceAtLeast(60) else 1440
    val visible=rows.filter { it.minute()>=start }
    val selected=visible.find { it.time==state.chosen.value } ?: visible.last()
    val index=rows.indexOf(selected)
    fun select(r:Reading) { state.chosen.value=r.time }
    fun pick(x:Float,width:Int) {
        val minute=start+(end-start)*(x/width).coerceIn(0f,1f)
        select(nearest(visible,minute))
    }
    fun label(t:Int)=String.format(Locale.US,"%02d:%02d",t/60,t%60)
    Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment=Alignment.CenterVertically) {
            Text((site ?: "推定")+" "+metric.label+" ("+unit+")",Modifier.weight(1f),style=MaterialTheme.typography.titleMedium)
            if(latest>360) TextButton({
                state.shortRange.value=!state.shortRange.value
                if(state.shortRange.value && selected.minute()<latest-360) select(rows.last())
            }) { Text(if(state.shortRange.value) "全日を表示" else "直近6時間") }
        }
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
            listOf("最低" to low,"最高" to high).forEach { (name,r) ->
                TextButton({state.shortRange.value=false;select(r)}) {
                    Text("$name ${value(r).decimals()}  ${r.time}",fontSize=13.sp)
                }
            }
        }
        val max=visible.maxOf { value(it) }
        val min=visible.minOf { value(it) }
        val ink=MaterialTheme.colorScheme.onSurface
        Canvas(Modifier.fillMaxWidth().height(140.dp).padding(6.dp)
            .pointerInput(rows,start,end) { detectTapGestures { pick(it.x,size.width) } }
            .pointerInput(rows,start,end) {
                detectHorizontalDragGestures { event,_ -> event.consume();pick(event.position.x,size.width) }
            }) {
            for(i in 0..4) {
                val y=size.height*i/4
                drawLine(ink.copy(alpha=.15f),Offset(0f,y),Offset(size.width,y))
            }
            fun xy(r:Reading)=Offset(size.width*(r.minute()-start)/(end-start),
                if(max==min) size.height/2 else size.height*((max-value(r))/(max-min)).toFloat())
            visible.zipWithNext().forEach { (a,b) ->
                if(b.minute()-a.minute()==step) drawLine(color,xy(a),xy(b),2.dp.toPx())
            }
            visible.forEach { drawCircle(color,1.8.dp.toPx(),xy(it)) }
            val cursor=xy(selected)
            drawLine(ink,Offset(cursor.x,0f),Offset(cursor.x,size.height),1.dp.toPx())
            drawCircle(ink,5.dp.toPx(),cursor)
        }
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
            for(i in 0..4) Text(label(start+(end-start)*i/4),fontSize=12.sp)
        }
        Row(verticalAlignment=Alignment.CenterVertically,modifier=Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
            TextButton({select(rows[index-1])},enabled=index>0 && rows[index-1].minute()>=start) { Text("‹ 前") }
            Text("${selected.time}　${value(selected).decimals()} $unit",style=MaterialTheme.typography.titleMedium)
            TextButton({select(rows[index+1])},enabled=index<rows.lastIndex) { Text("次 ›") }
        }
        val changes=listOf(1,3,6).mapNotNull { h ->
            deltaAt(rows,selected,h,::value)?.let { "${h}時間差 ${it.signed()}" }
        }
        Text(if(changes.isEmpty()) "比較できる同日内の観測値がありません" else changes.joinToString("　")+" ($diffUnit)",fontSize=13.sp)
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            FilledTonalButton({ state.detail.value=selected.time }) { Text("観測所と計算方法") }
            TextButton({ select(rows.last()) }) { Text("最終時刻へ") }
        }
    }
}

@Composable
internal fun ReadingDetails(row:Reading,site:String?,close:()->Unit) {
    AlertDialog(onDismissRequest=close,title={Text("${row.time} JST　地点の推定値")},
        text={ Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("推定現地気圧 ${row.local.decimals()} hPa")
            Text("推定気温 ${row.temp.decimals()} ℃　海面気圧 ${row.sea.decimals()} hPa")
            Text("海面との差 ${(row.local-row.sea).signed()} hPa")
            Text("${row.method} ・ ${row.count}局",style=MaterialTheme.typography.titleMedium)
            row.gradient?.let { (x,y) ->
                Text("気圧傾度 (hPa/km)\n東向き ${x.decimals(4)}　北向き ${y.decimals(4)}")
            }
            HorizontalDivider()
            Text("観測所での値（選択地点への換算前）",style=MaterialTheme.typography.labelLarge)
            if(site!=null && row.atStation(site)==null) Text("$site はこの時刻に使用できる観測値がありません。")
            row.sources.sortedByDescending { it.name==site }.forEach { s ->
                Column {
                    Text((if(s.name==site) "選択中　" else "")+"${s.name}　${s.km.decimals()} km",color=MaterialTheme.colorScheme.primary)
                    Text("現地 ${s.pressure.observed()} ／ 海面 ${s.sea.decimals()} hPa")
                    Text("気温 ${s.temperature.observed()} ℃　湿度 ${s.humidity.observed(0)} %")
                }
            }
            Text("— は未取得または欠測",style=MaterialTheme.typography.bodySmall)
            Text("出典：気象庁の観測データを加工",style=MaterialTheme.typography.bodySmall)
        }},confirmButton={TextButton(close) { Text("閉じる") }})
}
