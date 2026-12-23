package jp.geobaro.app

import androidx.core.database.sqlite.transaction

import android.content.Context
import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.AtomicFile
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.io.File
import java.time.LocalDate
import java.util.Locale
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

internal const val ARCHIVE_LIMIT = 100

data class SavedDay(val day:LocalDate,val point:Point,val report:Report,val interval:Int,val manual:String) {
    val location get()=String.format(Locale.US,"%.6f, %.6f",point.lat,point.lon)
    val key get()="$day $location"
    fun encode():JSONObject {
        val data=JSONArray()
        for(r in report.rows) {
            val sources=JSONArray()
            r.sources.forEach { sources.put(JSONArray(listOf(it.name,it.km,it.sea,it.pressure,it.temperature,it.humidity))) }
            val row=JSONArray(listOf(r.time,r.local,r.sea,r.temp,r.count,r.seaTemp,r.method)).put(sources)
            r.gradient?.let { row.put(it.first).put(it.second) }
            data.put(row)
        }
        return JSONObject().put("day",day.toString()).put("lat",point.lat).put("lon",point.lon)
            .put("elevation",report.elevation).put("names",report.names).put("offset",report.offset)
            .put("partial",report.partial).put("interval",interval).put("manual",manual).put("rows",data)
            .put("requestFailed",report.requestFailed).put("expectedRows",report.expectedRows)
    }

    companion object {
        fun decode(obj:JSONObject):SavedDay {
            val data=obj.getJSONArray("rows")
            require(data.length() in 1..144)
            val rows=List(data.length()) { i ->
                val r=data.getJSONArray(i)
                val sources=r.getJSONArray(7)
                Reading(r.getString(0),r.getDouble(1),r.getDouble(2),r.getDouble(3),r.getInt(4),
                    r.getDouble(5),r.getString(6),List(sources.length()) { j ->
                        val s=sources.getJSONArray(j)
                        fun optional(index:Int,range:ClosedFloatingPointRange<Double>):Double? =
                            if(s.isNull(index)) null else s.getDouble(index).also { require(it in range) }
                        Source(s.getString(0),s.getDouble(1),s.getDouble(2),
                            optional(3,300.0..1200.0),optional(4,-80.0..60.0),optional(5,0.0..100.0))
                    },if(r.length()==10) r.getDouble(8) to r.getDouble(9) else null)
            }
            return SavedDay(LocalDate.parse(obj.getString("day")),Point(obj.getDouble("lat"),obj.getDouble("lon")),
                Report(obj.getDouble("elevation"),obj.getString("names"),rows,obj.getBoolean("partial"),
                    obj.getDouble("offset"),obj.optBoolean("requestFailed"),
                    obj.optInt("expectedRows").takeIf { it in rows.size..144 }),
                obj.getInt("interval"),obj.getString("manual"))
        }
    }
}

internal fun SavedDay.needsRetry(today: LocalDate): Boolean =
    day <= today && (report.partial || interval == 10)

internal fun canReplaceAfterRetry(old: SavedDay, updated: SavedDay): Boolean {
    if (old.key != updated.key || updated.report.requestFailed) return false
    val before = old.report
    val after = updated.report
    // An hourly archive replaces a saved same-day 10-minute snapshot only when all hours are available.
    if (old.interval != updated.interval) {
        return old.interval == 10 && updated.interval == 60 && !after.partial && after.rows.size == 24
    }
    if (!before.partial && after.partial) return false
    val byTime = after.rows.associateBy { it.time }
    if (before.rows.any { (byTime[it.time]?.count ?: 0) < it.count }) return false
    return (before.partial && !after.partial) || (before.requestFailed && !after.requestFailed) ||
        after.rows.size > before.rows.size || before.rows.any { byTime.getValue(it.time).count > it.count }
}

internal suspend fun retrySavedDay(entry: SavedDay, today: LocalDate = LocalDate.now(jst)): SavedDay {
    val realtime = entry.day == today
    val updated = report(entry.point,entry.day,entry.report.offset,entry.report.elevation,today=realtime)
    return entry.copy(report=updated,interval=if (realtime) 10 else 60)
}

internal class Archive(context:Context) {
    private val storage = context.noBackupFilesDir
    private val helper = object : SQLiteOpenHelper(context,File(storage,"reports.db").absolutePath,null,1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE reports (entry_key TEXT PRIMARY KEY NOT NULL, payload TEXT NOT NULL)")
            val legacy = AtomicFile(File(storage,"reports-v1.json"))
            val data = try { JSONArray(legacy.readFully().decodeToString()) }
                catch (_: java.io.FileNotFoundException) { return }
            for (index in 0 until data.length()) {
                val entry = SavedDay.decode(data.getJSONObject(index))
                insert(db,entry)
            }
        }
        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            error("保存結果データベースの形式に対応していません。")
        }
    }

    private fun insert(db: SQLiteDatabase, entry: SavedDay) {
        db.insertWithOnConflict("reports",null,ContentValues().apply {
            put("entry_key",entry.key)
            put("payload",entry.encode().toString())
        },SQLiteDatabase.CONFLICT_REPLACE).also { check(it != -1L) { "保存できませんでした。" } }
    }

    private fun count(db: SQLiteDatabase): Long = android.database.DatabaseUtils.queryNumEntries(db,"reports")

    private fun find(db: SQLiteDatabase, key: String): SavedDay? =
        db.query("reports",arrayOf("payload"),"entry_key = ?",arrayOf(key),null,null,null).use {
            if (it.moveToFirst()) SavedDay.decode(JSONObject(it.getString(0))) else null
        }

    @Synchronized fun read(): List<SavedDay> {
        val db = helper.readableDatabase
        return db.query("reports",arrayOf("payload"),null,null,null,null,"entry_key DESC").use { cursor ->
            buildList { while (cursor.moveToNext()) add(SavedDay.decode(JSONObject(cursor.getString(0)))) }
        }
    }
    @Synchronized fun addIfAbsent(entry:SavedDay):Boolean {
        val db = helper.writableDatabase
        if (find(db,entry.key) != null) return false
        update(entry,false)
        return true
    }

    @Synchronized fun update(entry:SavedDay,delete:Boolean) {
        val db = helper.writableDatabase
        if (delete) db.delete("reports","entry_key = ?",arrayOf(entry.key))
        else {
            check(find(db,entry.key) != null || count(db) < ARCHIVE_LIMIT) {
                "保存上限は${ARCHIVE_LIMIT}件です。不要な結果を削除してください。"
            }
            insert(db,entry)
        }
    }

    @Synchronized fun replaceAfterRetry(expected: SavedDay, candidate: SavedDay): Boolean {
        val db = helper.writableDatabase
        if (!canReplaceAfterRetry(expected,candidate) || find(db,expected.key) != expected) return false
        insert(db,candidate)
        return true
    }

    @Synchronized fun replace(next:List<SavedDay>) {
        require(next.size<=ARCHIVE_LIMIT)
        val db = helper.writableDatabase
        db.transaction {
            db.delete("reports",null,null)
            next.forEach { insert(db,it) }
        }
    }
}

internal data class Difference(val time:String,val current:Double,val other:Double) {
    val delta get()=current-other
}
internal fun sharedStations(a:SavedDay,b:SavedDay):List<String> {
    val names=b.report.rows.flatMap { it.sources }.map { it.name }.toSet()
    return a.report.rows.flatMap { it.sources }.sortedBy { it.km }
        .map { it.name }.distinct().filter { it in names }
}

internal fun differences(a:SavedDay,b:SavedDay,station:String?=null,metric:Metric=Metric.PRESSURE):List<Difference> {
    require(a.location==b.location && a.day!=b.day)
    val target=a.report.elevation+a.report.offset
    val adjust=station==null && (metric==Metric.PRESSURE || metric==Metric.TEMP)
    val second=if(adjust) b.report.atHeight(target-b.report.elevation) else b.report
    val other=second.rows.associateBy { it.time }
    return a.report.rows.mapNotNull { row ->
        val right=other[row.time] ?: return@mapNotNull null
        val leftValue=metric.value(row,station) ?: return@mapNotNull null
        val rightValue=metric.value(right,station) ?: return@mapNotNull null
        Difference(row.time,leftValue,rightValue)
    }
}

internal class HistoryState(private val store: Archive, private val scope: CoroutineScope) {
    var entries by mutableStateOf<List<SavedDay>?>(null)
        private set
    var notice by mutableStateOf("")
        private set
    var working by mutableStateOf(false)
        private set
    var retrying by mutableStateOf<SavedDay?>(null)
        private set
    private val operations = Mutex()

    fun update(entry: SavedDay? = null, delete: Boolean = false) {
        scope.launch {
            operations.withLock {
                working = true
                try {
                    entries = withContext(Dispatchers.IO) {
                        if (entry != null) store.update(entry,delete)
                        store.read()
                    }
                    notice = when {
                        entry == null -> ""
                        delete -> "削除しました"
                        else -> "端末内に保存しました"
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    notice = e.message.orEmpty().takeIf { e is IllegalStateException && it.isNotBlank() }
                        ?: "保存データを読み書きできませんでした。"
                } finally {
                    working = false
                }
            }
        }
    }

    fun retry(entry: SavedDay) {
        if (working) return
        scope.launch {
            operations.withLock {
                working = true
                retrying = entry
                notice = "${entry.day} のデータを再取得中…"
                try {
                    val downloaded = retrySavedDay(entry)
                    val improved = withContext(Dispatchers.IO) { store.replaceAfterRetry(entry,downloaded) }
                    if (improved) entries = withContext(Dispatchers.IO) { store.read() }
                    notice = if (improved) "再取得したデータで保存結果を更新しました。"
                        else "改善したデータを確認できなかったため、以前の保存結果を保持しました。"
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    notice = "再取得に失敗しました。保存結果は保持しました。"
                } finally {
                    retrying = null
                    working = false
                }
            }
        }
    }
}

@Composable
internal fun HistoryFilters(
    locations: List<String>, selected: String?, onLocation: (String?) -> Unit,
    incomplete: Boolean, onIncomplete: (Boolean) -> Unit, newestFirst: Boolean, onSort: (Boolean) -> Unit
) {
    var open by remember { mutableStateOf(false) }
    Column {
        Box {
            OutlinedButton({open=true},enabled=locations.isNotEmpty()) { Text(selected ?: "すべての地点") }
            DropdownMenu(open,{open=false}) {
                DropdownMenuItem({Text("すべての地点")},{onLocation(null);open=false})
                for (location in locations) {
                    DropdownMenuItem({Text(location)},{onLocation(location);open=false})
                }
            }
        }
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            FilterChip(incomplete,{onIncomplete(!incomplete)},{Text("速報・部分取得のみ")})
            FilterChip(newestFirst,{onSort(!newestFirst)},{Text(if (newestFirst) "新しい順" else "古い順")})
        }
    }
}

internal fun LazyListScope.historyItems(
    history: HistoryState,
    visibleEntries: List<SavedDay>,
    today: LocalDate,
    current: SavedDay?,
    onCompare: (SavedDay) -> Unit,
    onDaily: (List<SavedDay>) -> Unit,
    onOpen: (SavedDay) -> Unit,
    onDelete: (SavedDay) -> Unit,
    onRetry: (SavedDay) -> Unit
) {
    val entries = history.entries
    item {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text("保存結果" + (entries?.let { " ${it.size} / ${ARCHIVE_LIMIT}件" } ?: ""),
                style = MaterialTheme.typography.titleMedium)
            FilledTonalButton({ onDaily(visibleEntries) },
                enabled = !history.working && visibleEntries.isNotEmpty()) { Text("日別集計") }
        }
        if (history.retrying != null) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (history.notice.isNotBlank()) Text(history.notice)
        if (entries.isNullOrEmpty() && history.notice.isBlank()) {
            Text(if (entries == null) "読み込み中…" else "測定画面で保存した結果がここに表示されます。")
        }
        if (!entries.isNullOrEmpty() && visibleEntries.isEmpty()) Text("条件に合う保存結果がありません。")
        else if (!entries.isNullOrEmpty() && entries.size != visibleEntries.size) {
            Text("${visibleEntries.size}件を表示",style=MaterialTheme.typography.bodySmall)
        }
    }
    items(visibleEntries, key = { it.key }) { saved ->
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(start = 16.dp, top = 12.dp, end = 16.dp)) {
                Text("${saved.day}　${saved.report.rows.last().time} JSTまで",
                    style = MaterialTheme.typography.titleMedium)
                Text(saved.location, style = MaterialTheme.typography.bodyMedium)
                val status = when {
                    saved.report.requestFailed -> "部分取得（取得エラーあり）"
                    saved.report.partial -> if (saved.interval == 10) "速報（欠測あり）" else "部分取得"
                    saved.interval == 10 -> "速報"
                    else -> "毎時値"
                }
                val expected = saved.report.expectedRows ?: if (saved.interval == 60) 24 else null
                Text("$status　有効 ${saved.report.rows.size}" + (expected?.let { " / $it 時刻" } ?: " 時刻"),
                    style=MaterialTheme.typography.bodyMedium)
                Text("標高 ${saved.report.elevation} m ＋ 地上高 ${saved.report.offset} m",
                    style = MaterialTheme.typography.bodySmall)
                Row {
                    TextButton({ onOpen(saved) }) { Text("開く") }
                    if (current != null && current.location == saved.location && current.day != saved.day)
                        TextButton({ onCompare(saved) }) { Text("比較") }
                    TextButton({ onDelete(saved) }, enabled = !history.working) {
                        Text("削除", color = MaterialTheme.colorScheme.error)
                    }
                }
                if (saved.needsRetry(today)) {
                    TextButton({onRetry(saved)},enabled=!history.working) {
                        Text(if (history.retrying?.key == saved.key) "再取得中…" else "再取得")
                    }
                }
            }
        }
    }
}
