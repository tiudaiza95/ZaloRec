package com.zalorec.android.ui

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import com.zalorec.android.R
import com.zalorec.android.databinding.ActivityMainBinding
import com.zalorec.android.service.CallRecordingService
import com.zalorec.android.util.PermissionHelper

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private lateinit var homeFragment: HomeFragment
    private lateinit var libraryFragment: LibraryFragment
    private lateinit var settingsFragment: SettingsFragment
    private lateinit var activeFragment: Fragment

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        homeFragment.refreshAll()
        settingsFragment.refreshSummaries()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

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
            activeFragment = when (binding.bottomNav.selectedItemId) {
                R.id.nav_library -> libraryFragment
                R.id.nav_settings -> settingsFragment
                else -> homeFragment
            }
        }

        binding.bottomNav.setOnItemSelectedListener { item ->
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

        if (!PermissionHelper.hasMicPermission(this) || !PermissionHelper.hasNotificationPermission(this)) {
            requestCorePermissions()
        }
    }

    override fun onResume() {
        super.onResume()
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
        permissionLauncher.launch(perms.toTypedArray())
    }
}
