package com.camnam.app.compat

import android.app.ActivityManager
import android.content.Context
import com.camnam.app.coordinator.RecentsVisibilityController
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Android implementation of [RecentsVisibilityController] that updates every task belonging
 * to CamNam (`activityManager.appTasks`), ensuring Recents exclusion works even when triggered
 * from Widgets, QS Tiles, or 4x Power Button while no Activity is in the foreground.
 */
@Singleton
class AndroidRecentsVisibilityController @Inject constructor(
    @ApplicationContext private val context: Context,
) : RecentsVisibilityController {

    override fun setExcludedFromRecents(excluded: Boolean) {
        val activityManager = context.getSystemService(ActivityManager::class.java) ?: return
        val tasks = runCatching { activityManager.appTasks }.getOrNull() ?: return
        for (task in tasks) {
            runCatching { task.setExcludeFromRecents(excluded) }
        }
    }
}
