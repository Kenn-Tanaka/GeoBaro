package jp.geobaro.app

import android.Manifest
import android.content.Context
import android.hardware.*
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.*
import java.util.Locale

internal class PressureSensor(val available: Boolean) {
    var sample by mutableStateOf<PressureSample?>(null)
    var registrationFailed by mutableStateOf(false)
}

@Composable
internal fun rememberPressureSensor(listen: Boolean = true, stabilize: Boolean = false): PressureSensor {
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(SensorManager::class.java) }
    val sensor = remember(manager) { manager.getDefaultSensor(Sensor.TYPE_PRESSURE) }
    val state = remember(sensor) { PressureSensor(sensor != null) }
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    if (listen && sensor != null) DisposableEffect(owner,sensor,stabilize) {
        val filter = if (stabilize) PressureFilter() else null
        fun reset() {
            filter?.clear()
            state.sample = null
        }
        val listener = object : SensorEventListener {
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                if (accuracy == SensorManager.SENSOR_STATUS_UNRELIABLE) reset()
            }
            override fun onSensorChanged(event: SensorEvent) {
                val hPa = event.values[0].toDouble()
                if (hPa in 300.0..1100.0 && event.accuracy != SensorManager.SENSOR_STATUS_UNRELIABLE) {
                    val sample = PressureSample(hPa,event.timestamp)
                    state.sample = if (filter == null) sample else filter.add(sample)
                } else reset()
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME ->
                    state.registrationFailed = !manager.registerListener(listener,sensor,SensorManager.SENSOR_DELAY_NORMAL)
                Lifecycle.Event.ON_PAUSE -> {
                    manager.unregisterListener(listener)
                    reset()
                }
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            manager.unregisterListener(listener)
            state.registrationFailed = false
            reset()
        }
    }
    return state
}

@Composable
internal fun SensorReading(estimate: Double?, showUnavailable: Boolean = true) {
    val sensor = rememberPressureSensor()
    if (!sensor.available) {
        if (showUnavailable)
            Text("端末の気圧センサーは利用できません",style=MaterialTheme.typography.bodySmall)
        return
    }
    val value = sensor.sample?.hPa
    Text(when {
        sensor.registrationFailed -> "端末の気圧センサーを開始できませんでした。"
        value == null -> "端末の気圧を測定中…"
        else -> String.format(Locale.US,"端末実測 %.1f hPa",value)
    })
    if(value!=null && estimate!=null) {
        Text(String.format(Locale.US,"実測 − 選択地点の推定値　%+.1f hPa",value-estimate))
        Text("端末と同じ場所・高さで比較してください。速報には時間差があります。",style=MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun WatchOptions(p: Point,h: Double?) {
    val context=LocalContext.current
    var target by remember { mutableStateOf(context.monitor().getString("target",null)) }
    var threshold by remember { mutableIntStateOf(3) }
    var error by remember { mutableStateOf(false) }
    fun start() {
        if(h==null) return
        error=!context.watch(p,h,threshold)
        target=context.monitor().getString("target",null)
    }
    val permission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) start() else error=true
    }
    val active=target
    if (active!=null) {
        val fields=active.split(',')
        val location=Point(fields[0].toDouble(),fields[1].toDouble())
        Text("通知中　"+siteLabel(location,fields[2].toDouble()))
        Text("3時間で ${fields[3]} hPa 以上変化したときに通知")
        TextButton({context.watch(null);target=null;error=false}) { Text("通知と定期更新を停止") }
    } else if (h!=null) {
        Text("この地点での気圧変化を通知",style=MaterialTheme.typography.titleMedium)
        Text("約1時間ごとに通信し、3時間前との差を確認します。ウィジェットもこの地点で更新します。",style=MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            listOf(2,3,5).forEach { n -> FilterChip(threshold==n,{threshold=n},{Text("$n hPa")}) }
        }
        OutlinedButton({
            if(Build.VERSION.SDK_INT>=33) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            else start()
        }) { Text("通知を開始") }
    }
    if(error) Text("通知を開始できません。端末の通知設定を確認してください。",color=MaterialTheme.colorScheme.error)
}
