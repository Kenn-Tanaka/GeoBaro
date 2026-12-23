package jp.geobaro.app

import java.net.*
import java.time.*
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.*

object Core {
    init { System.loadLibrary("geobaro") }
    external fun adjust(sea:Double,seaTemp:Double,height:Double):DoubleArray?
    external fun elevation(sea: Double, seaTemp: Double, pressure: Double): Double
    external fun nearbyAt(lat: Double, lon: Double, date: Int, hhmm: Int, today: Boolean, excluded: Int, reference: Boolean): Array<String>?
    external fun stationAt(id: Int, date: Int, hhmm: Int): String?
    external fun estimate(lat: Double, lon: Double, height: Double, data: DoubleArray): DoubleArray?
}

val jst = ZoneId.of("Asia/Tokyo")
data class Point(val lat: Double, val lon: Double)
internal fun coordinateInput(query: String): Point? {
    val parts = query.trim().split(Regex("[,、，\\s]+"))
    if (parts.size != 2) return null
    val lat = parts[0].toDoubleOrNull() ?: return null
    val lon = parts[1].toDoubleOrNull() ?: return null
    return Point(lat, lon).takeIf { lat in 20.0..46.0 && lon in 122.0..154.0 }
}

internal fun observationAgeMinutes(day: LocalDate, time: String, now: ZonedDateTime): Long {
    val minutes = time.substringBefore(':').toLong() * 60 + time.substringAfter(':').toLong()
    return Duration.between(day.atStartOfDay(jst).plusMinutes(minutes), now).toMinutes()
}

data class Source(val name:String,val km:Double,val sea:Double,
    val pressure:Double?=null,val temperature:Double?=null,val humidity:Double?=null)
internal data class Observation(val sea:Double?,val temp:Double?,val pressure:Double?,val humidity:Double?)
data class Reading(val time: String, val local: Double, val sea: Double, val temp: Double, val count: Int, val seaTemp:Double,
    val method:String="",val sources:List<Source> = emptyList(),val gradient:Pair<Double,Double>?=null)

internal fun decodeReading(time:String, values:DoubleArray, names:List<String>,observations:List<Observation> = emptyList()):Reading {
    val count=values[3].toInt()
    require(values.size==8+count*3)
    val method=listOf("加重平面近似","逆距離加重","最寄り1局")[values[5].toInt()]
    val sources=List(count) { i ->
        val start=8+3*i
        val index=values[start].toInt()
        val obs=observations.getOrNull(index)
        Source(names[index],values[start+1],values[start+2],obs?.pressure,obs?.temp,obs?.humidity)
    }
    return Reading(time,values[0],values[1],values[2],count,values[4],method,sources,
        if(values[5]==0.0) values[6] to values[7] else null)
}
data class Report(
    val elevation: Double, val names: String, val rows: List<Reading>, val partial: Boolean, val offset: Double,
    val requestFailed: Boolean = false, val expectedRows: Int? = null
) {
    fun atHeight(h:Double):Report {
        if(h==offset) return this
        return copy(offset=h,rows=rows.mapNotNull { r ->
            val values=Core.adjust(r.sea,r.seaTemp,elevation+h)?.takeIf { it.size==2 } ?: return@mapNotNull null
            r.copy(local=values[0],temp=values[1])
        })
    }
}

private val limit = Semaphore(4)
suspend fun download(url: String, maxBytes: Int = 16 * 1024 * 1024) = withContext(Dispatchers.IO) {
    limit.withPermit {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 8000
            c.readTimeout = 12000
            c.setRequestProperty("User-Agent", "GeoBaro Android")
            val code = c.responseCode
            check(code in 200..299) { "HTTP $code" }
            val contentLength = c.contentLengthLong
            check(contentLength <= maxBytes) { "Response too large" }
            c.inputStream.use { input ->
                val buffer = java.io.ByteArrayOutputStream()
                val chunk = ByteArray(8192)
                while (true) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    check(buffer.size() + n <= maxBytes) { "Response too large" }
                    buffer.write(chunk, 0, n)
                }
                buffer.toByteArray()
            }
        } finally { c.disconnect() }
    }
}
private suspend fun fetch(url: String) = download(url).decodeToString()
suspend fun search(query: String): List<Pair<String, Point>> {
    val result = JSONArray(fetch("https://msearch.gsi.go.jp/address-search/AddressSearch?q="+URLEncoder.encode(query,"UTF-8")))
    return List(minOf(8,result.length())) {
        val item = result.getJSONObject(it)
        val xy = item.getJSONObject("geometry").getJSONArray("coordinates")
        item.getJSONObject("properties").getString("title") to Point(xy.getDouble(1), xy.getDouble(0))
    }
}

private typealias Values = Map<String, Observation>
private val observations by lazy { android.util.LruCache<String, Values>(96) }
private suspend fun observed(url: String, today: Boolean, complete: Boolean): Values {
    observations.get(url)?.let { return it }
    val data = if (today) realtime(fetch(url)) else hourly(fetch(url))
    if (complete && data.size == (if (today) 18 else 24)) observations.put(url,data)
    return data
}
private val row = Regex("(?is)<tr[^>]*>(.*?)</tr>")
private val cell = Regex("(?is)<td[^>]*>(.*?)</td>")
private val number = Regex("""^-?[0-9]+(?:[.][0-9]+)?""")
internal fun hourly(html: String): Values = buildMap {
    for (r in row.findAll(html)) {
        val fields = cell.findAll(r.groupValues[1]).take(8).map {
            it.groupValues[1].replace(Regex("<[^>]+>"), "").trim()
        }.toList()
        if (fields.size < 5) continue
        val hour = fields[0].toIntOrNull() ?: continue
        val sea = number.find(fields[2])?.value?.toDouble()?.takeIf { it in 800.0..1100.0 }
        val temp = number.find(fields[4])?.value?.toDouble()?.takeIf { it in -80.0..60.0 }
        val pressure=number.find(fields[1])?.value?.toDouble()?.takeIf { it in 300.0..1200.0 }
        val humidity=number.find(fields.getOrNull(7).orEmpty())?.value?.toDouble()?.takeIf { it in 0.0..100.0 }
        if (hour in 1..24 && (pressure != null || (sea != null && temp != null)))
            put(hour.toString().padStart(2,'0')+":00", Observation(sea,temp,pressure,humidity))
    }
}

internal fun realtime(json: String): Values = buildMap {
    val data = JSONObject(json)
    for (key in data.keys()) {
        val obs = data.getJSONObject(key)
        fun value(field: String): Double? {
            val a = obs.optJSONArray(field) ?: return null
            return a.optDouble(0).takeIf { it.isFinite() && a.optInt(1,-1) in 0..4 }
        }
        val sea = value("normalPressure")?.takeIf { it in 800.0..1100.0 }
        val temp = value("temp")?.takeIf { it in -80.0..60.0 }
        val pressure = value("pressure")?.takeIf { it in 300.0..1200.0 }
        if (key.length == 14 && (pressure != null || (sea != null && temp != null)))
            put(key.substring(8,10)+":"+key.substring(10,12), Observation(sea,temp,pressure,
                value("humidity")?.takeIf { it in 0.0..100.0 }))
    }
}

private const val amedas = "https://www.jma.go.jp/bosai/amedas/data"
internal suspend fun latestAmedasTime(): OffsetDateTime =
    OffsetDateTime.parse(fetch("$amedas/latest_time.txt").trim())

internal data class StationAtTime(
    val id: Int, val amedasId: String, val block: String, val prefecture: String, val name: String,
    val point: Point, val ground: Double?, val barometer: Double?
) {
    companion object {
        fun decode(value: String): StationAtTime {
            val fields = value.split('|')
            return StationAtTime(fields[0].toInt(),fields[1],fields[2],fields[3],fields[4],
                Point(fields[5].toDouble(),fields[6].toDouble()),fields[7].toDoubleOrNull(),fields[8].toDoubleOrNull())
        }
    }
}

internal fun dateKey(day: LocalDate): Int = day.year*10000+day.monthValue*100+day.dayOfMonth

internal data class ObservationSlot(val clock: String, val date: LocalDate, val hhmm: Int)
internal fun observationSlots(day: LocalDate, latest: OffsetDateTime?): List<ObservationSlot> {
    val end = latest?.atZoneSameInstant(jst)
    check(end == null || end.toLocalDate() == day) { "当日の速報はまだありません。" }
    val minutes = if (end == null) 60..1440 step 60 else 0..(end.hour*60+end.minute) step 10
    return minutes.map { minute ->
        val clock = "%02d:%02d".format(java.util.Locale.US,minute/60,minute%60)
        ObservationSlot(clock,if (minute==1440) day.plusDays(1) else day, (minute/60%24)*100+minute%60)
    }
}

internal fun nearbyAt(
    point: Point, date: LocalDate, hhmm: Int, realtime: Boolean, excluded: Int = -1, reference: Boolean = false
): List<StationAtTime> = Core.nearbyAt(point.lat,point.lon,dateKey(date),hhmm,realtime,excluded,reference)
    ?.map(StationAtTime::decode).orEmpty()

internal fun stationAt(id: Int, slot: ObservationSlot): StationAtTime? =
    Core.stationAt(id,dateKey(slot.date),slot.hhmm)?.let(StationAtTime::decode)

internal class ObservationDay(val date: LocalDate, val realtime: Boolean, val slots: List<ObservationSlot>) {
    private fun url(slot: ObservationSlot, station: StationAtTime): String {
        if (realtime) {
            val chunk = (slot.hhmm/100/3*3).toString().padStart(2,'0')
            return "$amedas/point/${station.amedasId}/${dateKey(date)}_$chunk.json"
        }
        return "https://www.data.jma.go.jp/obd/stats/etrn/view/hourly_s1.php?prec_no=${station.prefecture}&block_no=${station.block}&year=${date.year}&month=${date.monthValue}&day=${date.dayOfMonth}&view="
    }

    suspend fun load(requests: List<Pair<ObservationSlot,List<StationAtTime>>>): DayObservations {
        val downloads = linkedMapOf<String,Boolean>()
        val latestHour = if (realtime) slots.last().hhmm / 100 else 24
        for ((slot,stations) in requests) for (station in stations) {
            downloads[url(slot,station)] = !realtime || slot.hhmm/100/3 < latestHour/3
        }
        val data = coroutineScope {
            downloads.map { (url,complete) -> async {
                url to try { observed(url,realtime,complete) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { null }
            } }.awaitAll().toMap()
        }
        return DayObservations(data,::url)
    }
}

internal class DayObservations(
    private val data: Map<String,Values?>,
    private val url: (ObservationSlot,StationAtTime) -> String
) {
    val requestFailed get() = data.values.any { it == null }

    fun value(slot: ObservationSlot, station: StationAtTime): Observation? =
        data[url(slot,station)]?.get(slot.clock)

    fun estimate(point: Point, height: Double, slot: ObservationSlot, stations: List<StationAtTime>): Reading? {
        val names = mutableListOf<String>()
        val values = mutableListOf<Observation>()
        val inputs = mutableListOf<Double>()
        for (station in stations) {
            val observation = value(slot,station) ?: continue
            val ground = station.ground ?: continue
            val sea = observation.sea ?: continue
            val temp = observation.temp ?: continue
            inputs.addAll(listOf(station.point.lat,station.point.lon,ground,sea,temp))
            names.add(station.name)
            values.add(observation)
        }
        if (inputs.isEmpty()) return null
        return Core.estimate(point.lat,point.lon,height,inputs.toDoubleArray())
            ?.let { decodeReading(slot.clock,it,names,values) }
    }
}

internal suspend fun observationDay(day: LocalDate, realtime: Boolean): ObservationDay =
    ObservationDay(day,realtime,observationSlots(day,if (realtime) latestAmedasTime() else null))

internal suspend fun groundElevation(p: Point): Double? =
    JSONObject(fetch("https://cyberjapandata2.gsi.go.jp/general/dem/scripts/getelevation.php?lat=${p.lat}&lon=${p.lon}&outtype=JSON"))
        .optDouble("elevation").takeIf(Double::isFinite)

suspend fun report(p: Point, day: LocalDate, offset: Double, manual: Double?, today: Boolean = day == LocalDate.now(jst)) =
    withContext(Dispatchers.Default) {
        val elevation = manual ?: groundElevation(p) ?: error("標高を取得できません。標高を手入力してください。")
        val times = observationDay(day,today)
        val candidates = times.slots.map { slot -> slot to nearbyAt(p,slot.date,slot.hhmm,today) }
        check(candidates.any { it.second.isNotEmpty() }) {
            "観測時刻に位置・標高が分かる観測所が100 km以内にありません。"
        }
        val observations = times.load(candidates)
        var partial = observations.requestFailed
        val rows = candidates.mapNotNull { (slot,stations) ->
            val row = observations.estimate(p,elevation+offset,slot,stations)
            if (row == null || row.count < stations.size) partial = true
            row
        }
        check(rows.isNotEmpty()) { "有効な観測値がありません。日付や通信状況をご確認ください。" }
        val names = rows.flatMap { reading -> reading.sources.map { it.name } }.distinct().joinToString("・")
        Report(elevation,names,rows,partial,offset,observations.requestFailed,times.slots.size)
    }
