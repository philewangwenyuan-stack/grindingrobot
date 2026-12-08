package com.sinelynx.grindingrobot.feature.device.viewmodel

import com.sinelynx.grindingrobot.core.model.state.TaskRuntimeSettingsPayload
import java.util.Locale

enum class TaskRuntimeField(val label: String, val unit: String) {
    RUN_SPEED("直行速度", "m/s"),
    DISC_RPM("研磨转速", "rpm"),
    UTURN_RATIO("掉头转速比例", "%"),
    PILLAR_LOW_RPM("绕柱重复通行转速", "rpm")
}

internal fun TaskRuntimeSettingsPayload.supportsField(field: TaskRuntimeField): Boolean = when (field) {
    TaskRuntimeField.RUN_SPEED, TaskRuntimeField.DISC_RPM -> true
    TaskRuntimeField.UTURN_RATIO -> discUturnSpeedRatio?.let { it > 0f && it <= 1f } == true
    TaskRuntimeField.PILLAR_LOW_RPM -> pillarLowSpeedRpm != null &&
        minPillarLowSpeedRpm?.let { it in 1..maxDiscSpeedRpm } == true
}

internal fun canEditTaskRuntime(taskId: String, taskState: DeviceTaskUiState): Boolean =
    taskId.isNotBlank() && taskState in setOf(DeviceTaskUiState.RUNNING, DeviceTaskUiState.PAUSED)

internal fun TaskRuntimeSettingsPayload.isUsableFor(taskId: String): Boolean =
    this.taskId == taskId && temporary && runSpeed?.let { it.isFinite() && it > 0f && it <= maxRunSpeed } == true &&
        maxRunSpeed.isFinite() && maxRunSpeed > 0f && discSpeedRpm?.let { it in 0..maxDiscSpeedRpm } == true &&
        maxDiscSpeedRpm in 1..32767

internal fun runtimeInputError(field: TaskRuntimeField, input: String, settings: TaskRuntimeSettingsPayload): String? =
    when (field) {
        TaskRuntimeField.RUN_SPEED -> if (input.toFloatOrNull()?.let { it.isFinite() && it > 0f && it <= settings.maxRunSpeed } == true) null
        else "请输入大于 0、不超过 ${settings.maxRunSpeed} m/s 的速度；停止请使用暂停按钮"
        TaskRuntimeField.DISC_RPM -> if (input.toIntOrNull()?.let { it in 0..settings.maxDiscSpeedRpm } == true) null
        else "请输入 0～${settings.maxDiscSpeedRpm} 的整数转速"
        TaskRuntimeField.UTURN_RATIO -> if (input.toFloatOrNull()?.let { it / 100f > 0f && it <= 100f } == true) null
        else "请输入大于 0、不超过 100 的百分比"
        TaskRuntimeField.PILLAR_LOW_RPM -> if (settings.minPillarLowSpeedRpm?.let { minimum ->
                input.toIntOrNull()?.let { it in minimum..settings.maxDiscSpeedRpm }
            } == true) null
        else "请输入 ${settings.minPillarLowSpeedRpm}～${settings.maxDiscSpeedRpm} 的整数转速"
    }

internal fun runtimeInput(field: TaskRuntimeField, settings: TaskRuntimeSettingsPayload): String = when (field) {
    TaskRuntimeField.RUN_SPEED -> String.format(Locale.US, "%.3f", settings.runSpeed)
    TaskRuntimeField.DISC_RPM -> settings.discSpeedRpm.toString()
    TaskRuntimeField.UTURN_RATIO -> settings.discUturnSpeedRatio?.let {
        java.math.BigDecimal(it.toString()).movePointRight(2).stripTrailingZeros().toPlainString()
    }.orEmpty()
    TaskRuntimeField.PILLAR_LOW_RPM -> settings.pillarLowSpeedRpm?.toString().orEmpty()
}

internal fun stepRuntimeInput(field: TaskRuntimeField, input: String, direction: Int, settings: TaskRuntimeSettingsPayload): String = when (field) {
    TaskRuntimeField.RUN_SPEED -> String.format(Locale.US, "%.3f", (
        (input.toFloatOrNull()?.takeIf { it.isFinite() } ?: settings.runSpeed!!) + direction * 0.01f
    ).coerceIn(minOf(0.01f, settings.maxRunSpeed), settings.maxRunSpeed))
    TaskRuntimeField.DISC_RPM -> ((input.toLongOrNull() ?: settings.discSpeedRpm!!.toLong())
        .coerceIn(0L, settings.maxDiscSpeedRpm.toLong()) + direction * 10L)
        .coerceIn(0L, settings.maxDiscSpeedRpm.toLong()).toString()
    TaskRuntimeField.UTURN_RATIO -> ((input.toFloatOrNull()?.takeIf { it.isFinite() }
        ?: (settings.discUturnSpeedRatio!! * 100f)) + direction).coerceIn(1f, 100f).toString()
    TaskRuntimeField.PILLAR_LOW_RPM -> {
        val minimum = requireNotNull(settings.minPillarLowSpeedRpm).toLong()
        val maximum = settings.maxDiscSpeedRpm.toLong()
        val rpm = input.toLongOrNull() ?: requireNotNull(settings.pillarLowSpeedRpm).toLong()
        (rpm.coerceIn(minimum, maximum) + direction * 10L).coerceIn(minimum, maximum).toString()
    }
}
