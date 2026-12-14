package com.sinelynx.grindingrobot.feature.main.viewmodel

import androidx.lifecycle.viewModelScope
import com.sinelynx.grindingrobot.core.common.base.viewmodel.BaseViewModel
import com.sinelynx.grindingrobot.core.data.state.AppState
import com.sinelynx.grindingrobot.core.database.dao.MapDao
import com.sinelynx.grindingrobot.core.model.state.TaskExecutionHistoryPayload
import com.sinelynx.grindingrobot.core.model.state.TaskExecutionHistoryRecordPayload
import com.sinelynx.grindingrobot.core.model.state.TaskExecutionDeletePayload
import com.sinelynx.grindingrobot.core.model.state.TaskSchedulerStream
import com.sinelynx.grindingrobot.core.tcp.TcpManager
import com.sinelynx.grindingrobot.core.util.toast.ToastUtils
import com.sinelynx.grindingrobot.navigation.AppNavigator
import com.sinelynx.grindingrobot.navigation.routes.MapRoutes
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import sl_link.SlLink
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

data class TrajectoryPoint(
    val index: Int,
    val offsetMs: Int,
    val x: Float,
    val y: Float,
    val headingDeg: Float,
    val speed: Float,
    val angularSpeedRadps: Float,
    val discSpeedRpm: Int,
    val speedAvailable: Boolean,
    val discEnabled: Boolean,
    val taskStateValue: Int
)

data class TaskRecordItem(
    val executionId: String,
    val taskId: String,
    val taskName: String,
    val mapId: String,
    val mapName: String,
    val startTime: Long,
    val area: Float,
    val base64Image: String = "",
    val regionRepeats: Map<String, Int> = emptyMap(),
    val coveragePartial: Boolean = false
)

internal fun TaskExecutionHistoryRecordPayload.toTaskRecordItem(mapNames: Map<String, String>) =
    TaskRecordItem(
        executionId = executionId,
        taskId = taskId,
        taskName = taskRecordDisplayName(taskName, startedAt, finishedAt),
        mapId = mapId,
        mapName = mapNames[mapId] ?: mapId.ifBlank { "未知地图" },
        startTime = startedAt.coerceIn(Long.MIN_VALUE / 1000L, Long.MAX_VALUE / 1000L) * 1000L,
        area = executedAreaM2,
        coveragePartial = this.coveragePartial
    )

internal fun taskRecordDisplayName(
    name: String,
    startedAt: Long,
    finishedAt: Long,
    zone: ZoneId = ZoneId.systemDefault()
): String {
    val title = name.trim()
    if (title.isNotEmpty() && title !in setOf("未命名任务", "未命名的任务")) return title
    val formatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.ROOT).withZone(zone)
    fun timestamp(seconds: Long): String? = if (seconds <= 0L) null else runCatching {
        formatter.format(Instant.ofEpochSecond(seconds))
    }.getOrNull()
    val start = timestamp(startedAt) ?: "开始时间未知"
    val end = when {
        finishedAt == 0L -> "进行中"
        startedAt > 0L && finishedAt < startedAt -> "结束时间未知"
        else -> timestamp(finishedAt) ?: "结束时间未知"
    }
    return "$start——$end"
}

data class TaskRecordUiState(
    val records: List<TaskRecordItem> = emptyList(),
    val isLoading: Boolean = false,
    val deletion: TaskRecordDeletionProgress? = null
)

data class TaskRecordDeletionProgress(val total: Int, val deleted: Int = 0)

internal data class TaskRecordDeletionResult(
    val deleted: Int,
    val failureMessage: String?,
    val confirmationTimedOut: Boolean = false
)

internal suspend fun deleteTaskRecords(
    executionIds: List<String>,
    replies: StateFlow<TaskExecutionDeletePayload?>,
    requestDelete: (String) -> Boolean,
    timeoutMs: Long,
    onDeleted: (String) -> Unit
): TaskRecordDeletionResult {
    var deleted = 0
    var failureMessage: String? = null
    for (id in executionIds) {
        if (!requestDelete(id)) {
            return TaskRecordDeletionResult(deleted, "任务记录删除请求发送失败")
        }
        val reply = withTimeoutOrNull(timeoutMs) {
            replies.filterNotNull().first { it.executionId == id }
        } ?: return TaskRecordDeletionResult(
            deleted, "任务记录删除请求超时", confirmationTimedOut = true
        )
        if (reply.isSuccess) {
            deleted++
            onDeleted(id)
        } else if (failureMessage == null) {
            failureMessage = if (reply.resultValue == SlLink.ResultCode.RESULT_BUSY_VALUE) {
                "当前任务正在执行，无法删除"
            } else {
                reply.message.ifBlank { "任务记录删除失败" }
            }
        }
    }
    return TaskRecordDeletionResult(deleted, failureMessage)
}

@HiltViewModel
class TaskRecordViewModel @Inject constructor(
    private val mapDao: MapDao,
    private val tcpManager: TcpManager,
    navigator: AppNavigator,
    appState: AppState
) : BaseViewModel(navigator, appState) {

    private val _uiState = MutableStateFlow(TaskRecordUiState())
    val uiState: StateFlow<TaskRecordUiState> = _uiState.asStateFlow()
    private var loadJob: Job? = null
    private var loadGeneration = 0L

    fun loadRecords() {
        if (_uiState.value.isLoading || _uiState.value.deletion != null) return
        val generation = ++loadGeneration
        _uiState.update { it.copy(isLoading = true) }
        loadJob = viewModelScope.launch {
            try {
                applyTaskExecutionHistory(tcpManager.loadTaskExecutionHistory())
            } finally {
                if (generation == loadGeneration) _uiState.update { it.copy(isLoading = false) }
            }
        }
    }

    fun cancelLoadRecords() {
        loadGeneration++
        loadJob?.cancel()
        _uiState.update { it.copy(isLoading = false) }
    }

    fun openReplay(record: TaskRecordItem) {
        navigate(
            MapRoutes.TaskReplay(
                executionId = record.executionId,
                taskId = record.taskId
            )
        )
    }

    fun deleteRecords(selectedIds: Set<String>) {
        val state = _uiState.value
        if (state.deletion != null || state.isLoading) return
        val ids = state.records.map { it.executionId }
            .filter { it.isNotBlank() && it in selectedIds }
            .distinct()
        if (ids.isEmpty()) return

        _uiState.update { it.copy(deletion = TaskRecordDeletionProgress(ids.size)) }
        viewModelScope.launch {
            val result = try {
                deleteTaskRecords(
                    executionIds = ids,
                    replies = TaskSchedulerStream.taskExecutionDelete,
                    requestDelete = { id ->
                        TaskSchedulerStream.resetTaskExecutionDelete()
                        tcpManager.requestTaskExecutionDelete(id)
                    },
                    timeoutMs = TASK_DELETE_TIMEOUT_MS,
                    onDeleted = { id ->
                        _uiState.update { current ->
                            current.copy(
                                records = current.records.filterNot { it.executionId == id },
                                deletion = current.deletion?.let { it.copy(deleted = it.deleted + 1) }
                            )
                        }
                    }
                )
            } finally {
                _uiState.update { it.copy(deletion = null) }
            }
            val remaining = ids.size - result.deleted
            when {
                remaining == 0 -> ToastUtils.showSuccess("已删除 ${result.deleted} 条任务记录")
                ids.size == 1 -> ToastUtils.showError(result.failureMessage ?: "任务记录删除失败")
                else -> ToastUtils.showError(
                    "已删除 ${result.deleted} 条，${remaining} 条未完成。${result.failureMessage.orEmpty()}"
                )
            }
            if (result.confirmationTimedOut) loadRecords()
        }
    }

    private suspend fun applyTaskExecutionHistory(payload: TaskExecutionHistoryPayload) {
        if (!_uiState.value.isLoading) return
        if (payload.mapId.isNotBlank() || payload.taskId.isNotBlank() ||
            payload.startTime != 0L || payload.endTime != 0L) return
        if (!payload.isSuccess) {
            _uiState.update { it.copy(isLoading = false) }
            ToastUtils.showError(payload.message.ifBlank { "任务记录加载失败" })
            return
        }

        val mapNames = payload.records
            .map { it.mapId }
            .filter { it.isNotBlank() }
            .distinct()
            .associateWith { mapId ->
                mapDao.getMapByMapId(mapId)?.mapName?.takeIf { it.isNotBlank() } ?: mapId
            }
        val records = payload.records.map { record ->
            record.toTaskRecordItem(mapNames)
        }
        _uiState.update { current ->
            current.copy(records = records, isLoading = false)
        }
    }

    override fun onCleared() {
        cancelLoadRecords()
        super.onCleared()
    }

    private companion object {
        const val TASK_DELETE_TIMEOUT_MS = 180_000L
    }
}
