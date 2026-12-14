package com.sinelynx.grindingrobot.feature.main.ui

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.sinelynx.grindingrobot.feature.main.R
import com.sinelynx.grindingrobot.feature.main.ui.component.ConfirmOverlayDialog
import com.sinelynx.grindingrobot.feature.main.viewmodel.TaskRecordItem
import com.sinelynx.grindingrobot.feature.main.viewmodel.TaskRecordUiState
import com.sinelynx.grindingrobot.feature.main.viewmodel.TaskRecordViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.sinelynx.grindingrobot.feature.map.R as MapR

@Composable
fun TaskRecordRoute(
    viewModel: TaskRecordViewModel, modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    LaunchedEffect(viewModel) {
        viewModel.loadRecords()
    }
    DisposableEffect(viewModel) {
        onDispose { viewModel.cancelLoadRecords() }
    }
    TaskRecordScreen(
        uiState = uiState,
        onDeleteRecords = viewModel::deleteRecords,
        onReplayClick = viewModel::openReplay,
        modifier = modifier
    )
}

@Composable
fun TaskRecordScreen(
    uiState: TaskRecordUiState,
    onDeleteRecords: (Set<String>) -> Unit,
    onReplayClick: (TaskRecordItem) -> Unit,
    modifier: Modifier = Modifier
) {
    var selecting by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf(emptySet<String>()) }
    var pendingDeleteIds by remember { mutableStateOf(emptySet<String>()) }
    val deletableIds = remember(uiState.records) {
        uiState.records.map { it.executionId }.filter { it.isNotBlank() }.toSet()
    }
    val selected = selectedIds.intersect(deletableIds)
    val deletion = uiState.deletion
    val actionsEnabled = deletion == null && !uiState.isLoading

    LaunchedEffect(deletableIds, deletion) {
        if (deletion == null) {
            val remainingSelection = selectedIds.intersect(deletableIds)
            if (deletableIds.isEmpty() || (selectedIds.isNotEmpty() && remainingSelection.isEmpty())) {
                selecting = false
            }
            selectedIds = remainingSelection
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "任务记录",
                    fontSize = 20.sp,
                    color = Color(0xFF202937),
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                if (deletion != null) {
                    Text("删除中 ${deletion.deleted}/${deletion.total}")
                } else if (selecting) {
                    val allSelected = selected.isNotEmpty() && selected == deletableIds
                    TextButton(
                        onClick = { selectedIds = if (allSelected) emptySet() else deletableIds },
                        enabled = actionsEnabled && deletableIds.isNotEmpty()
                    ) {
                        Text(if (allSelected) "取消全选" else "全选")
                    }
                    TextButton(onClick = {
                        selecting = false
                        selectedIds = emptySet()
                    }) {
                        Text("取消")
                    }
                    TextButton(
                        onClick = { pendingDeleteIds = selected },
                        enabled = actionsEnabled && selected.isNotEmpty()
                    ) {
                        Text("删除所选（${selected.size}）", color = if (actionsEnabled && selected.isNotEmpty()) {
                            Color(0xFFB3261E)
                        } else {
                            Color(0xFF9DA3AF)
                        })
                    }
                } else if (deletableIds.isNotEmpty()) {
                    TextButton(onClick = { selecting = true }, enabled = actionsEnabled) {
                        Text("批量删除")
                    }
                }
            }

            if (uiState.isLoading && uiState.records.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(color = Color(0xFF00A0E9))
                }
            } else if (uiState.records.isEmpty()) {
                // 空数据展示状态
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Image(
                            painter = painterResource(id = MapR.drawable.ic_workspace_empty),
                            contentDescription = "暂无数据",
                            modifier = Modifier.size(90.dp)
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            text = "暂无数据", color = Color(0xFF9DA3AF), fontSize = 16.sp
                        )
                    }
                }
            } else {
                // 有数据展示列表
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    items(
                        uiState.records,
                        key = { "${it.executionId}:${it.taskId}:${it.startTime}" }
                    ) { record ->
                        TaskRecordCard(
                            record = record,
                            actionsEnabled = actionsEnabled,
                            selecting = selecting,
                            selected = record.executionId in selected,
                            onSelectionChanged = { checked ->
                                selectedIds = if (checked) selectedIds + record.executionId
                                else selectedIds - record.executionId
                            },
                            onDeleteClick = { pendingDeleteIds = setOf(record.executionId) },
                            onReplayClick = onReplayClick
                        )
                    }
                }
            }
        }
    }

    if (pendingDeleteIds.isNotEmpty()) {
        val count = pendingDeleteIds.size
        ConfirmOverlayDialog(
            title = if (count == 1) "删除任务记录？" else "删除 ${count} 条任务记录？",
            message = if (count == 1) {
                "该次任务记录、轨迹及地图快照将被删除，且无法恢复"
            } else {
                "选中的任务记录及其轨迹、地图快照将被删除，且无法恢复"
            },
            confirmText = "删除",
            cancelText = "取消",
            onConfirm = {
                if (actionsEnabled) onDeleteRecords(pendingDeleteIds)
                pendingDeleteIds = emptySet()
            },
            onCancel = { pendingDeleteIds = emptySet() }
        )
    }
}

@Composable
private fun TaskRecordCard(
    record: TaskRecordItem,
    actionsEnabled: Boolean,
    selecting: Boolean,
    selected: Boolean,
    onSelectionChanged: (Boolean) -> Unit,
    onDeleteClick: () -> Unit,
    onReplayClick: (TaskRecordItem) -> Unit
) {
    val thumbnailBitmap = remember(record.base64Image) {
        decodeBase64ThumbnailToImageBitmap(record.base64Image)
    }

    val formattedDate = remember(record.startTime) {
        SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(record.startTime))
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Color.White)
            .border(1.dp, Color(0xFFE2E8F0), RoundedCornerShape(16.dp))
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // 左侧：地图缩略图圆角方块
        Box(
            modifier = Modifier
                .size(68.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xFFEDEDF0)), contentAlignment = Alignment.Center
        ) {
            if (thumbnailBitmap != null) {
                Image(
                    bitmap = thumbnailBitmap,
                    contentDescription = "地图缩略图",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Image(
                    painter = painterResource(id = MapR.drawable.ic_workspace_empty),
                    contentDescription = "地图缩略图",
                    colorFilter = ColorFilter.tint(Color(0xFFE2E7EE)),
                    modifier = Modifier.size(36.dp)
                )
            }
        }

        // 中间：任务名称与属性值
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(start = 16.dp)
        ) {
            Text(
                text = record.taskName,
                fontSize = 18.sp,
                color = Color(0xFF202937),
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(24.dp)
            ) {
                // 地图名称属性
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(16.dp)
                            .background(Color(0xFFD9D9D9))
                    )
                    Text(
                        text = record.mapName, fontSize = 14.sp, color = Color(0xFF9DA3AF)
                    )
                }

                // 时间属性
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        painter = painterResource(id = MapR.drawable.ic_home_map_time),
                        contentDescription = "时间",
                        tint = Color(0xFF9DA3AF),
                        modifier = Modifier.size(12.dp)
                    )
                    Text(
                        text = formattedDate, fontSize = 14.sp, color = Color(0xFF9DA3AF)
                    )
                }

                // 研磨面积属性
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        painter = painterResource(id = MapR.drawable.ic_home_map_area),
                        contentDescription = "面积",
                        tint = Color(0xFF9DA3AF),
                        modifier = Modifier.size(12.dp)
                    )
                    Text(
                        text = (if (record.coveragePartial) "≥" else "") + "%.2fm²".format(record.area),
                        fontSize = 14.sp,
                        color = Color(0xFF9DA3AF)
                    )
                }
            }
        }

        val canDelete = actionsEnabled && record.executionId.isNotBlank()
        if (selecting) {
            Checkbox(
                checked = selected,
                onCheckedChange = onSelectionChanged,
                enabled = canDelete,
                modifier = Modifier.semantics { contentDescription = record.taskName }
            )
        } else {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // 删除按钮（灰色垃圾箱）
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .alpha(if (canDelete) 1f else 0.4f)
                        .clickable(enabled = canDelete, onClick = onDeleteClick),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = painterResource(id = MapR.drawable.ic_workspace_del),
                        contentDescription = "删除任务记录",
                        tint = Color(0xFF9DA3AF),
                        modifier = Modifier.size(36.dp)
                    )
                }

                // 任务回放按钮
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF00A0E9))
                        .clickable(enabled = actionsEnabled) { onReplayClick(record) },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        painter = painterResource(id = R.drawable.ic_task_record),
                        contentDescription = "任务回放",
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

private fun decodeBase64ThumbnailToImageBitmap(base64: String): ImageBitmap? {
    if (base64.isBlank()) return null
    return try {
        val bytes = Base64.decode(base64, Base64.DEFAULT)
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        bitmap?.asImageBitmap()
    } catch (e: Exception) {
        null
    }
}
