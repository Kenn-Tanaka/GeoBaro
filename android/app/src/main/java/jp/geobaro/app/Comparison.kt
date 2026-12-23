package jp.geobaro.app

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.util.Locale
import kotlin.math.*
import kotlinx.coroutines.launch

internal fun Difference.minutes()=time.take(2).toInt()*60+time.takeLast(2).toInt()
internal fun largestGap(rows:List<Difference>)=rows.maxBy { abs(it.delta) }
internal fun nearestPair(rows:List<Difference>,minute:Float)=rows.minBy { abs(it.minutes()-minute) }
private fun Double.fmt(n:Int=2)=String.format(Locale.US,"%.${n}f",this)
private fun Double.signedGap()=String.format(Locale.US,"%+.2f",this)

private val Metric.diffUnit get()=if(this==Metric.HUMIDITY) "ポイント" else unit

internal fun comparisonCsv(a:SavedDay,b:SavedDay,rows:List<Difference>,
    station:String?=null,metric:Metric=Metric.PRESSURE):String=buildString {
    val info=if(station==null) "緯度,経度,換算標高(m)" else "観測所"
    val target=a.report.elevation+a.report.offset
    val height=if(metric==Metric.SEA) "" else target.fmt()
    val field=metric.label+"("+metric.unit+")"
    append("\uFEFF日付A,日付B,時刻(JST),$info,A$field,B$field,A−B(${metric.diffUnit}),出典\r\n")
    for(r in rows) {
        val fields=buildList {
            add(a.day.toString())
            add(b.day.toString())
            add(r.time)
            if(station==null) {
                add(a.point.lat.fmt(6)); add(a.point.lon.fmt(6)); add(height)
            } else add(station)
            add(r.current.fmt(3))
            add(r.other.fmt(3))
            add(r.delta.fmt(3))
            add(if(station==null) "国土地理院・気象庁のデータを加工" else "気象庁のデータを加工")
        }
        append(csvLine(fields)).append("\r\n")
    }
}

@Composable
internal fun CompareDialog(a:SavedDay,b:SavedDay,initialSite:String?,initialMetric:Metric,
                           export:(String,String)->Unit,close:()->Unit) {
    val sites=remember(a,b) { sharedStations(a,b) }
    var station by rememberSaveable { mutableStateOf(initialSite) }
    var metric by rememberSaveable { mutableStateOf(initialMetric) }
    val pairs=remember(a,b,station,metric) { differences(a,b,station,metric) }
    val descriptor=station?.let { "$it 観測所" } ?: if(metric==Metric.SEA) "地点の推定値"
        else "換算標高 ${(a.report.elevation+a.report.offset).fmt(1)} m"
    val unit=metric.unit
    val diffUnit=metric.diffUnit
    var selected by rememberSaveable { mutableStateOf(pairs.lastOrNull()?.time) }
    var deltaMode by rememberSaveable { mutableStateOf(false) }
    val list=rememberLazyListState()
    val scope=rememberCoroutineScope()
    val first=MaterialTheme.colorScheme.primary
    val second=if(isSystemInDarkTheme()) Color(0xffffbc80) else Color(0xffa34200)
    Dialog(onDismissRequest=close,properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Surface(Modifier.widthIn(max=680.dp).fillMaxWidth().fillMaxHeight(.88f).safeDrawingPadding(),
            shape=MaterialTheme.shapes.large) {
            Column(Modifier.padding(horizontal=16.dp,vertical=10.dp)) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Text("2日間の比較",Modifier.weight(1f),style=MaterialTheme.typography.titleMedium)
                    if(pairs.isNotEmpty()) FilledTonalButton({
                        export("GeoBaro-${a.day}-vs-${b.day}-${station ?: "地点"}-${metric.label}.csv",comparisonCsv(a,b,pairs,station,metric))
                    }) { Text("CSV保存") }
                    TextButton(close) { Text("閉じる") }
                }
                @Composable fun selectors() {
                    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                        FilterChip(station==null,{
                            station=null
                            if(metric==Metric.HUMIDITY) metric=Metric.PRESSURE
                        },{ Text("地点の推定値") })
                        sites.forEach { name ->
                            FilterChip(name==station,{station=name},{Text(name)})
                        }
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                        Metric.entries.filter { station!=null || it!=Metric.HUMIDITY }.forEach { m ->
                            FilterChip(metric==m,{metric=m},{Text(m.label)})
                        }
                    }
                }
                if(pairs.isEmpty()) {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        selectors()
                        Text("$descriptor ・ ${metric.label}")
                        Text("${a.day} と ${b.day} の同時刻に値がありません。別の項目または地点を選択してください。")
                    }
                    return@Column
                }
                val row=pairs.firstOrNull { it.time==selected } ?: pairs.last()
                val peak=largestGap(pairs)
                val avg=pairs.map { it.delta }.average()
                LazyColumn(Modifier.weight(1f),state=list,verticalArrangement=Arrangement.spacedBy(6.dp)) {
                    item {
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                            Text("● A  ${a.day}",color=first)
                            Text("■ B  ${b.day}",color=second)
                        }
                        selectors()
                        Text("$descriptor　共通 ${pairs.size}件　平均差 ${avg.signedGap()} $diffUnit",
                            style=MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            FilterChip(!deltaMode,{deltaMode=false},{Text("2日を重ねる")})
                            FilterChip(deltaMode,{deltaMode=true},{Text("差を見る (A−B)")})
                        }
                        ComparePlot(pairs,row,deltaMode,metric,max(a.interval,b.interval),first,second) { selected=it.time }
                        Surface(color=MaterialTheme.colorScheme.secondaryContainer,shape=MaterialTheme.shapes.medium) {
                            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                                Text("${row.time} JST　差 ${row.delta.signedGap()} $diffUnit",style=MaterialTheme.typography.titleMedium)
                                Text("A  ${row.current.fmt()}　　B  ${row.other.fmt()} $unit")
                            }
                        }
                        TextButton({selected=peak.time}) {
                            Text("差が最大の時刻へ　${peak.time}  (${peak.delta.signedGap()} $diffUnit)")
                        }
                        Text("両日に値がある時刻のみ表示。差は丸める前の値で計算します。表の行を押すとグラフに戻ります。",style=MaterialTheme.typography.bodySmall)
                        TableRow(listOf("時刻","A","B","A−B"))
                    }
                    items(pairs.asReversed(),key={it.time}) { r ->
                        val background=if(r==row) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent
                        Box(Modifier.fillMaxWidth().background(background).clickable {
                            selected=r.time
                            scope.launch { list.scrollToItem(0) }
                        }.padding(vertical=8.dp)) {
                            TableRow(listOf(r.time,r.current.fmt(),r.other.fmt(),r.delta.signedGap()))
                        }
                    }
                }
                Text(if(station==null) "比較CSVには緯度・経度を含みます" else "観測所の値は標高換算せずに比較します",style=MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun ComparePlot(rows:List<Difference>,selected:Difference,delta:Boolean,metric:Metric,step:Int,
                        first:Color,second:Color,onSelect:(Difference)->Unit) {
    val ink=MaterialTheme.colorScheme.onSurface
    val limit=max(.1,ceil(abs(largestGap(rows).delta)*10)/10)
    val low=if(delta) -limit else floor(rows.minOf { min(it.current,it.other) }*10)/10
    val high=if(delta) limit else max(low+.1,ceil(rows.maxOf { max(it.current,it.other) }*10)/10)
    fun pick(x:Float,width:Int) { onSelect(nearestPair(rows,(1440f*x/width).coerceIn(0f,1440f))) }
    Text("${metric.label}${if(delta) "差" else ""} (${if(delta) metric.diffUnit else metric.unit})　タップ・横ドラッグで選択",fontSize=12.sp)
    Row {
        Column(Modifier.height(166.dp),verticalArrangement=Arrangement.SpaceBetween) {
            listOf(high,(high+low)/2,low).forEach { Text(it.fmt(1),fontSize=11.sp) }
        }
        Canvas(Modifier.weight(1f).height(166.dp).padding(horizontal=7.dp,vertical=10.dp)
            .pointerInput(rows) { detectTapGestures { pick(it.x,size.width) } }
            .pointerInput(rows) { detectHorizontalDragGestures { event,_ -> event.consume();pick(event.position.x,size.width) } }) {
            fun x(r:Difference)=size.width*r.minutes()/1440f
            fun y(v:Double)=size.height*((high-v)/(high-low)).toFloat()
            for(i in 0..4) {
                val h=size.height*i/4
                drawLine(ink.copy(alpha=if(delta && i==2) .7f else .16f),Offset(0f,h),Offset(size.width,h))
                val w=size.width*i/4
                drawLine(ink.copy(alpha=.12f),Offset(w,0f),Offset(w,size.height))
            }
            drawLine(ink,Offset(x(selected),0f),Offset(x(selected),size.height),1.dp.toPx())
            fun series(color:Color,square:Boolean,value:(Difference)->Double) {
                val dash=if(square) PathEffect.dashPathEffect(floatArrayOf(9.dp.toPx(),4.dp.toPx())) else null
                rows.zipWithNext().forEach { (a,b) ->
                    if(b.minutes()-a.minutes()==step)
                        drawLine(color,Offset(x(a),y(value(a))),Offset(x(b),y(value(b))),2.dp.toPx(),pathEffect=dash)
                }
                rows.forEach { r ->
                    val radius=if(r==selected) 4.dp.toPx() else 1.7.dp.toPx()
                    val pos=Offset(x(r),y(value(r)))
                    if(square) drawRect(color,pos-Offset(radius,radius),androidx.compose.ui.geometry.Size(2*radius,2*radius))
                    else drawCircle(color,radius,pos)
                }
            }
            if(delta) series(first,false) { it.delta }
            else {
                series(second,true) { it.other }
                series(first,false) { it.current }
            }
        }
    }
    Row(Modifier.fillMaxWidth().padding(start=39.dp),horizontalArrangement=Arrangement.SpaceBetween) {
        listOf("0時","6時","12時","18時","24時").forEach { Text(it,fontSize=11.sp) }
    }
}
