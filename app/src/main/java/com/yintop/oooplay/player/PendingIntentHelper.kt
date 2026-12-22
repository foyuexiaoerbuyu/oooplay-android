package com.yintop.oooplay.player

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/** PendingIntent 构造：兼容 minSdk 21 的可变性标志。 */
object PendingIntentHelper {

    fun activity(context: Context, intent: Intent): PendingIntent =
        PendingIntent.getActivity(context, 0, intent, flags())

    fun broadcast(context: Context, action: String, requestCode: Int): PendingIntent {
        val intent = Intent(action).setPackage(context.packageName)
        return PendingIntent.getBroadcast(context, requestCode, intent, flags())
    }

    private fun flags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
}
