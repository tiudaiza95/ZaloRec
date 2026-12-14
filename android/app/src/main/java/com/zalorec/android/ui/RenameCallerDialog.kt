package com.zalorec.android.ui

import android.content.Context
import android.widget.ScrollView
import androidx.lifecycle.LifecycleOwner
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Senior-friendly 1-tap preset chips + text field for renaming call recordings quickly.
 */
object RenameCallerDialog {

    private val QUICK_LABELS = listOf("Con trai", "Con gái", "Gia đình", "Bác sĩ", "Bạn bè")

    fun show(context: Context, owner: LifecycleOwner, currentName: String, onSave: (String) -> Unit) {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 24, 44, 8)
        }

        val input = EditText(context).apply {
            setText(currentName)
            setSelection(currentName.length)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            textSize = 18f
        }

        val chips = ChipGroup(context).apply {
            setPadding(0, 0, 0, 12)
        }
        for (label in QUICK_LABELS) {
            val chip = Chip(context).apply {
                text = label
                textSize = 16f
                setEnsureMinTouchTargetSize(true)
                setOnClickListener {
                    input.setText(label)
                    input.setSelection(label.length)
                }
            }
            chips.addView(chip)
        }

        container.addView(chips)
        container.addView(input)

        MaterialAlertDialogBuilder(context)
            .setTitle("Đổi tên người gọi")
            .setView(ScrollView(context).apply { addView(container) })
            .setPositiveButton("Lưu tên mới") { _, _ ->
                val newName = input.text?.toString()?.trim().orEmpty()
                if (newName.isNotEmpty()) {
                    onSave(newName)
                }
            }
            .setNegativeButton("Hủy", null)
            .create().showUntilDestroyed(owner)
    }
}
