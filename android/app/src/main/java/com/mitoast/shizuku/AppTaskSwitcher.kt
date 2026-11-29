package com.mitoast.shizuku

import android.os.Process
import android.util.Log
import kotlinx.coroutines.delay

/**
 * 通过 Shizuku（shell uid）把指定包**已经存在**的任务切到前台，而不是重新启动一份。
 *
 * 流程：
 *  1. `dumpsys activity activities` 解析现有 task：包名、最近使用时间、是否可见；
 *  2. 优先 `am task focus <taskId>`（AOSP 10 及以上，语义是 setFocusedTask →
 *     ActivityRecord.moveFocusableActivityToTop，把任务提到前台并恢复原 Activity 栈，
 *     不会重新走启动 Intent）；
 *  3. 命令不可用/失败时再试 `am stack move-task <taskId> <rootTaskId> true`；
 *
 * 所有命令都做能力探测与结果校验；全部失败返回 false，由调用方回退到原来的启动逻辑。
 */
object AppTaskSwitcher {

    private const val TAG = "MiToastTaskSwitch"

    /** 提交切换后等待系统完成 transition，再查一次任务状态做确认。 */
    private const val VERIFY_DELAY_MS = 500L

    private data class TaskEntry(
        val taskId: Int,
        val packages: Set<String>,
        val rootTaskId: Int?,
        val displayId: Int?,
        val userId: Int?,
        val lastActiveTime: Long,
        val visible: Boolean?,
        val order: Int
    )

    /**
     * 尝试把 [packageName] 的已有任务切到前台。
     *
     * @return true 已切到前台（或已确认无法进一步验证但命令成功执行）；
     *         false 没有找到现有任务，或所有命令都失败，调用方应回退到 monkey / Intent。
     */
    suspend fun bringToFront(packageName: String): Boolean {
        if (packageName.isBlank()) return false
        if (!ShizukuHelper.isAvailable) {
            Log.i(TAG, "Shizuku unavailable, skip task switch for $packageName")
            return false
        }

        val dump = ShizukuHelper.execute("dumpsys activity activities")
        if (isCommandError(dump)) {
            Log.w(TAG, "query tasks failed, skip task switch: ${shorten(dump)}")
            return false
        }

        val myUser = Process.myUid() / 100000
        val tasks = parseTasks(dump)
        val candidates = tasks.filter {
            it.packages.contains(packageName) && (it.userId == null || it.userId == myUser)
        }
        if (candidates.isEmpty()) {
            Log.i(TAG, "no existing task for $packageName (user=$myUser)")
            return false
        }

        // 多个任务时选最近使用的；同等条件下优先主屏（display 0）和可见任务。
        // Android 16 的 dump 不含 lastActiveTime：此时改用 topResumedActivity 兜底，
        // 再退到可见性与 dump 顺序，避免全部 -1 时排序退化成无序。
        val resumedTaskId = parseResumedTaskId(dump)
        val best = candidates.sortedWith(
            compareByDescending<TaskEntry> { it.displayId == 0 }
                .thenByDescending { it.lastActiveTime }
                .thenByDescending { it.taskId == resumedTaskId }
                .thenByDescending { it.visible == true }
                .thenBy { it.order }
        ).first()
        Log.i(
            TAG,
            "existing task for $packageName: id=${best.taskId} root=${best.rootTaskId} " +
                "display=${best.displayId} lastActive=${best.lastActiveTime} " +
                "visible=${best.visible} resumed=$resumedTaskId " +
                "candidates=${candidates.map { it.taskId }}"
        )

        if (runAm("am task focus ${best.taskId}") && confirm(best.taskId)) {
            Log.i(TAG, "task ${best.taskId} focused")
            return true
        }

        // 兜底：把任务移到自己所在 root task 的顶部（效果同样是把该任务提到前台）。
        val rootTaskId = best.rootTaskId ?: rootTaskIdFromStackList(best.taskId)
        if (rootTaskId != null && moveTask(best.taskId, rootTaskId) && confirm(best.taskId)) {
            Log.i(TAG, "task ${best.taskId} moved to top of rootTask=$rootTaskId")
            return true
        }

        Log.w(TAG, "all bring-to-front strategies failed for $packageName (task=${best.taskId})")
        return false
    }

    private suspend fun moveTask(taskId: Int, rootTaskId: Int): Boolean =
        runAm("am stack move-task $taskId $rootTaskId true")

    private suspend fun runAm(command: String): Boolean {
        val output = ShizukuHelper.execute(command)
        val ok = !isCommandError(output) && !looksLikeFailure(output)
        Log.i(TAG, "$command -> ${shorten(output)} (ok=$ok)")
        return ok
    }

    /**
     * 切换后的确认：任务仍在且可见，视为成功。
     * 旧版本 dump 没有 visible 信息、或查询本身失败时，按"命令已成功"处理，
     * 避免误回退到 monkey 又新开一份。
     */
    private suspend fun confirm(taskId: Int): Boolean {
        delay(VERIFY_DELAY_MS)
        val dump = ShizukuHelper.execute("dumpsys activity activities")
        if (isCommandError(dump)) {
            Log.w(TAG, "verify skipped (query failed), assume success")
            return true
        }
        val task = parseTasks(dump).firstOrNull { it.taskId == taskId }
        if (task == null) {
            Log.w(TAG, "verify: task $taskId no longer exists")
            return false
        }
        val visible = task.visible
        if (visible == null) {
            Log.i(TAG, "verify: task $taskId has no visibility info, assume success")
            return true
        }
        Log.i(TAG, "verify: task $taskId visible=$visible")
        return visible
    }

    /** 旧版本（Android 10~12）的 task dump 没有 rootTaskId，从 `am stack list` 反查。 */
    private suspend fun rootTaskIdFromStackList(taskId: Int): Int? {
        val output = ShizukuHelper.execute("am stack list")
        if (isCommandError(output)) {
            Log.w(TAG, "am stack list failed: ${shorten(output)}")
            return null
        }
        var currentRoot: Int? = null
        output.lineSequence().forEach { raw ->
            val line = raw.trim()
            val header = STACK_HEADER.find(line)
            if (header != null) {
                currentRoot = header.groupValues[1].toIntOrNull()
                return@forEach
            }
            val child = STACK_CHILD.find(line)
            if (child != null && child.groupValues[1].toIntOrNull() == taskId) {
                return currentRoot
            }
        }
        Log.w(TAG, "task $taskId not found in am stack list")
        return null
    }

    private fun parseTasks(dump: String): List<TaskEntry> {
        val result = mutableListOf<TaskEntry>()
        var taskId = -1
        var packages = linkedSetOf<String>()
        var rootTaskId: Int? = null
        var displayId: Int? = null
        var userId: Int? = null
        var lastActiveTime = -1L
        var visible: Boolean? = null
        var order = 0
        var currentDisplay: Int? = null
        var taskSz: Int? = null

        fun flush() {
            if (taskId < 0) return
            // sz=0 是 TaskOrganizer（分屏等）创建的占位任务，不承载任何 Activity，
            // 让它参与候选会把后面的 "Resumed activities" 误算成它的页面
            if (taskSz == 0) return
            val entry = TaskEntry(
                taskId = taskId,
                packages = packages.toSet(),
                rootTaskId = rootTaskId,
                displayId = displayId,
                userId = userId,
                lastActiveTime = lastActiveTime,
                visible = visible,
                order = order
            )
            // Android 16 的 dump 里同一 task 可能出现多次（任务区 + mTaskSupervisor 区），
            // 按 taskId 合并，保留第一次出现的顺序，字段取并集/修复空值。
            val index = result.indexOfFirst { it.taskId == taskId }
            if (index < 0) {
                result += entry
            } else {
                val prev = result[index]
                result[index] = prev.copy(
                    packages = prev.packages + entry.packages,
                    rootTaskId = prev.rootTaskId ?: entry.rootTaskId,
                    displayId = prev.displayId ?: entry.displayId,
                    userId = prev.userId ?: entry.userId,
                    lastActiveTime = maxOf(prev.lastActiveTime, entry.lastActiveTime),
                    visible = prev.visible ?: entry.visible
                )
            }
        }

        dump.lineSequence().forEach { raw ->
            val line = raw.trim()
            val display = DISPLAY_HEADER.find(line)
            if (display != null) {
                currentDisplay = display.groupValues[1].toIntOrNull()
                return@forEach
            }
            val header = TASK_HEADER.find(line)
            if (header != null) {
                flush()
                taskId = header.groupValues[1].toIntOrNull() ?: -1
                packages = linkedSetOf()
                rootTaskId = null
                displayId = currentDisplay
                userId = null
                lastActiveTime = -1L
                visible = null
                order = result.size
                taskSz = TASK_SZ.find(line)?.groupValues?.get(1)?.toIntOrNull()
                USER_ID.find(line)?.let { userId = it.groupValues[1].toIntOrNull() }
                ROOT_TASK_ID.find(line)?.let { rootTaskId = it.groupValues[1].toIntOrNull() }
                VISIBLE.find(line)?.let { visible = it.groupValues[1] == "true" }
                return@forEach
            }
            if (taskId < 0) return@forEach
            // 只认任务自己的 Activity 历史行；`Resumed:` / `mLastPausedActivity:`
            // 等全局或残留字段会把别的包算到当前任务头上（曾把空任务 #7 误关联到 B 站）
            if (line.startsWith("* Hist")) {
                ACTIVITY_RECORD.find(line)?.let {
                    packages += it.groupValues[2]
                    if (userId == null) userId = it.groupValues[1].toIntOrNull()
                }
            }
            ACTIVITY_COMPONENT.find(line)?.let { packages += it.groupValues[1] }
            REAL_ACTIVITY.find(line)?.let { packages += it.groupValues[1] }
            if (rootTaskId == null) {
                ROOT_TASK_ID.find(line)?.let { rootTaskId = it.groupValues[1].toIntOrNull() }
            }
            LAST_ACTIVE_TIME.find(line)?.let {
                it.groupValues[1].toLongOrNull()?.let { value -> lastActiveTime = value }
            }
            if (visible == null) {
                VISIBLE.find(line)?.let { visible = it.groupValues[1] == "true" }
            }
        }
        flush()
        return result
    }

    /** Android 16 的 dump 没有 lastActiveTime，用当前 resumed 的 task 作为"最近使用"兜底。 */
    private fun parseResumedTaskId(dump: String): Int? =
        RESUMED_TASK.find(dump)?.groupValues?.get(1)?.toIntOrNull()

    private fun isCommandError(output: String): Boolean =
        output.startsWith("ERROR") ||
            output.startsWith("EXCEPTION") ||
            output.startsWith("Shizuku not available")

    /** 部分 rom 未知子命令时退出码仍为 0，只能从输出判断。 */
    private fun looksLikeFailure(output: String): Boolean {
        val text = output.lowercase()
        return text.contains("unknown command") || text.contains("error:") || text.contains("exception:")
    }

    private fun shorten(text: String, max: Int = 200): String {
        val oneLine = text.replace('\n', ' ').trim()
        return if (oneLine.length <= max) oneLine else oneLine.take(max) + "..."
    }

    private val TASK_HEADER = Regex("""^\*\s*(?:Task|TaskRecord)\{.*?#(\d+)""")
    private val ACTIVITY_RECORD =
        Regex("""ActivityRecord\{[^}]*?\bu(\d+) ([A-Za-z0-9_.]+)/[^}]*?\bt(\d+)\}""")
    private val ACTIVITY_COMPONENT = Regex("""\bmActivityComponent=([A-Za-z0-9_.]+)/""")
    private val REAL_ACTIVITY = Regex("""\brealActivity=(?:ComponentInfo\{)?([A-Za-z0-9_.]+)/""")
    private val ROOT_TASK_ID = Regex("""\brootTaskId=(\d+)""")
    private val LAST_ACTIVE_TIME = Regex("""\blastActiveTime=(\d+)""")
    private val TASK_SZ = Regex("""\bsz=(\d+)""")
    private val RESUMED_TASK =
        Regex("""\b(?:topResumedActivity|mResumedActivity)=ActivityRecord\{[^}]*?\bt(\d+)\}""")
    private val USER_ID = Regex("""\bU=(\d+)""")
    private val VISIBLE = Regex("""\bvisible=(true|false)""")
    private val DISPLAY_HEADER = Regex("""^Display #(\d+)""")
    private val STACK_HEADER = Regex("""^(?:RootTask|Stack|TaskStack)\s+id=(\d+)""")
    private val STACK_CHILD = Regex("""^taskId=(\d+)""")
}
