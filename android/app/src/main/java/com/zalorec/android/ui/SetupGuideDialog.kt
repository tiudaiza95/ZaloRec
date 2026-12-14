package com.zalorec.android.ui

import android.content.Context
import android.app.Dialog
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import android.view.LayoutInflater
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.zalorec.android.databinding.DialogSetupGuideBinding
import com.zalorec.android.util.PermissionHelper

object SetupGuideDialog {
    fun show(context: Context, owner: LifecycleOwner) {
        val binding = DialogSetupGuideBinding.inflate(LayoutInflater.from(context))
        binding.btnGuideAppInfo.setOnClickListener {
            PermissionHelper.openAppDetailsSettings(context)
        }
        binding.btnGuideAccessibility.setOnClickListener {
            PermissionHelper.openAccessibilitySettings(context)
        }
        binding.btnGuideBattery.setOnClickListener {
            PermissionHelper.openBatterySettings(context)
        }

        MaterialAlertDialogBuilder(context)
            .setView(binding.root)
            .setPositiveButton("Đã hiểu") { dialog, _ -> dialog.dismiss() }
            .create().showUntilDestroyed(owner)
    }
}

internal fun Dialog.showUntilDestroyed(owner: LifecycleOwner, onClose: () -> Unit = {}) {
    val observer = object : DefaultLifecycleObserver {
        override fun onDestroy(owner: LifecycleOwner) {
            dismiss()
        }
    }
    owner.lifecycle.addObserver(observer)
    setOnDismissListener {
        owner.lifecycle.removeObserver(observer)
        onClose()
    }
    show()
}
