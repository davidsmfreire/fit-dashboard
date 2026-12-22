package com.local.fitdashboard

import android.os.Bundle
import android.util.Log
import android.view.View
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class MainActivity : TauriActivity() {
  private var askedHc = false
  private val requestHc = registerForActivityResult(PermissionController.createRequestPermissionResultContract()) {
    exportHc()
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    enableEdgeToEdge()
    super.onCreate(savedInstanceState)
    // Edge-to-edge is forced on targetSdk 35+; keep the webview clear of status/nav bars and keyboard.
    ViewCompat.setOnApplyWindowInsetsListener(findViewById<View>(android.R.id.content)) { v, insets ->
      val b = insets.getInsets(
        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
      )
      v.setPadding(b.left, b.top, b.right, b.bottom)
      WindowInsetsCompat.CONSUMED
    }
  }

  override fun onResume() {
    super.onResume()
    if (!HcExport.available(this)) return
    lifecycleScope.launch {
      val granted = HealthConnectClient.getOrCreate(this@MainActivity).permissionController.getGrantedPermissions()
      if (!granted.containsAll(HcExport.PERMISSIONS) && !askedHc) {
        askedHc = true
        requestHc.launch(HcExport.PERMISSIONS)
      } else {
        exportHc()
      }
    }
  }

  // Writes new sessions as TCX into fit-files; the in-app "Sync" button imports them.
  private fun exportHc() {
    lifecycleScope.launch {
      try {
        HcExport.export(this@MainActivity)
      } catch (e: Exception) {
        Log.w("HcExport", "Health Connect export failed", e)
      }
    }
  }
}
