package com.kimbox

import android.app.ActivityManager
import android.content.Context

object AppVisibility {
    fun isVisible(context: Context): Boolean {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return false
        val processes = try { manager.runningAppProcesses } catch (_: Exception) { null }
        return processes?.any { process ->
            process.pkgList?.contains(context.packageName) == true &&
                (process.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND ||
                    process.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE)
        } == true
    }
}
