package me.phie.tawc.compositor

import android.app.ActivityManager
import android.content.Context
import me.phie.tawc.launcher.LaunchRegistry

/**
 * The recents tasks of compositor windows (`tawc://activity/<id>`). A task
 * outlives the process that opened it, so after an update or a kill its
 * card holds nothing (notes/multi-activity.md "Cards from before process
 * death").
 */
object WindowTasks {
    private fun id(task: ActivityManager.AppTask) =
        runCatching { task.taskInfo.baseIntent.data?.takeIf { it.scheme == "tawc" }?.lastPathSegment }.getOrNull()

    /** Whether this process opened [id]: a launch splash it reserved or a window it spawned. */
    fun isLive(id: String) = LaunchRegistry.get(id) != null || NativeBridge.wasSpawned(id)

    /** Window tasks this process opened, most recent first. */
    fun live(context: Context): List<ActivityManager.AppTask> =
        context.getSystemService(ActivityManager::class.java).appTasks.filter { t -> id(t)?.let(::isLive) == true }

    /** Remove the cards left from an earlier process. One opening right now is running, so it stays. */
    fun dropStale(context: Context) {
        context.getSystemService(ActivityManager::class.java).appTasks
            .filter { t -> id(t)?.let(::isLive) == false && runCatching { !t.taskInfo.isRunning }.getOrDefault(false) }
            .forEach { runCatching { it.finishAndRemoveTask() } }
    }
}
