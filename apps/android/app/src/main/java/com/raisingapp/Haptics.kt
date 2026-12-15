package com.raisingapp

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View

object Haptics {
    fun impact(view: View, style: String?) {
        val constant = when (style) {
            "heavy" -> HapticFeedbackConstants.LONG_PRESS
            "medium", "rigid" -> HapticFeedbackConstants.VIRTUAL_KEY
            else -> HapticFeedbackConstants.KEYBOARD_TAP
        }
        view.performHapticFeedback(constant)
    }

    fun notification(view: View, type: String?) {
        val failed = type == "warning" || type == "error"
        val constant = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> if (failed) HapticFeedbackConstants.REJECT else HapticFeedbackConstants.CONFIRM
            failed -> HapticFeedbackConstants.LONG_PRESS
            else -> HapticFeedbackConstants.VIRTUAL_KEY
        }
        view.performHapticFeedback(constant)
    }

    fun selection(view: View) {
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }
}
