package jp.geobaro.app

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.locationbutton.compose.LocationButton
import androidx.core.locationbutton.compose.LocationButtonTextType

@Composable
internal fun LocationAction(
    label: String,
    onGranted: () -> Unit,
    onDenied: () -> Unit
) {
    if (Build.VERSION.SDK_INT >= 37) {
        // Always start a new action through the system surface, even during an active grant.
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, style = MaterialTheme.typography.labelLarge)
            LocationButton(
                modifier = Modifier.fillMaxWidth().height(52.dp),
                textType = LocationButtonTextType.UsePreciseLocation,
                onError = { onDenied() },
                onPermissionResult = { if (it) onGranted() else onDenied() }
            )
        }
    } else {
        val context = LocalContext.current
        val permissions = arrayOf(ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION)
        val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            if (grants.values.any { it }) onGranted() else onDenied()
        }
        Button({
            if (permissions.any { context.checkSelfPermission(it) == PERMISSION_GRANTED }) onGranted()
            else request.launch(permissions)
        }, Modifier.fillMaxWidth()) { Text(label) }
    }
}
