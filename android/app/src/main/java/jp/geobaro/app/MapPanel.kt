package jp.geobaro.app

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.*
import kotlin.math.*
import kotlinx.coroutines.*

private val tiles = LruCache<String, ImageBitmap>(48)
private fun project(p: Point, n: Int) = (p.lon+180)/360*n to
    (1-asinh(tan(Math.toRadians(p.lat)))/PI)/2*n

@Composable
fun MapPanel(p: Point, state: Workspace, onPoint: (Point)->Unit, interactive: Boolean = true) {
    var zoom by state.zoom
    var layer by state.layer
    val layers=mapOf("std" to "標準地図","pale" to "淡色地図","relief" to "色別標高図")
    val maximum=if(layer=="relief") 15 else 18
    Column {
    if (interactive) Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        layers.forEach { (id,name) ->
            FilterChip(layer==id,{layer=id;if(id=="relief") zoom=minOf(zoom,15)},{Text(name,fontSize=12.sp)})
        }
    }
    val n = 1 shl zoom
    val (x,y) = project(p,n)
    val size = with(LocalDensity.current) { 200.dp.toPx() }
    val select by rememberUpdatedState(onPoint)
    fun shift(dx: Float, dy: Float) {
        val lat = Math.toDegrees(atan(sinh(PI*(1-2*(y+dy/size)/n))))
        select(Point(lat.coerceIn(20.0,46.0), ((x+dx/size)/n*360-180).coerceIn(122.0,154.0)))
    }
    var drag by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    val gestures = if (interactive) Modifier
        .pointerInput(p,zoom) { detectTapGestures { shift(it.x-this.size.width/2,it.y-this.size.height/2) } }
        .pointerInput(p,zoom) {
            detectDragGestures(onDragEnd={ shift(-drag.x,-drag.y); drag=androidx.compose.ui.geometry.Offset.Zero },
                onDragCancel={drag=androidx.compose.ui.geometry.Offset.Zero}) { change, delta ->
                change.consume()
                drag += delta
            }
        } else Modifier
    BoxWithConstraints(Modifier.fillMaxWidth().height(if (interactive) 224.dp else 150.dp).background(Color(0xffdbe9ec))
        .graphicsLayer { clip = true }.then(gestures)) {
        val w = constraints.maxWidth
        val h = constraints.maxHeight
        val r = ceil(w/(2*size)).toInt()
        Box(Modifier.matchParentSize().graphicsLayer { translationX = drag.x; translationY = drag.y }) {
            for (i in x.toInt()-r..x.toInt()+r) for (j in y.toInt()-1..y.toInt()+1) {
                val url = "https://cyberjapandata.gsi.go.jp/xyz/$layer/$zoom/$i/$j.png"
                key(url) {
                    val tile by produceState(tiles.get(url)) {
                        if (value == null) try {
                            val bytes = download(url)
                            value = withContext(Dispatchers.Default) {
                                BitmapFactory.decodeByteArray(bytes,0,bytes.size)?.asImageBitmap()
                            }
                            value?.let { tiles.put(url,it) }
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { /* Coordinates remain usable offline. */ }
                    }
                    tile?.let {
                        Image(it,null,Modifier.offset {
                            IntOffset((w/2+(i-x)*size).roundToInt(),(h/2+(j-y)*size).roundToInt())
                        }.requiredSize(200.dp),contentScale=ContentScale.FillBounds)
                    }
                }
            }
        }
        Canvas(Modifier.align(Alignment.Center).size(24.dp)) {
            drawCircle(Color.White,11.dp.toPx())
            drawCircle(Color(0xffc13d24),8.dp.toPx())
            drawCircle(Color.White,3.dp.toPx())
        }
        if (interactive) Column(Modifier.align(Alignment.CenterEnd).padding(8.dp)) {
            FilledTonalIconButton({zoom++},Modifier.semantics { contentDescription = "拡大" },enabled=zoom<maximum) { Text("＋") }
            FilledTonalIconButton({zoom--},Modifier.semantics { contentDescription = "縮小" },enabled=zoom>5) { Text("−") }
        }
        Text("出典：国土地理院（${layers[layer]}）",Modifier.align(Alignment.BottomStart)
            .background(Color.White.copy(alpha=.9f)).padding(3.dp),color=Color.Black,fontSize=11.sp)
        val metres=40075016.7*cos(Math.toRadians(p.lat))/n*0.4
        Text(if(metres>=1000) "%.1f km".format(metres/1000) else "${metres.roundToInt()} m",
            Modifier.align(Alignment.BottomEnd).width(80.dp).background(Color.White).border(1.dp,Color.Black),
            color=Color.Black,fontSize=11.sp,textAlign=androidx.compose.ui.text.style.TextAlign.Center)
    }
    }
}
