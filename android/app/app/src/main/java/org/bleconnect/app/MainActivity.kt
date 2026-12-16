package org.bleconnect.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import org.bleconnect.app.service.BleConnectService
import org.bleconnect.app.ui.BleConnectUi

class MainActivity : ComponentActivity() {
    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            val granted = results.values.all { it }
            if (!granted) {
                (application as BleConnectApp).graph.appState.log(
                    "permissions",
                    "some Bluetooth permissions were denied",
                )
            }
            if (hasBluetoothConnectPermission()) {
                BleConnectService.start(this)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestRuntimePermissions()
        if (hasBluetoothConnectPermission()) {
            BleConnectService.start(this)
        }
        val graph = (application as BleConnectApp).graph
        setContent {
            BleConnectUi(graph)
        }
    }

    private fun hasBluetoothConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.BLUETOOTH_CONNECT,
            ) == PackageManager.PERMISSION_GRANTED

    private fun requestRuntimePermissions() {
        val wanted = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            val connect = Manifest.permission.BLUETOOTH_CONNECT
            if (ContextCompat.checkSelfPermission(this, connect) != PackageManager.PERMISSION_GRANTED) {
                wanted += connect
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            val notifications = Manifest.permission.POST_NOTIFICATIONS
            if (ContextCompat.checkSelfPermission(this, notifications) != PackageManager.PERMISSION_GRANTED) {
                wanted += notifications
            }
        }
        if (wanted.isNotEmpty()) {
            permissionLauncher.launch(wanted.toTypedArray())
        }
    }
}
