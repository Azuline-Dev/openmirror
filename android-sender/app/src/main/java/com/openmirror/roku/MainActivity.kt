package com.openmirror.roku

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    companion object {
        private const val PREFS_NAME = "openmirror_prefs"
        private const val KEY_LAST_IP = "last_roku_ip"
        private const val KEY_LAST_NAME = "last_roku_name"
        private const val KEY_LAST_MODEL = "last_roku_model"
        private const val KEY_DISCLOSURE_ACCEPTED = "disclosure_accepted"
    }

    private lateinit var tvDeviceName: TextView
    private lateinit var tvDeviceIp: TextView
    private lateinit var tvStatus: TextView
    private lateinit var btnScan: MaterialButton
    private lateinit var btnManualIp: MaterialButton
    private lateinit var btnMirror: MaterialButton
    private lateinit var rgMode: RadioGroup
    private lateinit var rbFast: RadioButton
    private lateinit var cbFastAudio: CheckBox

    private var discoveredDevices: List<RokuDevice> = emptyList()
    private var selectedDevice: RokuDevice? = null
    private var isMirroring = false

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { }

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val device = selectedDevice
        if (result.resultCode == RESULT_OK && result.data != null && device != null) {
            val selectedMode = if (rbFast.isChecked) MirrorService.MODE_FAST else MirrorService.MODE_HLS
            val intent = Intent(this, MirrorService::class.java).apply {
                action = MirrorService.ACTION_START
                putExtra(MirrorService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(MirrorService.EXTRA_RESULT_DATA, result.data)
                putExtra(MirrorService.EXTRA_ROKU_IP, device.ip)
                putExtra(MirrorService.EXTRA_MODE, selectedMode)
                putExtra(MirrorService.EXTRA_FAST_AUDIO, cbFastAudio.isChecked)
            }
            ContextCompat.startForegroundService(this, intent)
        } else {
            tvStatus.text = "Screen capture canceled"
        }
    }

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != MirrorService.ACTION_STATE) return
            isMirroring = intent.getBooleanExtra(MirrorService.EXTRA_RUNNING, false)
            tvStatus.text = intent.getStringExtra(MirrorService.EXTRA_MESSAGE) ?: "Ready"
            updateMirrorButton()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvDeviceName = findViewById(R.id.tvDeviceName)
        tvDeviceIp = findViewById(R.id.tvDeviceIp)
        tvStatus = findViewById(R.id.tvStatus)
        btnScan = findViewById(R.id.btnScan)
        btnManualIp = findViewById(R.id.btnManualIp)
        btnMirror = findViewById(R.id.btnMirror)
        rgMode = findViewById(R.id.rgMode)
        rbFast = findViewById(R.id.rbFast)
        cbFastAudio = findViewById(R.id.cbFastAudio)

        rgMode.setOnCheckedChangeListener { _, checkedId ->
            cbFastAudio.visibility = if (checkedId == R.id.rbFast) View.VISIBLE else View.GONE
            if (isMirroring) pushLiveModeUpdate()
        }
        cbFastAudio.setOnCheckedChangeListener { _, _ ->
            if (isMirroring && rbFast.isChecked) pushLiveModeUpdate()
        }
        cbFastAudio.visibility = if (rbFast.isChecked) View.VISIBLE else View.GONE

        requestNeededPermissions()
        loadSavedDevice()

        btnScan.setOnClickListener { scanForRoku() }
        btnManualIp.setOnClickListener { showDevicePickerOrManualIp() }
        btnMirror.setOnClickListener {
            if (isMirroring) {
                val stopIntent = Intent(this, MirrorService::class.java).apply {
                    action = MirrorService.ACTION_STOP
                }
                startService(stopIntent)
            } else {
                val device = selectedDevice
                if (device == null) {
                    tvStatus.text = "No Roku TV found yet—tap Scan Again or Set IP"
                    return@setOnClickListener
                }
                ensureDisclosureThenCapture()
            }
        }

        scanForRoku()
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(MirrorService.ACTION_STATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(stateReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(stateReceiver, filter)
        }
    }

    override fun onResume() {
        super.onResume()
        isMirroring = MirrorService.isActive
        tvStatus.text = MirrorService.activeMessage
        updateMirrorButton()
    }

    override fun onStop() {
        super.onStop()
        unregisterReceiver(stateReceiver)
    }

    private fun loadSavedDevice() {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val ip = prefs.getString(KEY_LAST_IP, null) ?: return
        val name = prefs.getString(KEY_LAST_NAME, "Roku ($ip)") ?: "Roku ($ip)"
        val model = prefs.getString(KEY_LAST_MODEL, "Roku") ?: "Roku"
        selectDevice(RokuDevice(ip, name, model), persist = false)
    }

    private fun selectDevice(device: RokuDevice, persist: Boolean = true) {
        selectedDevice = device
        tvDeviceName.text = device.name
        tvDeviceIp.text = "${device.model} • ${device.ip}"
        if (persist) {
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putString(KEY_LAST_IP, device.ip)
                .putString(KEY_LAST_NAME, device.name)
                .putString(KEY_LAST_MODEL, device.model)
                .apply()
        }
        updateMirrorButton()
    }

    private fun showDevicePickerOrManualIp() {
        val items = discoveredDevices.map { "${it.name} (${it.ip})" } + listOf("Enter IP manually...")
        AlertDialog.Builder(this)
            .setTitle("Select Roku TV")
            .setItems(items.toTypedArray()) { _, which ->
                if (which < discoveredDevices.size) {
                    selectDevice(discoveredDevices[which])
                } else {
                    promptManualIp()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun promptManualIp() {
        val input = EditText(this).apply {
            hint = "e.g. 192.168.15.8"
            inputType = InputType.TYPE_CLASS_PHONE
            setText(selectedDevice?.ip.orEmpty())
        }
        AlertDialog.Builder(this)
            .setTitle("Roku TV IP Address")
            .setView(input)
            .setPositiveButton("Use IP") { _, _ ->
                val ip = input.text.toString().trim()
                if (ip.isNotEmpty()) {
                    selectDevice(RokuDevice(ip = ip, name = "Roku ($ip)", model = "Manual IP"))
                    tvStatus.text = "Ready to mirror"
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun requestNeededPermissions() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (needed.isNotEmpty()) {
            permLauncher.launch(needed.toTypedArray())
        }
    }

    private fun scanForRoku() {
        if (selectedDevice == null) {
            tvDeviceName.text = "Searching Wi-Fi..."
            tvDeviceIp.text = "Looking for Roku TVs"
        }
        btnScan.isEnabled = false
        lifecycleScope.launch {
            val devices = RokuDiscovery.discover()
            btnScan.isEnabled = true
            discoveredDevices = devices
            if (devices.isNotEmpty()) {
                val match = devices.firstOrNull { it.ip == selectedDevice?.ip } ?: devices.first()
                selectDevice(match)
                if (!isMirroring) tvStatus.text = "Ready to mirror"
            } else if (selectedDevice == null) {
                tvDeviceName.text = "No Roku TV Found"
                tvDeviceIp.text = "Check Wi-Fi or tap Set IP / Switch"
            }
            updateMirrorButton()
        }
    }

    private fun ensureDisclosureThenCapture() {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        if (prefs.getBoolean(KEY_DISCLOSURE_ACCEPTED, false)) {
            val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            captureLauncher.launch(pm.createScreenCaptureIntent())
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Screen & Audio Capture Disclosure")
            .setMessage(
                "OpenMirror captures your screen and device audio solely to mirror them over your " +
                    "local Wi-Fi network directly to your Roku TV.\n\n" +
                    "• 100% local LAN only — nothing is recorded, stored, or sent to any external server.\n" +
                    "• Protected apps (banking, DRM video) remain hidden automatically by Android.\n" +
                    "• You can stop mirroring at any time from this app or the notification bar."
            )
            .setPositiveButton("Continue") { _, _ ->
                prefs.edit().putBoolean(KEY_DISCLOSURE_ACCEPTED, true).apply()
                val pm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                captureLauncher.launch(pm.createScreenCaptureIntent())
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pushLiveModeUpdate() {
        val selectedMode = if (rbFast.isChecked) MirrorService.MODE_FAST else MirrorService.MODE_HLS
        val intent = Intent(this, MirrorService::class.java).apply {
            action = MirrorService.ACTION_SWITCH_MODE
            putExtra(MirrorService.EXTRA_MODE, selectedMode)
            putExtra(MirrorService.EXTRA_FAST_AUDIO, cbFastAudio.isChecked)
        }
        startService(intent)
    }

    private fun updateMirrorButton() {
        btnMirror.text = if (isMirroring) "Stop Mirroring" else "Start Mirroring"
        btnMirror.isEnabled = isMirroring || selectedDevice != null
    }
}
