package com.yintop.oooplay.ui

import android.content.Context
import android.content.SharedPreferences
import androidx.appcompat.app.AppCompatDelegate

/** 日夜模式切换与持久化（复刻原作关于页中的太阳 / 月牙开关）。 */
class ThemeController(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    var isNight: Boolean
        get() = prefs.getBoolean(KEY_NIGHT, false)
        set(value) = prefs.edit().putBoolean(KEY_NIGHT, value).apply()

    fun apply() {
        AppCompatDelegate.setDefaultNightMode(
            if (isNight) AppCompatDelegate.MODE_NIGHT_YES
            else AppCompatDelegate.MODE_NIGHT_NO
        )
    }

    fun toggle(): Boolean {
        isNight = !isNight
        apply()
        return isNight
    }

    companion object {
        private const val PREFS = "oooplay_prefs"
        private const val KEY_NIGHT = "night_mode"
    }
}
