package jp.geobaro.app

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.util.Locale

internal fun Double?.observed(digits:Int=1)=this?.let { String.format(Locale.US,"%.${digits}f",it) } ?: "—"
internal fun Reading.closest()=sources.minByOrNull { it.km }
internal fun Reading.atStation(name:String)=sources.find { it.name==name }

enum class Metric(val label:String,val unit:String) {
    PRESSURE("現地気圧","hPa"), SEA("海面気圧","hPa"), TEMP("気温","℃"), HUMIDITY("湿度","%");

    fun value(r:Reading,site:String?):Double? {
        if(site==null) return when(this) {
            PRESSURE -> r.local
            SEA -> r.sea
            TEMP -> r.temp
            HUMIDITY -> null
        }
        val s=r.atStation(site) ?: return null
        return when(this) {
            PRESSURE -> s.pressure
            SEA -> s.sea
            TEMP -> s.temperature
            HUMIDITY -> s.humidity
        }
    }
}

@Composable
internal fun StationPicker(rows:List<Reading>,state:Workspace) {
    val sites=remember(rows) { rows.flatMap { it.sources }.distinctBy { it.name }.sortedBy { it.km } }
    val chosen=state.station.value
    val site=sites.find { it.name==chosen }
    Column {
        Text("グラフ・表・出力の対象",style=MaterialTheme.typography.titleMedium)
        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            FilterChip(chosen==null,{
                state.station.value=null
                if(state.metric.value==Metric.HUMIDITY) state.metric.value=Metric.PRESSURE
            },{Text("地点の推定値")})
            sites.forEach { s ->
                FilterChip(chosen==s.name,{state.station.value=s.name},{Text(s.name)})
            }
        }
        if(site==null) Text("選択地点の推定気圧・推定気温")
        else {
            Text("${site.name} 観測所　距離 ${site.km.observed()} km")
            Text("現地は観測所の気圧です。選択地点の標高には換算していません。",style=MaterialTheme.typography.bodySmall)
            if(rows.none { it.atStation(site.name)?.temperature!=null })
                Text("旧版の保存結果です。観測値を取得するには再計算してください。",color=MaterialTheme.colorScheme.primary)
        }
        Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            Metric.entries.forEach { m ->
                if(site!=null || m!=Metric.HUMIDITY)
                    FilterChip(state.metric.value==m,{ state.metric.value=m },{Text(m.label)})
            }
        }
    }
}

@Composable
internal fun StationHeader(site:String?) {
    Column {
        Text("時刻別データ（日本時間）　"+(site ?: "地点の推定値"),style=MaterialTheme.typography.titleMedium)
        Text("気圧 hPa ・ 気温 ℃"+if(site!=null) " ・ 湿度 %　— はデータなし" else "",style=MaterialTheme.typography.bodySmall)
        Text("行をタップして観測所の詳細を表示",style=MaterialTheme.typography.bodySmall)
        HorizontalDivider()
        TableRow(listOf("時刻","現地","海面","気温",if(site!=null) "湿度" else "局数"))
    }
}

@Composable
internal fun StationLine(row:Reading,station:String?) {
    if(station==null) {
        TableRow(listOf(row.time,row.local.observed(),row.sea.observed(),row.temp.observed(),row.count.toString()))
    } else {
        val s=row.atStation(station)
        TableRow(listOf(row.time,s?.pressure.observed(),s?.sea.observed(),s?.temperature.observed(),s?.humidity.observed(0)))
    }
}
