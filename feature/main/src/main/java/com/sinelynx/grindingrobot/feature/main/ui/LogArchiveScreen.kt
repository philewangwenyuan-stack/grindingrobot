package com.sinelynx.grindingrobot.feature.main.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sinelynx.grindingrobot.feature.main.viewmodel.LogArchiveViewModel
import com.sinelynx.grindingrobot.feature.main.viewmodel.logSize
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import sl_link.SlLink.LogArchiveEntry

private val LogBlue = Color(0xFF00A0E9)
private val LogInk = Color(0xFF202937)
private val LogMuted = Color(0xFF596580)
private val LogSurface = Color(0xFFF6F8FB)
private val LogTint = Color(0xFFE0F3FE)
private val LogLine = Color(0xFFDFE6EF)
private val LogDateTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

@Composable
internal fun LogArchiveScreen(viewModel: LogArchiveViewModel, modifier: Modifier = Modifier) {
    val state by viewModel.state.collectAsState()
    val context = LocalContext.current
    var onPermissionGranted by remember { mutableStateOf<(() -> Unit)?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) onPermissionGranted?.invoke()
        onPermissionGranted = null
    }
    val withStoragePermission: (() -> Unit) -> Unit = { action ->
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            onPermissionGranted = action
            permission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else action()
    }
    var datePicker by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(viewModel) {
        if (!viewModel.state.value.downloading && viewModel.state.value.status == null) viewModel.refresh()
    }
    val canEdit = !state.downloading
    val canDownload = !state.downloading && !state.loading
    val selectedBytes = state.entries.filter { it.archiveId in state.selected }.sumOf { it.originalBytes }

    Column(
        modifier.clip(RoundedCornerShape(24.dp)).background(LogSurface).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("日志管理", Modifier.weight(1f), color = LogInk, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            if (state.retentionCount > 0) {
                Text("已用 ${logSize(state.usedBytes)} / ${logSize(state.retentionBytes)} · " +
                    "${state.archiveCount} / ${state.retentionCount} 份", color = LogMuted, fontSize = 13.sp)
            }
        }
        if (state.active.isNotEmpty()) {
            state.active.take(1).forEach { entry ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(LogTint)
                    .padding(horizontal = 14.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("当前启动", color = LogInk, fontWeight = FontWeight.Bold)
                        Text("${archiveTime(entry)} · 运行中", color = LogMuted, fontSize = 13.sp)
                    }
                    OutlinedButton(
                        onClick = { withStoragePermission { viewModel.download(listOf(entry)) } },
                        enabled = canDownload,
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = LogBlue)
                    ) { Text("导出诊断包") }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("启动时间", color = LogInk, fontWeight = FontWeight.Bold)
            OutlinedButton(onClick = { datePicker = true }, enabled = canEdit,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = LogInk)) {
                Text(state.start?.toString() ?: "开始日期", maxLines = 1)
            }
            Text("至", color = LogMuted)
            OutlinedButton(onClick = { datePicker = false }, enabled = canEdit,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = LogInk)) {
                Text(state.end?.toString() ?: "结束日期", maxLines = 1)
            }
            Button(onClick = viewModel::refresh, enabled = canEdit,
                colors = ButtonDefaults.buttonColors(containerColor = LogBlue)) { Text("筛选") }
            TextButton(onClick = viewModel::reset, enabled = canEdit) { Text("重置", color = LogMuted) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("启动归档", color = LogInk, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Text("共 ${state.entries.size} 份", color = LogMuted, fontSize = 13.sp)
        }
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(LogLine),
            verticalAlignment = Alignment.CenterVertically) {
            val selection = when {
                state.selected.isEmpty() -> ToggleableState.Off
                state.selected.size == state.entries.size -> ToggleableState.On
                else -> ToggleableState.Indeterminate
            }
            TriStateCheckbox(state = selection, onClick = viewModel::toggleAll,
                modifier = Modifier.semantics { contentDescription = "全选筛选结果" },
                enabled = canDownload && state.entries.isNotEmpty(),
                colors = CheckboxDefaults.colors(checkedColor = LogBlue, uncheckedColor = LogMuted))
            ArchiveCell("日志名称", 1.35f, header = true)
            ArchiveCell("启动时间", 1.35f, header = true)
            ArchiveCell("状态", .65f, header = true)
            ArchiveCell("大小", .8f, header = true)
            ArchiveCell("下载", 1f, header = true)
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            if (state.entries.isEmpty()) {
                item {
                    Box(Modifier.fillMaxWidth().padding(vertical = 18.dp), contentAlignment = Alignment.Center) {
                        Text(if (state.loading) "正在读取归档…" else "暂无符合条件的已结束归档", color = LogMuted)
                    }
                }
            }
            items(state.entries, key = { it.archiveId }) { entry ->
                val selected = entry.archiveId in state.selected
                Row(Modifier.fillMaxWidth().background(if (selected) LogTint else Color.Transparent),
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = selected, onCheckedChange = { viewModel.toggle(entry.archiveId) },
                        modifier = Modifier.semantics { contentDescription = "选择 ${entry.name}" },
                        enabled = canDownload,
                        colors = CheckboxDefaults.colors(checkedColor = LogBlue, uncheckedColor = LogMuted))
                    ArchiveCell(entry.name, 1.35f)
                    ArchiveCell(archiveTime(entry), 1.35f)
                    ArchiveCell(if (entry.active) "运行中" else "已结束", .65f)
                    ArchiveCell(logSize(entry.originalBytes), .8f)
                    Box(Modifier.weight(1f)) {
                        TextButton(onClick = { withStoragePermission { viewModel.download(listOf(entry)) } },
                            enabled = canDownload,
                            colors = ButtonDefaults.textButtonColors(contentColor = LogBlue)) {
                            Text("下载 ZIP", maxLines = 1)
                        }
                    }
                }
                HorizontalDivider(color = LogLine)
            }
        }
        state.status?.let { Text(it, color = LogInk, fontSize = 13.sp) }
        state.progress?.let { progress ->
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth(), color = LogBlue)
        }
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(LogTint)
            .padding(horizontal = 14.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("已选 ${state.selected.size} 份 · 原始 ${logSize(selectedBytes)}",
                    color = LogInk, fontWeight = FontWeight.Bold)
                Text("保存到 下载/Grinder/", color = LogMuted, fontSize = 13.sp)
            }
            if (state.downloading) {
                TextButton(onClick = viewModel::cancelDownload) { Text("暂停", color = LogBlue) }
            } else if (state.canRetry) {
                TextButton(onClick = { withStoragePermission(viewModel::retry) }) { Text("重试未完成", color = LogBlue) }
            }
            Button(onClick = { withStoragePermission(viewModel::downloadSelected) },
                enabled = canDownload && state.selected.isNotEmpty(),
                colors = ButtonDefaults.buttonColors(containerColor = LogBlue),
                modifier = Modifier.heightIn(min = 44.dp)) { Text("批量下载 ZIP") }
        }
    }
    datePicker?.let { isStart ->
        LogDatePicker(if (isStart) state.start else state.end, onDismiss = { datePicker = null }) {
            viewModel.setDate(isStart, it)
            datePicker = null
        }
    }
}

@Composable
private fun RowScope.ArchiveCell(text: String, weight: Float, header: Boolean = false) {
    Text(text, Modifier.weight(weight).padding(end = 4.dp), color = LogInk,
        fontWeight = if (header) FontWeight.Bold else FontWeight.Normal,
        fontSize = 13.sp, maxLines = if (header) 1 else 2, overflow = TextOverflow.Ellipsis)
}

private fun archiveTime(entry: LogArchiveEntry): String =
    Instant.ofEpochMilli(entry.startedAtMs).atZone(ZoneId.systemDefault()).format(LogDateTime)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LogDatePicker(date: LocalDate?, onDismiss: () -> Unit, onSelected: (LocalDate) -> Unit) {
    val pickerState = rememberDatePickerState(
        initialSelectedDateMillis = date?.atStartOfDay(ZoneOffset.UTC)?.toInstant()?.toEpochMilli(),
        yearRange = 1970..2100
    )
    MaterialTheme(colorScheme = lightColorScheme(primary = LogBlue, surface = Color.White, onSurface = LogInk)) {
        DatePickerDialog(onDismissRequest = onDismiss,
            confirmButton = {
                TextButton(enabled = pickerState.selectedDateMillis != null, onClick = {
                    pickerState.selectedDateMillis?.let { onSelected(Instant.ofEpochMilli(it).atOffset(ZoneOffset.UTC).toLocalDate()) }
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
        ) { DatePicker(state = pickerState) }
    }
}
