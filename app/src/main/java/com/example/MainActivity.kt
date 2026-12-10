package com.example

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.data.SettingsRepository
import com.example.databinding.ActivityMainBinding
import com.example.log.LogFileManager
import com.example.model.AppSettings
import com.example.model.CaptureUiState
import com.example.model.LogFileItem
import com.example.net.PacketParser
import com.example.ui.LogFileAdapter
import com.example.ui.PacketLogAdapter
import com.example.vpn.CaptureStateHolder
import com.example.vpn.VpnCaptureService
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var settingsRepo: SettingsRepository
    private lateinit var packetAdapter: PacketLogAdapter
    private lateinit var logFileAdapter: LogFileAdapter

    private var pendingSafExportFile: File? = null

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // Proceed to VPN preparation regardless of notification grant; VPN capture works either way.
        prepareAndStartVpn()
    }

    private val vpnConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            launchVpnService()
        } else {
            showToast(getString(R.string.msg_vpn_permission_denied))
        }
    }

    private val safCreateDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { destUri ->
        val srcFile = pendingSafExportFile
        pendingSafExportFile = null
        if (destUri == null || srcFile == null || !srcFile.exists()) return@registerForActivityResult

        try {
            contentResolver.openOutputStream(destUri)?.use { out ->
                FileInputStream(srcFile).use { input ->
                    input.copyTo(out)
                }
            }
            showToast(getString(R.string.msg_copied_to_downloads, srcFile.name))
        } catch (e: Exception) {
            showToast(getString(R.string.msg_copy_failed, e.localizedMessage ?: "error"))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        settingsRepo = SettingsRepository(this)

        applyEdgeToEdgeInsets()
        setupRecyclerViews()
        setupSettingsUi()
        setupButtons()
        observeCaptureState()
        startTickerCoroutines()
    }

    override fun onResume() {
        super.onResume()
        refreshLogFiles(CaptureStateHolder.uiState.value.activeFileName)
    }

    private fun applyEdgeToEdgeInsets() {
        val baseTop = binding.contentContainer.paddingTop
        val baseBottom = binding.contentContainer.paddingBottom
        val baseLeft = binding.contentContainer.paddingLeft
        val baseRight = binding.contentContainer.paddingRight

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootCoordinator) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.contentContainer.updatePadding(
                left = baseLeft + sysBars.left,
                top = baseTop + sysBars.top,
                right = baseRight + sysBars.right,
                bottom = baseBottom + sysBars.bottom
            )
            insets
        }
    }

    private fun setupRecyclerViews() {
        packetAdapter = PacketLogAdapter()
        binding.rvLivePackets.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = packetAdapter
            itemAnimator = null
        }

        logFileAdapter = LogFileAdapter(
            onShare = { item -> confirmAndShareLog(item) },
            onCopyToDownloads = { item -> copyLogToDownloads(item) },
            onDelete = { item -> confirmAndDeleteLog(item) }
        )
        binding.rvLogFiles.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            adapter = logFileAdapter
        }
    }

    private fun setupSettingsUi() {
        val saved = settingsRepo.loadSettings()
        binding.etServerIp.setText(saved.serverIp)
        binding.etServerPort.setText(saved.serverPort.toString())
        binding.switchFilterGameOnly.isChecked = saved.filterGameTrafficOnly

        binding.chipPresetIndoNaga.setOnClickListener {
            if (!CaptureStateHolder.uiState.value.isRecording) {
                binding.etServerIp.setText(AppSettings.DEFAULT_SERVER_IP)
                binding.etServerPort.setText(AppSettings.DEFAULT_SERVER_PORT.toString())
                persistValidSettingsOrIgnore()
            }
        }
        binding.chipPresetAlt.setOnClickListener {
            if (!CaptureStateHolder.uiState.value.isRecording) {
                binding.etServerIp.setText(AppSettings.ALT_SERVER_IP)
                binding.etServerPort.setText(AppSettings.DEFAULT_SERVER_PORT.toString())
                persistValidSettingsOrIgnore()
            }
        }
        binding.chipPresetPort19130.setOnClickListener {
            if (!CaptureStateHolder.uiState.value.isRecording) {
                binding.etServerPort.setText(AppSettings.ALT_SERVER_PORT_19130.toString())
                persistValidSettingsOrIgnore()
            }
        }

        binding.switchFilterGameOnly.setOnCheckedChangeListener { _, _ ->
            if (!CaptureStateHolder.uiState.value.isRecording) {
                persistValidSettingsOrIgnore()
            }
        }
    }

    private fun setupButtons() {
        binding.btnToggleRecording.setOnClickListener {
            if (CaptureStateHolder.uiState.value.isRecording) {
                stopVpnService()
            } else {
                if (!validateAndSaveSettings()) return@setOnClickListener
                requestNotificationsThenPrepareVpn()
            }
        }
    }

    private fun validateAndSaveSettings(): Boolean {
        val ipText = binding.etServerIp.text?.toString()?.trim().orEmpty()
        val portText = binding.etServerPort.text?.toString()?.trim().orEmpty()

        val validIp = PacketParser.ipStringToIntOrNull(ipText) != null
        if (!validIp) {
            binding.tilServerIp.error = getString(R.string.error_invalid_ip)
            return false
        }
        binding.tilServerIp.error = null

        val port = portText.toIntOrNull()
        if (port == null || port !in 1..65535) {
            binding.tilServerPort.error = getString(R.string.error_invalid_port)
            return false
        }
        binding.tilServerPort.error = null

        settingsRepo.saveSettings(
            AppSettings(
                serverIp = ipText,
                serverPort = port,
                filterGameTrafficOnly = binding.switchFilterGameOnly.isChecked
            )
        )
        return true
    }

    private fun persistValidSettingsOrIgnore() {
        val ipText = binding.etServerIp.text?.toString()?.trim().orEmpty()
        val port = binding.etServerPort.text?.toString()?.trim()?.toIntOrNull() ?: return
        if (PacketParser.ipStringToIntOrNull(ipText) != null && port in 1..65535) {
            binding.tilServerIp.error = null
            binding.tilServerPort.error = null
            settingsRepo.saveSettings(
                AppSettings(
                    serverIp = ipText,
                    serverPort = port,
                    filterGameTrafficOnly = binding.switchFilterGameOnly.isChecked
                )
            )
        }
    }

    private fun requestNotificationsThenPrepareVpn() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        prepareAndStartVpn()
    }

    private fun prepareAndStartVpn() {
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            vpnConsentLauncher.launch(prepareIntent)
        } else {
            launchVpnService()
        }
    }

    private fun launchVpnService() {
        val intent = Intent(this, VpnCaptureService::class.java).apply {
            action = VpnCaptureService.ACTION_START
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopVpnService() {
        val intent = Intent(this, VpnCaptureService::class.java).apply {
            action = VpnCaptureService.ACTION_STOP
        }
        startService(intent)
    }

    private fun observeCaptureState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                CaptureStateHolder.uiState.collect { state ->
                    renderCaptureState(state)
                }
            }
        }
    }

    private fun startTickerCoroutines() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    val state = CaptureStateHolder.uiState.value
                    if (state.isRecording && state.startTimeMillis > 0L) {
                        val elapsedSec = ((System.currentTimeMillis() - state.startTimeMillis) / 1000L)
                            .coerceAtLeast(0L)
                        binding.tvElapsedTime.text = formatDuration(elapsedSec)
                        refreshLogFiles(state.activeFileName)
                    }
                    delay(1000L)
                }
            }
        }
    }

    private fun renderCaptureState(state: CaptureUiState) {
        if (state.statusError != null) {
            showToast(state.statusError)
            CaptureStateHolder.clearError()
        }

        val activeColor = ContextCompat.getColor(this, R.color.status_active)
        val activeSoft = ContextCompat.getColor(this, R.color.status_active_soft)
        val inactiveColor = ContextCompat.getColor(this, R.color.text_secondary)
        val inactiveSoft = ContextCompat.getColor(this, R.color.status_inactive_soft)

        if (state.isRecording) {
            binding.tvVpnStatusBadge.text = getString(R.string.status_vpn_active)
            binding.tvVpnStatusBadge.setTextColor(activeColor)
            binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(activeColor)
            binding.statusBadgeContainer.backgroundTintList = ColorStateList.valueOf(activeSoft)

            binding.tvActiveLogFile.text = state.activeFileName ?: getString(R.string.status_no_file)
            binding.btnToggleRecording.text = getString(R.string.btn_stop_recording)
            binding.btnToggleRecording.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.status_danger))
            binding.btnToggleRecording.setTextColor(ContextCompat.getColor(this, R.color.text_on_danger))
            binding.btnToggleRecording.iconTint =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.text_on_danger))
            binding.btnToggleRecording.setIconResource(android.R.drawable.ic_media_pause)
        } else {
            binding.tvVpnStatusBadge.text = getString(R.string.status_vpn_inactive)
            binding.tvVpnStatusBadge.setTextColor(inactiveColor)
            binding.viewStatusDot.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.status_inactive)
            )
            binding.statusBadgeContainer.backgroundTintList = ColorStateList.valueOf(inactiveSoft)

            binding.tvActiveLogFile.text = getString(R.string.status_no_file)
            binding.tvElapsedTime.text = "00:00"
            binding.btnToggleRecording.text = getString(R.string.btn_start_recording)
            binding.btnToggleRecording.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.accent_cyan))
            binding.btnToggleRecording.setTextColor(ContextCompat.getColor(this, R.color.text_on_accent))
            binding.btnToggleRecording.iconTint =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.text_on_accent))
            binding.btnToggleRecording.setIconResource(android.R.drawable.ic_media_play)
        }

        // Lock server settings while recording
        val editable = !state.isRecording
        binding.etServerIp.isEnabled = editable
        binding.etServerPort.isEnabled = editable
        binding.switchFilterGameOnly.isEnabled = editable
        binding.chipPresetIndoNaga.isEnabled = editable
        binding.chipPresetAlt.isEnabled = editable
        binding.chipPresetPort19130.isEnabled = editable
        binding.tvSettingsLockedHint.visibility = if (state.isRecording) View.VISIBLE else View.GONE

        binding.tvPacketCount.text = state.packetCount.toString()
        binding.tvBytesLogged.text = LogFileManager.formatByteSize(state.bytesLogged)

        if (state.recentPackets.isEmpty()) {
            binding.tvEmptyPackets.visibility = View.VISIBLE
            binding.rvLivePackets.visibility = View.GONE
        } else {
            binding.tvEmptyPackets.visibility = View.GONE
            binding.rvLivePackets.visibility = View.VISIBLE
        }
        packetAdapter.submitList(state.recentPackets)

        refreshLogFiles(state.activeFileName)
    }

    private fun refreshLogFiles(activeFileName: String?) {
        val logs = LogFileManager.listLogFiles(this, activeFileName)
        if (logs.isEmpty()) {
            binding.tvEmptyLogs.visibility = View.VISIBLE
            binding.rvLogFiles.visibility = View.GONE
        } else {
            binding.tvEmptyLogs.visibility = View.GONE
            binding.rvLogFiles.visibility = View.VISIBLE
        }
        logFileAdapter.submitList(logs)
    }

    private fun confirmAndShareLog(item: LogFileItem) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_share_warning_title)
            .setMessage(R.string.dialog_share_warning_message)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_continue_share) { _, _ ->
                shareLogFile(File(item.filePath))
            }
            .show()
    }

    private fun shareLogFile(file: File) {
        if (!file.exists()) return
        val authority = "${BuildConfig.APPLICATION_ID}.fileprovider"
        val uri = FileProvider.getUriForFile(this, authority, file)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(shareIntent, getString(R.string.cd_share_log)))
    }

    private fun copyLogToDownloads(item: LogFileItem) {
        val file = File(item.filePath)
        if (!file.exists()) return

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val result = LogFileManager.copyToDownloadsMediaStore(this, file)
            result.onSuccess { fileName ->
                showToast(getString(R.string.msg_copied_to_downloads, fileName))
            }.onFailure { err ->
                showToast(getString(R.string.msg_copy_failed, err.localizedMessage ?: "error"))
            }
        } else {
            pendingSafExportFile = file
            safCreateDocumentLauncher.launch(file.name)
        }
    }

    private fun confirmAndDeleteLog(item: LogFileItem) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.dialog_delete_title)
            .setMessage(getString(R.string.dialog_delete_message, item.fileName))
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_delete) { _, _ ->
                if (LogFileManager.deleteLogFile(item.filePath)) {
                    showToast(getString(R.string.msg_file_deleted, item.fileName))
                    refreshLogFiles(CaptureStateHolder.uiState.value.activeFileName)
                }
            }
            .show()
    }

    private fun formatDuration(totalSeconds: Long): String {
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%02d:%02d", minutes, seconds)
        }
    }

    private fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
