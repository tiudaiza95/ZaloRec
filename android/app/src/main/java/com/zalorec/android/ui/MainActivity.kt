package com.zalorec.android.ui

import android.Manifest
import android.content.Intent
import android.database.ContentObserver
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.zalorec.android.BuildConfig
import com.zalorec.android.R
import com.zalorec.android.data.AppSettings
import com.zalorec.android.databinding.ActivityMainBinding
import com.zalorec.android.service.CallRecordingService
import com.zalorec.android.service.RecordingSessionController
import com.zalorec.android.update.AppUpdater
import com.zalorec.android.update.UpdateCheckResult
import com.zalorec.android.util.PermissionHelper
import com.zalorec.android.util.PauseSync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var settings: AppSettings

    private lateinit var homeFragment: HomeFragment
    private lateinit var libraryFragment: LibraryFragment
    private lateinit var settingsFragment: SettingsFragment
    private lateinit var activeFragment: Fragment
    private val accessibilityChanges = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            PauseSync.changed(applicationContext)
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        ensureStandbyIfReady()
        PauseSync.changed(this)
        homeFragment.refreshAll()
        settingsFragment.refreshSummaries()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        settings = AppSettings(this)
        CallRecordingService.ensureNotificationChannels(this)

        if (savedInstanceState == null) {
            homeFragment = HomeFragment()
            libraryFragment = LibraryFragment()
            settingsFragment = SettingsFragment()
            supportFragmentManager.beginTransaction()
                .add(R.id.fragmentContainer, settingsFragment, "settings").hide(settingsFragment)
                .add(R.id.fragmentContainer, libraryFragment, "library").hide(libraryFragment)
                .add(R.id.fragmentContainer, homeFragment, "home")
                .commit()
            activeFragment = homeFragment
        } else {
            homeFragment = (supportFragmentManager.findFragmentByTag("home") as? HomeFragment) ?: HomeFragment()
            libraryFragment = (supportFragmentManager.findFragmentByTag("library") as? LibraryFragment) ?: LibraryFragment()
            settingsFragment = (supportFragmentManager.findFragmentByTag("settings") as? SettingsFragment) ?: SettingsFragment()
            activeFragment = listOf(homeFragment, libraryFragment, settingsFragment)
                .firstOrNull { it.isAdded && !it.isHidden } ?: homeFragment
            binding.bottomNav.selectedItemId = when (activeFragment) {
                libraryFragment -> R.id.nav_library
                settingsFragment -> R.id.nav_settings
                else -> R.id.nav_home
            }
        }

        supportFragmentManager.setFragmentResultListener(PlayerBottomSheetDialog.CHANGED, this) { _, _ ->
            homeFragment.refreshAll()
            libraryFragment.reloadRecordings()
        }
        binding.bottomNav.setOnItemSelectedListener { item ->
            if (supportFragmentManager.isStateSaved) return@setOnItemSelectedListener false
            val target = when (item.itemId) {
                R.id.nav_library -> libraryFragment
                R.id.nav_settings -> settingsFragment
                else -> homeFragment
            }
            if (target !== activeFragment) {
                supportFragmentManager.beginTransaction()
                    .hide(activeFragment)
                    .show(target)
                    .commit()
                activeFragment = target
            }
            when (target) {
                is HomeFragment -> target.refreshAll()
                is LibraryFragment -> target.reloadRecordings()
                is SettingsFragment -> target.refreshSummaries()
            }
            true
        }

        if (savedInstanceState == null) handleIntentTab(intent)

        PauseSync.updates.observe(this) {
            homeFragment.refreshStatus()
            settingsFragment.refreshSummaries()
        }
        if (!settings.bankSafePaused && !settings.permissionsRequested &&
            (!PermissionHelper.hasMicPermission(this) || !PermissionHelper.hasNotificationPermission(this))) {
            requestCorePermissions()
        }

        maybeSilentOtaCheck()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntentTab(intent)
    }

    override fun onStart() {
        super.onStart()
        runCatching {
            contentResolver.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
                false, accessibilityChanges
            )
        }
    }

    override fun onStop() {
        runCatching { contentResolver.unregisterContentObserver(accessibilityChanges) }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        ensureStandbyIfReady()
        PauseSync.changed(this)
        homeFragment.refreshAll()
        settingsFragment.refreshSummaries()
        if (activeFragment === libraryFragment) {
            libraryFragment.reloadRecordings()
        }
    }

    fun requestCorePermissions() {
        val perms = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (perms.any { checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED &&
                settings.permissionsRequested && !shouldShowRequestPermissionRationale(it) }) {
            PermissionHelper.openAppDetailsSettings(this)
            return
        }
        settings.permissionsRequested = true
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun handleIntentTab(intent: Intent?) {
        if (intent?.getStringExtra(EXTRA_OPEN_TAB) == "library") {
            binding.bottomNav.selectedItemId = R.id.nav_library
        }
    }

    fun ensureStandbyIfReady() {
        if (settings.bankSafePaused) return
        if (!com.zalorec.android.util.CallLifecyclePolicy.shouldRunStandby(
                hasMic = PermissionHelper.hasMicPermission(this),
                autoRecord = settings.autoRecordZalo,
                accessibilityConnected = com.zalorec.android.service.ZaloCallAccessibilityService.isServiceConnected,
                bankSafePaused = settings.bankSafePaused
            )
        ) {
            if (RecordingSessionController.isStandbyActiveNow()) {
                CallRecordingService.stopStandby(this)
            }
            return
        }
        if (!RecordingSessionController.isStandbyActiveNow() &&
            !RecordingSessionController.isRecordingNow()
        ) {
            runCatching { CallRecordingService.startStandby(this) }
        }
    }

    private fun maybeSilentOtaCheck() {
        val now = System.currentTimeMillis()
        if (now - settings.lastUpdateCheckMs < SIX_HOURS_MS) return
        val manifestUrl = BuildConfig.DEFAULT_UPDATE_URL
        lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                val check = AppUpdater.checkForUpdate(manifestUrl, BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME)
                if (check is UpdateCheckResult.UpToDate) {
                    runCatching { AppUpdater.cleanupStaleUpdates(applicationContext) }
                }
                check
            }
            if (isFinishing || isDestroyed) return@launch
            if (res !is UpdateCheckResult.Error) {
                settings.lastUpdateCheckMs = System.currentTimeMillis()
            }
            if (res is UpdateCheckResult.UpdateAvailable) {
                UpdateDialogHelper.show(this@MainActivity, this@MainActivity, manifestUrl, res.release, res.resolvedApkUrl)
            }
        }
    }

    companion object {
        const val EXTRA_OPEN_TAB = "extra_open_tab"
        private const val SIX_HOURS_MS = 6 * 60 * 60 * 1000L
    }
}
