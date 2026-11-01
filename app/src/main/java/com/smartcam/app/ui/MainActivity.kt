package com.smartcam.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.smartcam.app.R
import com.smartcam.app.databinding.ActivityMainBinding
import com.smartcam.app.utils.NetworkUtils

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var pendingNavigationMode: Int? = null

    companion object {
        private const val MODE_SERVER = 1
        private const val MODE_CLIENT = 2
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val cameraGranted = permissions[Manifest.permission.CAMERA] == true
        val audioGranted = permissions[Manifest.permission.RECORD_AUDIO] == true

        if (cameraGranted && audioGranted) {
            proceedPendingNavigation()
        } else {
            Toast.makeText(this, R.string.permission_rationale, Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupUI()
    }

    override fun onResume() {
        super.onResume()
        refreshNetworkInfo()
        if (com.smartcam.app.server.CameraServerService.isRunning) {
            binding.btnStartServer.text = "Open Active Server"
        } else {
            binding.btnStartServer.setText(R.string.start_server_btn)
        }
    }

    private fun setupUI() {
        binding.cardServerMode.setOnClickListener { startServerMode() }
        binding.btnStartServer.setOnClickListener { startServerMode() }

        binding.cardClientMode.setOnClickListener { startClientMode() }
        binding.btnStartClient.setOnClickListener { startClientMode() }
    }

    private fun refreshNetworkInfo() {
        val isWifi = NetworkUtils.isConnectedToWifi(this)
        val ip = NetworkUtils.getLocalIpAddress()

        if (ip != null) {
            binding.imgWifiIcon.setColorFilter(ContextCompat.getColor(this, R.color.success))
            binding.tvNetworkStatus.text = if (isWifi) getString(R.string.wifi_connected) else getString(R.string.hotspot_active)
            binding.tvDeviceIp.text = getString(R.string.device_ip_label, ip)
        } else {
            binding.imgWifiIcon.setColorFilter(ContextCompat.getColor(this, R.color.warning))
            binding.tvNetworkStatus.text = "No Wi-Fi / Hotspot"
            binding.tvDeviceIp.text = getString(R.string.no_wifi_warning)
        }
    }

    private fun startServerMode() {
        pendingNavigationMode = MODE_SERVER
        checkAndRequestPermissions()
    }

    private fun startClientMode() {
        // Client only views stream, but if notification or audio permission is needed
        val intent = Intent(this, ClientActivity::class.java)
        startActivity(intent)
    }

    private fun checkAndRequestPermissions() {
        val needed = mutableListOf<String>()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.CAMERA)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (needed.isEmpty()) {
            proceedPendingNavigation()
        } else {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun proceedPendingNavigation() {
        when (pendingNavigationMode) {
            MODE_SERVER -> {
                startActivity(Intent(this, ServerActivity::class.java))
            }
            MODE_CLIENT -> {
                startActivity(Intent(this, ClientActivity::class.java))
            }
        }
        pendingNavigationMode = null
    }
}
