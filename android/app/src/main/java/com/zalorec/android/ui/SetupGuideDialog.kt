package com.zalorec.android.ui

import android.content.Context
import android.view.LayoutInflater
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.zalorec.android.databinding.DialogSetupGuideBinding
import com.zalorec.android.util.PermissionHelper

object SetupGuideDialog {
    fun show(context: Context) {
        val binding = DialogSetupGuideBinding.inflate(LayoutInflater.from(context))
        binding.btnGuideAppInfo.setOnClickListener {
            PermissionHelper.openAppDetailsSettings(context)
        }
        binding.btnGuideAccessibility.setOnClickListener {
            PermissionHelper.openAccessibilitySettings(context)
        }
        binding.btnGuideBattery.setOnClickListener {
            PermissionHelper.requestIgnoreBatteryOptimizations(context)
        }

        MaterialAlertDialogBuilder(context)
            .setView(binding.root)
            .setPositiveButton("Đã hiểu") { dialog, _ -> dialog.dismiss() }
            .show()
    }
}
