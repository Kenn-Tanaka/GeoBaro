package jp.geobaro.app

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.util.Locale

private const val MAX_BYTES=24*1024*1024
internal const val PLACE_LIMIT=500

internal fun placesFit(existing:Set<String>, incoming:Set<String>):Boolean =
    existing.size + incoming.count { it !in existing } <= PLACE_LIMIT

internal data class Backup(val places:Map<String,String>,val reports:List<SavedDay>) {
    fun encode():ByteArray {
        val obj=JSONObject().put("format","GeoBaro.Android").put("version",1)
            .put("places",JSONObject(places)).put("reports",JSONArray(reports.map { it.encode() }))
        return obj.toString().encodeToByteArray().also { require(it.size<=MAX_BYTES) }
    }
    fun additions(existing:Backup)=Backup(places.filterKeys { it !in existing.places },
        reports.filterNot { candidate -> existing.reports.any { it.key==candidate.key } })
    val count get()=places.size+reports.size
    val summary get()="地点 ${places.size} 件・結果 ${reports.size} 件"
}

private fun validateAltitude(manual:String) {
    require(manual.isBlank() || (manual.toDoubleOrNull()?.let { it in -500.0..5000.0 } == true))
}

private fun validateReport(saved:SavedDay) {
    val r=saved.report
    require(saved.day.year in 1..9999 && saved.point.lat in 20.0..46.0 && saved.point.lon in 122.0..154.0)
    require(saved.interval==10 || saved.interval==60)
    require(r.elevation in -500.0..5000.0 && r.offset in 0.0..1000.0)
    validateAltitude(saved.manual)
    val stationName=Regex("""[\p{L}\p{N}・ー（）() 　]{1,120}""")
    val stationNames=Regex("""[\p{L}\p{N}・ー（）() 　]{1,512}""")
    require(stationNames.matches(r.names))
    var previous=-1
    for(row in r.rows) {
        require(row.time.matches(Regex("""(?:[01][0-9]|2[0-3]):[0-5][0-9]|24:00""")))
        val minute=row.minute()
        require(minute>previous && minute%saved.interval==0)
        previous=minute
        require(row.count in 1..6 && row.sources.size==row.count)
        require(row.local in 100.0..1300.0 && row.sea in 800.0..1100.0)
        require(row.temp in -160.0..120.0 && row.seaTemp in -100.0..120.0)
        require(row.method in setOf("最寄り1局","逆距離加重","加重平面近似"))
        row.gradient?.let { require(it.first.isFinite() && it.second.isFinite()) }
        row.sources.forEach { require(stationName.matches(it.name) && it.km in 0.0..100.0 && it.sea in 800.0..1100.0) }
    }
}

internal fun decodeBackup(bytes:ByteArray):Backup {
    require(bytes.size<=MAX_BYTES)
    val obj=JSONObject(bytes.decodeToString(throwOnInvalidSequence=true))
    require(obj.getString("format")=="GeoBaro.Android" && obj.get("version")==1)
    val data=obj.getJSONObject("places")
    require(data.length()<=PLACE_LIMIT)
    val places=data.keys().asSequence().associateWith { key ->
        val xy=key.split(",")
        require(xy.size==2)
        val lat=xy[0].toDoubleOrNull()
        val lon=xy[1].toDoubleOrNull()
        require(lat!=null && lon!=null && lat in 20.0..46.0 && lon in 122.0..154.0)
        require(key==String.format(Locale.US,"%.6f,%.6f",lat,lon))
        val value=JSONObject(data.getString(key))
        require(value.getString("name").length in 1..48)
        val height=value.getString("height").toDoubleOrNull()
        require(height!=null && height in 0.0..1000.0)
        validateAltitude(value.getString("manual"))
        val layer=value.getString("layer")
        require(layer in setOf("std","pale","relief"))
        require(value.getInt("zoom") in 5..(if(layer=="relief") 15 else 18))
        value.toString()
    }
    val reports=obj.getJSONArray("reports")
    require(reports.length()<=ARCHIVE_LIMIT)
    val days=List(reports.length()) { SavedDay.decode(reports.getJSONObject(it)).also(::validateReport) }
    require(days.distinctBy { it.key }.size==days.size)
    return Backup(places,days)
}

private fun localBackup(context:Context,archive:Archive):Backup {
    val places=context.getSharedPreferences("places",0).all.mapValues { (key,raw) ->
        if(raw is String) raw else JSONObject().put("name",key).put("height","0").put("manual","")
            .put("query","").put("zoom",14).put("layer","std").toString()
    }
    return Backup(places,archive.read())
}

private fun restore(context:Context,archive:Archive,incoming:Backup):Backup = synchronized(archive) {
    val local=localBackup(context,archive)
    val extra=incoming.additions(local)
    check(placesFit(local.places.keys,extra.places.keys)) { "保存地点の上限${PLACE_LIMIT}件を超えます。" }
    check(local.reports.size+extra.reports.size<=ARCHIVE_LIMIT) { "保存結果の上限${ARCHIVE_LIMIT}件を超えます。" }
    if(extra.reports.isNotEmpty()) archive.replace(extra.reports+local.reports)
    if(extra.places.isNotEmpty()) {
        val editor=context.getSharedPreferences("places",0).edit()
        extra.places.forEach { (k,v) -> editor.putString(k,v) }
        if(!editor.commit()) {
            archive.replace(local.reports)
            // KTX edit does not return the disk write result needed for rollback.
            val restored = context.getSharedPreferences("places",0).edit().apply {
                extra.places.keys.forEach { remove(it) }
            }.commit()
            check(restored) { "保存地点の復元を取り消せませんでした。空き容量を確認してください。" }
            error("保存できませんでした。空き容量を確認してください。")
        }
    }
    extra
}

@Composable
internal fun BackupPanel(state:Workspace,archive:Archive) {
    val context=LocalContext.current.applicationContext
    val scope=rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var incoming by remember { mutableStateOf<Backup?>(null) }
    var local by remember { mutableStateOf<Backup?>(null) }
    fun task(action:suspend ()->Unit) {
        busy=true
        message=""
        scope.launch {
            try { action() }
            catch(e:CancellationException) { throw e }
            catch(e:Exception) { message="処理できませんでした。GeoBaroのバックアップ形式、ファイルの権限、空き容量を確認してください。" }
            finally { busy=false }
        }
    }
    fun refresh()=task { local=withContext(Dispatchers.IO) { localBackup(context,archive) } }
    val create=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if(uri!=null) task {
            val summary=withContext(Dispatchers.IO) {
                val snapshot=localBackup(context,archive)
                val bytes=snapshot.encode()
                decodeBackup(bytes)
                requireNotNull(context.contentResolver.openOutputStream(uri,"wt")).use { it.write(bytes) }
                snapshot.summary
            }
            message="バックアップを保存しました。$summary"
        }
    }
    val open=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null) task {
            incoming=withContext(Dispatchers.IO) {
                val buffer=java.io.ByteArrayOutputStream()
                requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                    val part=ByteArray(8192)
                    while(true) {
                        val n=input.read(part)
                        if(n<0) break
                        require(buffer.size()+n<=MAX_BYTES)
                        buffer.write(part,0,n)
                    }
                }
                decodeBackup(buffer.toByteArray())
            }
        }
    }
    if(!state.backupOpen.value) return
    LaunchedEffect(Unit) { refresh() }
    fun close() { if(!busy) { state.backupOpen.value=false;incoming=null;message="";local=null } }
    AlertDialog(onDismissRequest={close()},title={Text("バックアップと復元")},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            if(busy) LinearProgressIndicator()
            local?.let { current ->
                Text("端末内　${current.summary}")
                val data=incoming
                if(data==null) {
                    Text("地点名・座標・検索語・計算結果を暗号化されていないJSONに保存します。保存先と共有先にご注意ください。通知設定は含みません。")
                    Button({create.launch("GeoBaro-backup-${LocalDate.now(jst)}.json")},enabled=!busy && current.count>0) { Text("ファイルに保存") }
                    OutlinedButton({open.launch(arrayOf("application/json","text/plain","application/octet-stream"))},enabled=!busy) { Text("復元するファイルを選ぶ") }
                } else {
                    val extra=data.additions(current)
                    val reportsFit=extra.reports.size+current.reports.size<=ARCHIVE_LIMIT
                    val fits=placesFit(current.places.keys,extra.places.keys)
                    Text("追加　${extra.summary}")
                    Text("重複 ${data.count-extra.count} 件は端末の内容を維持します。")
                    if(!fits) Text("保存地点が上限${PLACE_LIMIT}件を超えるため復元できません。",color=MaterialTheme.colorScheme.error)
                    if(!reportsFit) Text("保存結果が上限${ARCHIVE_LIMIT}件を超えるため復元できません。",color=MaterialTheme.colorScheme.error)
                    Button({task {
                        val added=withContext(Dispatchers.IO) { restore(context,archive,data) }
                        state.revision.intValue++
                        incoming=null
                        local=withContext(Dispatchers.IO) { localBackup(context,archive) }
                        message="復元しました。"+added.summary
                    }},enabled=!busy && fits && reportsFit && extra.count>0) { Text("追加して復元") }
                    TextButton({incoming=null},enabled=!busy) { Text("戻る") }
                }
            }
            if(message.isNotEmpty()) Text(message)
        }
    },confirmButton={TextButton({close()},enabled=!busy) { Text("閉じる") }})
}
