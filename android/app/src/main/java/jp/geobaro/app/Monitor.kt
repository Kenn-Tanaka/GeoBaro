package jp.geobaro.app

import androidx.core.content.edit

import android.app.*
import android.app.job.*
import android.appwidget.*
import android.content.*
import android.widget.RemoteViews
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.*
import kotlin.math.abs
import org.json.JSONObject

private const val JOB=104
private const val CHANNEL="pressure"
internal fun Context.monitor()=getSharedPreferences("monitor",Context.MODE_PRIVATE)
private fun Context.openApp()=PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java),
    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

class PressureWidget: AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = refresh(context)
    companion object {
        fun refresh(context: Context) {
            val prefs=context.monitor()
            val views=RemoteViews(context.packageName,R.layout.barometer)
            views.setOnClickPendingIntent(R.id.panel,context.openApp())
            if (prefs.contains("stamp")) {
                views.setTextViewText(R.id.stamp,context.getString(R.string.app_name)+"　"+prefs.getString("stamp",""))
                views.setTextViewText(R.id.pressure,prefs.getString("reading",""))
                views.setTextViewText(R.id.site,prefs.getString("site",""))
            }
            AppWidgetManager.getInstance(context).updateAppWidget(ComponentName(context,PressureWidget::class.java),views)
        }
    }
}

internal fun siteLabel(p: Point, h: Double)=String.format(Locale.US,"%.4f, %.4f  /  %.1f m",p.lat,p.lon,h)

internal fun Context.snapshot(p: Point,h: Double,stamp: String,value: Double) {
    monitor().edit {
        putString("stamp",stamp)
        putString("site",siteLabel(p,h))
        putString("reading",String.format(Locale.US,"%.1f hPa",value))
    }
    PressureWidget.refresh(this)
}

internal fun Context.watch(p: Point?,h: Double=0.0,threshold: Int=3): Boolean {
    val scheduler=getSystemService(JobScheduler::class.java)
    if (p==null) {
        monitor().edit { remove("target").remove("last") }
        scheduler.cancel(JOB)
        return true
    }
    val nm=getSystemService(NotificationManager::class.java)
    nm.createNotificationChannel(NotificationChannel(CHANNEL,"気圧変化",NotificationManager.IMPORTANCE_DEFAULT))
    if (!nm.areNotificationsEnabled() || nm.getNotificationChannel(CHANNEL).importance==0) return false
    val job=JobInfo.Builder(JOB,ComponentName(this,PressureJob::class.java))
        .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true).setPeriodic(3600000L).build()
    if (scheduler.schedule(job)!=JobScheduler.RESULT_SUCCESS) return false
    monitor().edit { putString("target","${p.lat},${p.lon},$h,$threshold").remove("last") }
    return true
}

internal fun change(current: Double, old: Double, threshold: Int): String? {
    val delta=current-old
    if (!delta.isFinite() || abs(delta)<threshold) return null
    return String.format(Locale.US,"3時間で %+.1f hPa",delta)
}

internal data class AmedasEstimate(val local: Double, val sea: Double, val seaTemp: Double, val count: Int)

internal suspend fun estimateFromAmedasMap(p: Point,h: Double,t: OffsetDateTime): AmedasEstimate? = withContext(Dispatchers.Default) {
    val time=t.atZoneSameInstant(jst)
    val key=time.format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss",Locale.US))
    val map=JSONObject(download("https://www.jma.go.jp/bosai/amedas/data/map/$key.json").decodeToString())
    val values=nearbyAt(p,time.toLocalDate(),time.hour*100+time.minute,true).mapNotNull { station ->
        val obs=map.optJSONObject(station.amedasId) ?: return@mapNotNull null
        fun read(name:String):Double? {
            val a=obs.optJSONArray(name) ?: return null
            return a.optDouble(0).takeIf { it.isFinite() && a.optInt(1,-1) in 0..4 }
        }
        val sea=read("normalPressure") ?: return@mapNotNull null
        val temp=read("temp") ?: return@mapNotNull null
        if (sea !in 800.0..1100.0 || temp !in -80.0..60.0) return@mapNotNull null
        listOf(station.point.lat,station.point.lon,station.ground ?: return@mapNotNull null,sea,temp)
    }.flatten()
    Core.estimate(p.lat,p.lon,h,values.toDoubleArray())?.let {
        AmedasEstimate(local=it[0],sea=it[1],seaTemp=it[4],count=it[3].toInt())
    }
}

class PressureJob: JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var work: Job? = null
    @Volatile private var stopped = false
    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
    override fun onStopJob(params: JobParameters): Boolean {
        stopped = true
        work?.cancel()
        return false
    }
    override fun onStartJob(params: JobParameters): Boolean {
        val prefs=monitor()
        val target=prefs.getString("target",null) ?: return false
        stopped = false
        work = scope.launch {
            try {
                val parts=target.split(',')
                if (parts.size != 4) return@launch
                val lat = parts[0].toDoubleOrNull() ?: return@launch
                val lon = parts[1].toDoubleOrNull() ?: return@launch
                val h = parts[2].toDoubleOrNull() ?: return@launch
                val threshold = parts[3].toIntOrNull() ?: return@launch
                val p = Point(lat, lon)
                val t=latestAmedasTime()
                if (Duration.between(t,OffsetDateTime.now()).toMinutes() !in -10L..90L) return@launch
                val current=estimateFromAmedasMap(p,h,t)?.local ?: return@launch
                if (target!=prefs.getString("target",null)) return@launch
                snapshot(p,h,t.atZoneSameInstant(jst).format(DateTimeFormatter.ofPattern("MM/dd HH:mm",Locale.US)),current)
                val old=estimateFromAmedasMap(p,h,t.minusHours(3))?.local ?: return@launch
                if (target!=prefs.getString("target",null)) return@launch
                val text=change(current,old,threshold)
                val direction=text?.let { if (current>old) "up" else "down" }
                if (text!=null && direction!=prefs.getString("last",null)) {
                    val notification=Notification.Builder(this@PressureJob,CHANNEL)
                        .setSmallIcon(R.drawable.ic_trend).setContentTitle("推定気圧　$text")
                        .setContentText(siteLabel(p,h)).setContentIntent(openApp()).setAutoCancel(true)
                        .setVisibility(Notification.VISIBILITY_PRIVATE).build()
                    getSystemService(NotificationManager::class.java).notify(JOB,notification)
                }
                prefs.edit { putString("last",direction) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { android.util.Log.w("GeoBaro","Update failed: "+e.javaClass.simpleName) }
            finally { if (!stopped) jobFinished(params,false) }
        }
        return true
    }
}
