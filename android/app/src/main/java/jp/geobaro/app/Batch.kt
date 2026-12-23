package jp.geobaro.app

import android.app.DatePickerDialog
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import java.time.LocalDate
import java.util.Locale

internal val earliestBatchDay:LocalDate=LocalDate.of(1961,1,1)

internal data class BatchPlan(val pending:List<LocalDate>,val skipped:Int,val slots:Int,val retries:Map<LocalDate,SavedDay>) {
    val newCount get()=pending.size-retries.size
    val fits get()=newCount<=slots
}

internal fun planDays(
    point:Point,end:LocalDate,count:Int,existing:List<SavedDay>,today:LocalDate,includePartial:Boolean=false
):BatchPlan {
    require(count in 1..20 && end<today && end.minusDays(count-1L)>=earliestBatchDay)
    val key=String.format(Locale.US,"%.6f, %.6f",point.lat,point.lon)
    val saved=existing.filter { it.location==key }.associateBy { it.day }
    val dates=List(count) { end.minusDays(it.toLong()) }
    val retries=if(includePartial) saved.filter { (day,entry) -> day in dates && entry.needsRetry(today) } else emptyMap()
    val pending=dates.filter { it !in saved || it in retries }
    return BatchPlan(pending,count-pending.size,(ARCHIVE_LIMIT-existing.size).coerceAtLeast(0),retries)
}

internal class Batch(private val scope:CoroutineScope) {
    var open by mutableStateOf(false)
    var end by mutableStateOf(LocalDate.now(jst).minusDays(1))
    var days by mutableIntStateOf(3)
    var running by mutableStateOf(false)
    var includePartial by mutableStateOf(false)
    var archiveData by mutableStateOf<List<SavedDay>?>(null)
    var message by mutableStateOf("")
    var savedCount by mutableIntStateOf(0)
    var failed by mutableStateOf(listOf<LocalDate>())
    var partial by mutableStateOf(listOf<LocalDate>())
    var retained by mutableStateOf(listOf<LocalDate>())
    var total by mutableIntStateOf(0)
    var progress by mutableIntStateOf(0)
    private var job:Job?=null

    fun show(date:LocalDate,archive:Archive) {
        end=date.coerceIn(earliestBatchDay,LocalDate.now(jst).minusDays(1))
        days=minOf(3,(end.toEpochDay()-earliestBatchDay.toEpochDay()+1).toInt())
        open=true
        includePartial=false
        archiveData=null
        clearStatus()
        job=scope.launch {
            try { archiveData=withContext(Dispatchers.IO) { archive.read() } }
            catch(e:CancellationException) { throw e }
            catch(_:Exception) { message="保存結果を読み込めません。" }
        }
    }
    fun clearStatus() {
        savedCount=0; progress=0; total=0
        message=""; failed=emptyList(); partial=emptyList(); retained=emptyList()
    }
    fun close() {
        if(!running) { job?.cancel();open=false;archiveData=null }
    }
    fun stop() { job?.cancel() }

    fun start(archive:Archive,point:Point,height:Double,manual:String,onChange:()->Unit) {
        if(running) return
        val plan=planDays(point,end,days,archiveData ?: return,LocalDate.now(jst),includePartial)
        if(!plan.fits || plan.pending.isEmpty()) return
        clearStatus()
        total=plan.pending.size
        running=true
        job=scope.launch {
            try {
                var elevation=manual.toDoubleOrNull()
                for((index,date) in plan.pending.withIndex()) {
                    if(index>0) delay(900)
                    ensureActive()
                    message="$date を取得中　${index+1} / $total"
                    val existing=plan.retries[date]
                    val entry=try {
                        if(existing!=null) retrySavedDay(existing)
                        else {
                            val result=report(point,date,height,elevation,today=false)
                            elevation=result.elevation
                            SavedDay(date,point,result,60,manual)
                        }
                    }
                    catch(e:CancellationException) { throw e }
                    catch(e:Exception) {
                        failed=failed+date
                        progress++
                        if(e is IllegalStateException && e.message?.contains("標高を取得")==true) {
                            message=e.message.orEmpty()
                            return@launch
                        }
                        continue
                    }
                    ensureActive()
                    withContext(NonCancellable) {
                        val saved=withContext(Dispatchers.IO) {
                            if(existing==null) archive.addIfAbsent(entry) else archive.replaceAfterRetry(existing,entry)
                        }
                        if(saved) {
                            archiveData=listOf(entry)+archiveData.orEmpty().filterNot { it.key==entry.key }
                            savedCount++
                            if(entry.report.partial) partial=partial+date
                        } else retained=retained+date
                        progress++
                    }
                }
                message=if(failed.isEmpty()) "取得処理が完了しました。" else "取得できない日がありました。"
            } catch(e:CancellationException) {
                message="中止しました。保存済みの結果は残ります。"
                throw e
            } catch(_:Exception) { message="保存に失敗しました。空き容量を確認してください。" }
            finally {
                running=false
                if(savedCount>0) onChange()
            }
        }
    }
}

@Composable
internal fun BatchDialog(state:Workspace,archive:Archive) {
    val batch=state.batch
    if(!batch.open) return
    val context=LocalContext.current
    val point=state.point.value
    val height=state.height.value.toDoubleOrNull()
    val manual=state.manual.value
    val valid=height!=null && height in 0.0..1000.0 &&
        (manual.isBlank() || manual.toDoubleOrNull()?.let { it in -500.0..5000.0 }==true)
    val start=batch.end.minusDays(batch.days-1L)
    val plan=batch.archiveData?.let { planDays(point,batch.end,batch.days,it,LocalDate.now(jst),batch.includePartial) }
    val busy=batch.running
    AlertDialog(onDismissRequest={batch.close()},title={Text("過去データの一括取得")},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text(String.format(Locale.US,"%.6f, %.6f",point.lat,point.lon))
            Text("標高 ${if(manual.isBlank()) "自動" else "$manual m"}　地上高 ${state.height.value} m")
            Text("昨日までの毎時値を1日ずつ端末に保存します。",style=MaterialTheme.typography.bodySmall)
            OutlinedButton({
                DatePickerDialog(context,{_,y,m,d ->
                    batch.end=LocalDate.of(y,m+1,d).coerceIn(earliestBatchDay,LocalDate.now(jst).minusDays(1))
                    batch.days=minOf(batch.days,(batch.end.toEpochDay()-earliestBatchDay.toEpochDay()+1).toInt())
                    batch.clearStatus()
                },batch.end.year,batch.end.monthValue-1,batch.end.dayOfMonth).apply {
                    datePicker.maxDate=LocalDate.now(jst).minusDays(1).atTime(23,59).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
                    datePicker.minDate=earliestBatchDay.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
                }.show()
            },enabled=!busy) { Text("終了日　${batch.end}") }
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically) {
                FilledTonalButton({batch.days--;batch.clearStatus()},enabled=!busy && batch.days>1) { Text("−") }
                Text("${batch.days}日間")
                FilledTonalButton({batch.days++;batch.clearStatus()},enabled=!busy && batch.days<20 && start>earliestBatchDay) { Text("＋") }
            }
            Text("$start ～ ${batch.end}")
            Row(verticalAlignment=Alignment.CenterVertically) {
                Checkbox(batch.includePartial,{batch.includePartial=it;batch.clearStatus()},enabled=!busy)
                Text("速報・部分取得の日も再取得")
            }
            if(batch.includePartial) Text("取得状況が改善した日を更新します。速報は全24時刻の毎時値が揃うと置き換えます。",
                style=MaterialTheme.typography.bodySmall)
            if(!valid) Text("元の画面で標高と地上高を確認してください。",color=MaterialTheme.colorScheme.error)
            if(plan!=null && !busy) {
                Text("新規 ${plan.newCount}日　再取得 ${plan.retries.size}日　対象外 ${plan.skipped}日\n空き ${plan.slots}件（上限${ARCHIVE_LIMIT}件）")
                if(!plan.fits) Text("空きが足りません。日数を減らしてください。",color=MaterialTheme.colorScheme.error)
            }
            if(busy) LinearProgressIndicator(progress={batch.progress.toFloat()/batch.total},modifier=Modifier.fillMaxWidth())
            if(batch.message.isNotEmpty()) Text(batch.message)
            if(batch.total>0) Text("今回の保存 ${batch.savedCount}件　失敗 ${batch.failed.size}件")
            if(batch.partial.isNotEmpty()) Text("欠測を含む日　"+batch.partial.joinToString("、"),style=MaterialTheme.typography.bodySmall)
            if(batch.failed.isNotEmpty()) Text("取得失敗　"+batch.failed.joinToString("、"),color=MaterialTheme.colorScheme.error)
            if(batch.retained.isNotEmpty()) Text("既存結果を保持　"+batch.retained.joinToString("、"),style=MaterialTheme.typography.bodySmall)
            if(!busy && plan!=null && plan.skipped+plan.retries.size+batch.savedCount>0) {
                TextButton({
                    val key=String.format(Locale.US,"%.6f, %.6f",point.lat,point.lon)
                    state.daily.value=batch.archiveData.orEmpty().filter { it.location==key && it.day in start..batch.end }
                    batch.close()
                }) { Text("この期間の日別集計") }
            }
        }
    },confirmButton={
        if(busy) Button({batch.stop()}) { Text("中止") }
        else Button({batch.start(archive,point,requireNotNull(height),manual) { state.revision.intValue++ }},
            enabled=valid && plan!=null && plan.fits && plan.pending.isNotEmpty()) { Text("取得して保存") }
    },dismissButton={if(!busy) TextButton({batch.close()}) { Text("閉じる") }})
}
