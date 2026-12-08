package com.sinelynx.grindingrobot.core.tcp

import com.sinelynx.grindingrobot.core.data.state.AppState
import com.sinelynx.grindingrobot.core.model.state.TaskObstacleRegionConfig
import com.sinelynx.grindingrobot.core.model.state.TaskRegionRepeatConfig
import com.sinelynx.grindingrobot.core.model.state.MapImagePayload
import com.sinelynx.grindingrobot.core.model.state.MapImageStream
import com.sinelynx.grindingrobot.core.model.state.MapModeResponsePayload
import com.sinelynx.grindingrobot.core.model.state.MapModeStream
import com.sinelynx.grindingrobot.core.model.state.TaskExecutionHistoryPayload
import com.sinelynx.grindingrobot.core.model.state.TaskSchedulerStream
import com.sinelynx.grindingrobot.core.util.log.LogUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import sl_link.SlLink
import sl_link.SlMessageBuilder
import sl_link.SlLink.ControlCommand
import sl_link.SlLink.MapEditCommand
import java.time.LocalTime
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

internal fun buildEmergencyStopCommand(enabled: Boolean): ControlCommand =
    ControlCommand.newBuilder().setEmergencyStop(
        SlLink.EmergencyStopControl.newBuilder().setEnabled(enabled)
    ).build()

internal fun buildTaskConfig(
    taskId: String?,
    taskName: String,
    mapId: String,
    regionRepeats: List<TaskRegionRepeatConfig>,
    obstacles: List<TaskObstacleRegionConfig>
): SlLink.TaskConfig {
    require(taskName.isNotBlank()) { "请输入任务名称" }
    val build = SlLink.TaskConfig.newBuilder()
        .setTaskId(taskId.orEmpty())
        .setTaskName(taskName.trim())
        .setMapId(mapId)
    regionRepeats
        .filter { it.regionId.isNotBlank() }
        .forEach { region ->
            build.addSelectedWorkRegionIds(region.regionId)
            build.addRegionRepeats(
                SlLink.RegionRepeatItem.newBuilder()
                    .setRegionId(region.regionId)
                    .setRepeat(region.repeat.coerceAtLeast(1))
                    .build()
            )
        }
    obstacles.forEach { obstacle ->
        val regionBuilder = SlLink.PolygonRegion.newBuilder()
            .setRegionId(obstacle.regionId)
            .setName(obstacle.name)
            .setRegionType(SlLink.RegionType.REGION_TYPE_OBSTACLE)
            .setEnabled(true)
            .setClosed(true)
            .setPriority(10)
        obstacle.points.forEach { point ->
            regionBuilder.addPoints(
                SlLink.PolygonPoint.newBuilder()
                    .setX(point.x)
                    .setY(point.y)
                    .build()
            )
        }
        build.addObstacleRegions(regionBuilder.build())
    }
    return build.build()
}

internal fun buildTaskExecutionHistoryRequest(
    mapId: String? = null,
    taskId: String? = null,
    startTime: Long = 0L,
    endTime: Long = 0L,
    maxChunkSize: Int = 4096
): SlLink.TaskExecutionHistoryRequest = SlLink.TaskExecutionHistoryRequest.newBuilder()
    .setMapId(mapId.orEmpty())
    .setTaskId(taskId.orEmpty())
    .setStartTime(startTime)
    .setEndTime(endTime)
    .setMaxChunkSize(maxChunkSize.coerceAtLeast(1))
    .build()

internal fun buildTaskTrajectoryRequest(
    executionId: String? = null,
    taskId: String? = null,
    startTime: Long = 0L,
    endTime: Long = 0L,
    startIndex: Int = 0,
    maxPoints: Int = 14_400,
    sampleStep: Int = 1,
    maxChunkSize: Int = 4096
): SlLink.TaskTrajectoryRequest = SlLink.TaskTrajectoryRequest.newBuilder()
    .setExecutionId(executionId.orEmpty())
    .setTaskId(taskId.orEmpty())
    .setStartTime(startTime)
    .setEndTime(endTime)
    .setStartIndex(startIndex.coerceAtLeast(0))
    .setMaxPoints(maxPoints.coerceAtLeast(1))
    .setSampleStep(sampleStep.coerceAtLeast(1))
    .setMaxChunkSize(maxChunkSize.coerceAtLeast(1))
    .build()

internal fun buildTaskExecutionDeleteRequest(
    executionId: String
): SlLink.TaskExecutionDeleteRequest = SlLink.TaskExecutionDeleteRequest.newBuilder()
    .setExecutionId(executionId)
    .build()

internal fun buildSystemCacheClearRequest(
    clearMemoryCache: Boolean,
    clearTemporaryFiles: Boolean,
    clearLogs: Boolean
): SlLink.SystemCacheClearRequest? {
    if (!clearMemoryCache && !clearTemporaryFiles && !clearLogs) return null
    return SlLink.SystemCacheClearRequest.newBuilder()
        .setClearMemoryCache(clearMemoryCache)
        .setClearTemporaryFiles(clearTemporaryFiles)
        .setClearLogs(clearLogs)
        .build()
}

/**
 * 构造 Step3 保存工作区的 0x0509 MapEditCommand，不在此处发送网络请求。
 * 扫描方向写入 region.global_direction 字符串；X/-X/Y/-Y 的负号直接传给设备，不转换为角度。
 * 这不是 0x0505 路径请求的可选 global_direction 参数，两条链路分别负责区域配置和发起规划。
 * 独立为纯构造函数，方便用 Protobuf 编解码测试验证方向、区域 ID 和姿态均按原值传递。
 */
internal fun buildWorkspaceUpsertCommand(
    editId: String,
    mapId: String,
    regionId: String,
    areaCode: String,
    points: List<Pair<Float, Float>>,
    startPose: Pair<Float, Float>?,
    endPose: Pair<Float, Float>?,
    globalDirection: String
): MapEditCommand {
    // Locale.ROOT 保证协议字符串不受系统语言影响；只规范大小写，保留负号，未知值回退 X。
    val normalizedDirection = globalDirection.uppercase(java.util.Locale.ROOT)
        .takeIf { it in setOf("X", "-X", "Y", "-Y") } ?: "X"
    val region = SlLink.PolygonRegion.newBuilder()
        .setRegionId(regionId)
        .setName("wr_$areaCode")
        .setRegionType(SlLink.RegionType.REGION_TYPE_WORK)
        .setEnabled(true)
        .setClosed(true)
        .setPriority(10)
        .setGlobalDirection(normalizedDirection)
        .apply {
            points.forEach { (x, y) ->
                addPoints(SlLink.PolygonPoint.newBuilder().setX(x).setY(y))
            }
        }
        .build()
    return MapEditCommand.newBuilder()
        .setEditId(editId)
        .setMapId(mapId)
        .setOperation(SlLink.MapEditOperation.MAP_EDIT_OP_UPSERT_WORK_REGION)
        .setRegionName(region.name)
        .setRegion(region)
        .apply {
            startPose?.let { (x, y) ->
                setStartPose(SlLink.Pose2D.newBuilder().setX(x).setY(y).setHeadingDeg(0f))
            }
            endPose?.let { (x, y) ->
                setEndPose(SlLink.Pose2D.newBuilder().setX(x).setY(y).setHeadingDeg(0f))
            }
        }
        .build()
}

internal fun buildDeleteRegionCommand(
    editId: String,
    mapId: String,
    regionId: String,
    regionType: SlLink.RegionType
): MapEditCommand = MapEditCommand.newBuilder()
    .setEditId(editId)
    .setMapId(mapId)
    .setOperation(SlLink.MapEditOperation.MAP_EDIT_OP_DELETE_REGION)
    .setTargetRegionId(regionId)
    .setTargetRegionType(regionType)
    .build()

/**
 * TCP管理器
 * 提供给上层应用使用的TCP连接管理封装
 * 集成SL-Link协议解析，处理粘包、拆包等问题
 *
 * @param tcpService TCP服务
 * @param slLinkManager SL-Link协议管理器
 * @param appState 应用全局状态
 * @author Dreamj
 */
@Singleton
class TcpManager @Inject constructor(
    private val tcpService: PairedTcpService,
    private val slLinkManager: SlLinkManager,
    private val appState: AppState
) {
    // 协程作用域
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mapSnapshots = MapSnapshotLoader(
        frames = MapImageStream.frames,
        results = MapImageStream.results,
        send = { mapId, requestId -> requestMapSnapshot(mapId, requestId = requestId) },
        cancel = ::cancelMapSnapshotRequest,
    )

    // 记录最后一次连接参数
    @Volatile private var lastHost: String? = null
    @Volatile private var lastPort: Int? = null
    private val logRequests = ConcurrentHashMap<String, CompletableDeferred<SlLink.LogArchiveResponse>>()

    init {
        slLinkManager.setOnRadarMapSyncResponse {
            val sent = requestMapSnapshot()
            if (!sent) {
                LogUtils.w("雷达地图同步响应后请求地图发送失败")
            }
        }

        // 设置回调
        tcpService.setCallback(object : PairedTcpService.Callback {
            override fun onFrameReceived(frame: sl_link.SlFrame, arrivalMonotonicS: Double, controlChannel: Boolean) {
                if (!controlChannel && frame.msgId.toInt() == SlLink.MessageId.MSG_ID_LOG_ARCHIVE_RESPONSE_VALUE) {
                    val reply = runCatching { SlLink.LogArchiveResponse.parseFrom(frame.payload) }.getOrNull()
                    if (reply != null) logRequests[reply.requestId]?.complete(reply)
                    return
                }
                slLinkManager.handleParsedFrame(frame, arrivalMonotonicS, controlChannel)
            }
            override fun onControlConnectionChanged(ready: Boolean) {
                if (!ready) resetCommandReplies(controlChannel = true)
            }
            override fun onConnected() {
                slLinkManager.deviceEvents.onConnected()
                LogUtils.d("TCP连接已建立")
                slLinkManager.clearMapTransfer()
                slLinkManager.clearTaskPathTransfer()
                resetCommandReplies(controlChannel = false)
                // Read actual settings on every connection, including automatic reconnects.
                // Never write the cached footprint back to the controller.
                if (!requestSettingRead(readChassis = true, readMap = true, readRpp = true)) {
                    LogUtils.w("TCP 重连后读取机器参数发送失败")
                }
            }

            override fun onDisconnected(reason: String) {
                slLinkManager.deviceEvents.onDisconnected()
                LogUtils.d("TCP连接已断开: $reason")
                slLinkManager.clearMapTransfer()
                slLinkManager.clearTaskPathTransfer()
                resetCommandReplies(controlChannel = false)
                // 清除设备状态，更新系统状态为连接错误
                appState.clearDeviceStatus()
            }

        })
    }

    suspend fun connectConfiguredEndpoint(forceReconnect: Boolean = true): Boolean {
        return connectEndpoint(appState.resolveTcpEndpoint(), forceReconnect)
    }

    suspend fun switchTcpEndpoint(host: String, port: Int): Boolean {
        return switchTcpEndpoint(AppState.TcpEndpoint(host, port))
    }

    suspend fun switchTcpEndpoint(endpoint: AppState.TcpEndpoint): Boolean {
        appState.setTcpEndpoint(endpoint)
        return connectEndpoint(appState.resolveTcpEndpoint(), forceReconnect = true)
    }

    suspend fun connectEndpoint(
        endpoint: AppState.TcpEndpoint,
        forceReconnect: Boolean = true
    ): Boolean {
        val host = endpoint.host.trim()
        val port = endpoint.port
        val isSameEndpoint = lastHost == host && lastPort == port
        if (!forceReconnect && isSameEndpoint && tcpService.isConnected()) {
            return true
        }

        appState.prepareDeviceSettings(AppState.TcpEndpoint(host, port))
        lastHost = host
        lastPort = port

        if (tcpService.isConnected() || forceReconnect) {
            tcpService.disconnect()
        }

        return tcpService.connectAsync(host, port)
    }

    /**
     * 获取连接状态Flow
     */
    fun getConnectionStateFlow(): StateFlow<ConnectionState> {
        return tcpService.connectionState
    }

    fun logArchiveEndpoint(): String? = lastHost?.let { "$it:$lastPort" }

    suspend fun requestLogArchive(
        endpoint: String,
        request: SlLink.LogArchiveRequest.Builder
    ): SlLink.LogArchiveResponse {
        if (endpoint != logArchiveEndpoint() || !isConnected()) throw IOException("设备连接不可用")
        val id = UUID.randomUUID().toString()
        val response = CompletableDeferred<SlLink.LogArchiveResponse>()
        logRequests[id] = response
        try {
            val frame = SlMessageBuilder.buildFrame(
                SlLink.MessageId.MSG_ID_LOG_ARCHIVE_REQUEST_VALUE.toUShort(),
                request.setRequestId(id).build().toByteArray(),
                dstId = 0x10u,
                compId = 0x00u
            )
            if (!tcpService.sendData(frame, null)) throw IOException("日志请求未发送")
            return withTimeoutOrNull(5_000) { response.await() }
                ?.takeIf { endpoint == logArchiveEndpoint() }
                ?: throw IOException("日志请求超时或设备已切换")
        } finally {
            logRequests.remove(id)
        }
    }

    /**
     * 发送数据
     *
     * @param data 要发送的数据
     * @return 发送是否成功
     */
    fun sendData(data: ByteArray, onWritten: (() -> Unit)? = null): Boolean {
        return if (tcpService.isConnected() || tcpService.isControlReady()) {
            val success = tcpService.sendData(data, onWritten)
            if (success) {
                val hex = data.joinToString(separator = " ") { byte -> "%02X".format(byte) }
                LogUtils.d("数据发送成功: $hex")
            } else {
                LogUtils.d("数据发送失败")
            }
            success
        } else {
            LogUtils.d("TCP未连接，无法发送数据")
            false
        }
    }

    /**
     * 断开连接
     */
    fun disconnect() {
        tcpService.disconnect()
    }

    /**
     * 检查是否已连接
     *
     * @return 是否已连接
     */
    fun isConnected(): Boolean {
        return tcpService.isConnected()
    }

    fun isControlReady(): Boolean = tcpService.isControlReady()
    val channelStatus get() = tcpService.status
    fun channelLatencySnapshot() = tcpService.latencySnapshot()
    val manualCancellation get() = tcpService.manualCancellation
    fun onForeground() = tcpService.onForeground()
    fun onBackground() = tcpService.onBackground()

    /**
     * 请求地图快照
     */
    fun requestMapSnapshot(mapId: String? = null, dstId: UByte = 0x10u, requestId: Long = 0L): Boolean {
        val effectiveRequestId = requestId.takeIf { it != 0L }
            ?: ((UUID.randomUUID().mostSignificantBits and Long.MAX_VALUE).takeIf { it != 0L } ?: 1L)
        val builder = SlLink.MapRequest.newBuilder()
        builder.maxChunkSize = 4096
        builder.requestId = effectiveRequestId
        if (!mapId.isNullOrBlank()) {
            builder.mapId = mapId
        }
        val frameData = slLinkManager.requestMap(builder.build().toByteArray(), dstId)
        if (!slLinkManager.expectMapRequest(effectiveRequestId)) return false
        val sent = sendData(frameData)
        if (!sent) slLinkManager.cancelMapRequest(effectiveRequestId)
        return sent
    }

    fun cancelMapSnapshotRequest(requestId: Long) {
        slLinkManager.cancelMapRequest(requestId)
    }

    suspend fun loadMapSnapshot(mapId: String, timeoutMs: Long): MapImagePayload =
        mapSnapshots.load(mapId, timeoutMs)

    /**
     * 请求设备切换地图模式（0x0512）。
     * 建图入口应等待对应的 0x0513 成功响应后，再请求 LIVE_MAP 快照。
     */
    fun requestMapMode(
        mode: SlLink.MapModeType,
        enabled: Boolean,
        mapKind: Int = 0,
        dstId: UByte = 0x10u,
        onPrepared: (Int) -> Unit = {}
    ): Boolean {
        val request = SlLink.MapModeRequest.newBuilder()
            .setMode(mode)
            .setEnabled(enabled)
            .setMapKind(mapKind)
            .build()
        val frameData = slLinkManager.requestMapMode(request.toByteArray(), dstId)
        onPrepared(ChannelRouting.seq(frameData))
        return sendData(frameData)
    }

    suspend fun requestMapModeAndAwait(
        mode: SlLink.MapModeType,
        enabled: Boolean,
        mapKind: Int = 0,
        timeoutMs: Long,
    ): MapModeResponsePayload = awaitMapMode(
        MapModeStream.responses,
        getConnectionStateFlow(), timeoutMs,
    ) { prepared -> requestMapMode(mode, enabled, mapKind, onPrepared = prepared) }

    /**
     * 停止当前建图模式（0x0512 enabled=false）。
     * 板端收到后负责停止/kill Super-LIO 建图节点及其关联进程。
     */
    fun stopMappingMode(dstId: UByte = 0x10u): Boolean {
        return requestMapMode(
            mode = SlLink.MapModeType.MAP_MODE_MAPPING,
            enabled = false,
            mapKind = 0,
            dstId = dstId
        )
    }

    /**
     * 擦除地图点云（清除障碍物）
     */
    fun sendMapEditClearRegion(
        editId: String,
        mapId: String? = null,
        points: List<Pair<Float, Float>>,
        dstId: UByte = 0x10u
    ): Boolean {
        val normalizedEditId = editId.ifBlank { System.currentTimeMillis().toString() }
        val regionId = "erase_region_$normalizedEditId"
        val polygonRegion = SlLink.PolygonRegion.newBuilder()
            .setRegionId(regionId)
            .setName(regionId)
            .setRegionType(SlLink.RegionType.REGION_TYPE_ERASE)
            .setEnabled(true)
            .setClosed(true)
            .setPriority(10)

        for (point in points) {
            polygonRegion.addPoints(
                SlLink.PolygonPoint.newBuilder().setX(point.first).setY(point.second)
            )
        }
        val cmd = MapEditCommand.newBuilder()
            .setEditId("edit_$normalizedEditId")
            .setMapId(mapId ?: "")
            .setOperation(SlLink.MapEditOperation.MAP_EDIT_OP_UPSERT_ERASE_REGION)
            .setRegionName(regionId)
            .setRegion(
                polygonRegion.build()
            )
            .build()

        // 通过你的 SL-LinkA 发送接口发出去：MSG_ID_MAP_EDIT_COMMAND (0x0509)
        val data = slLinkManager.sendMapEditCommand(cmd.toByteArray(), dstId)
        return sendData(data)
    }

    /**
     * 添加工作区
     */
    fun sendMapEditAddWorkspace(
        editId: String,
        areaCode: String,
        regionId: String? = null,
        mapId: String? = null,
        points: List<Pair<Float, Float>>,
        startPose: Pair<Float, Float>? = null,
        endPose: Pair<Float, Float>? = null,
        globalDirection: String = "X",
        dstId: UByte = 0x10u
    ): Boolean {
        val time = secondsElapsedToday()
        val normalizedAreaCode = areaCode.ifBlank { "wr_$time" }
        val normalizedRegionId = regionId?.takeIf { it.isNotBlank() } ?: "work_region_$time"
        val cmd = buildWorkspaceUpsertCommand(
            editId = editId.ifBlank { "edit_$time" },
            mapId = mapId.orEmpty(),
            regionId = normalizedRegionId,
            areaCode = normalizedAreaCode,
            points = points,
            startPose = startPose,
            endPose = endPose,
            globalDirection = globalDirection
        )


        // 通过你的 SL-LinkA 发送接口发出去：MSG_ID_MAP_EDIT_COMMAND (0x0509)
        val data = slLinkManager.sendMapEditCommand(cmd.toByteArray(), dstId)
        return sendData(data)
    }

    /**
     * 删除工作区
     */
    private fun secondsElapsedToday(): Long {
//        val calendar = Calendar.getInstance()
//        return calendar.get(Calendar.HOUR_OF_DAY) * 3600L +
//            calendar.get(Calendar.MINUTE) * 60L +
//            calendar.get(Calendar.SECOND)
        val now = LocalTime.now()
        return now.toSecondOfDay().toLong()
    }

    fun sendMapEditDeleteWorkspace(
        mapId: String?,
        regionId: String,
        dstId: UByte = 0x10u
    ): Boolean {
        val time = secondsElapsedToday()
        val del = buildDeleteRegionCommand(
            editId = "edit_$time",
            mapId = mapId.orEmpty(),
            regionId = regionId,
            regionType = SlLink.RegionType.REGION_TYPE_WORK
        )

        val data = slLinkManager.sendMapEditCommand(del.toByteArray(), dstId)
        return sendData(data)
    }

    /**
     * 添加禁区
     */
    fun sendMapEditAddObstacle(
        editId: String,
        regionId: String? = null,
        mapId: String? = null,
        points: List<Pair<Float, Float>>,
        dstId: UByte = 0x10u
    ): Boolean {
        val time = secondsElapsedToday()
        val normalizedRegionId = regionId?.takeIf { it.isNotBlank() } ?: "obstacle_region_$time"
        val polygonRegion = SlLink.PolygonRegion.newBuilder()
            .setRegionId(normalizedRegionId)
            .setName(normalizedRegionId)
            .setRegionType(SlLink.RegionType.REGION_TYPE_OBSTACLE)
            .setEnabled(true)
            .setClosed(true)
            .setPriority(10)

        for (point in points) {
            polygonRegion.addPoints(
                SlLink.PolygonPoint.newBuilder().setX(point.first).setY(point.second)
            )
        }
        val cmd = MapEditCommand.newBuilder()
            .setEditId(editId.ifBlank { "edit_$time" })
            .setMapId(mapId ?: "")
            .setOperation(SlLink.MapEditOperation.MAP_EDIT_OP_UPSERT_OBSTACLE_REGION)
            .setRegionName(normalizedRegionId)
            .setRegion(
                polygonRegion.build()
            )
            .build()


        // 通过你的 SL-LinkA 发送接口发出去：MSG_ID_MAP_EDIT_COMMAND (0x0509)
        val data = slLinkManager.sendMapEditCommand(cmd.toByteArray(), dstId)
        return sendData(data)
    }

    /**
     * 删除禁区
     */
    fun sendMapEditDeleteObstacle(
        editId: String,
        regionId: String,
        mapId: String? = null,
        dstId: UByte = 0x10u
    ): Boolean {
        val command = buildDeleteRegionCommand(
            editId = editId,
            mapId = mapId.orEmpty(),
            regionId = regionId,
            regionType = SlLink.RegionType.REGION_TYPE_OBSTACLE
        )
        val data = slLinkManager.sendMapEditCommand(command.toByteArray(), dstId)
        return sendData(data)
    }


    /**
     * 发送地图编辑数据
     */
    fun sendMapEditCommand(
        editId: String,
        mapId: String? = null,
        targetType: SlLink.RegionType,
        option: SlLink.MapEditOperation,
        points: List<Pair<Float, Float>>,
        dstId: UByte = 0x10u
    ): Boolean {
        val mapEditCommand = SlLink.MapEditCommand.newBuilder()
        mapEditCommand.setEditId(editId)
        mapEditCommand.setMapId(mapId ?: "")
        mapEditCommand.setRegionName(if (targetType == SlLink.RegionType.REGION_TYPE_WORK) "workspace" else "obstacle")
        mapEditCommand.setTargetRegionType(targetType)
        mapEditCommand.setOperation(option)
        val list = mutableListOf<SlLink.PolygonPoint>()
        for ((index, point) in list.withIndex()) {
            list.add(SlLink.PolygonPoint.newBuilder().setX(point.x).setY(point.y).build())
            mapEditCommand.setRegion(
                SlLink.PolygonRegion.newBuilder().setPoints(index, list[index]).build()
            )
        }

        val data = slLinkManager.sendMapEditCommand(mapEditCommand.build().toByteArray(), dstId)
        return sendData(data)
    }

    /**
     * 开始任务，请求工作区列表和预计耗时
     */
    fun requestMapMetrics(mapId: String, dstId: UByte = 0x10u): Boolean {
        val build = SlLink.MapMetricsRequest.newBuilder()
        build.setMapId(mapId)
        val frameData = slLinkManager.requestMapMetrics(build.build().toByteArray(), dstId)
        return sendData(frameData)
    }

    /**
     * 请求上次任务执行结果，可按 mapId/taskId 过滤。
     */
    fun requestTaskResult(
        mapId: String? = null,
        taskId: String? = null,
        dstId: UByte = 0x10u
    ): Boolean {
        val build = SlLink.TaskResultRequest.newBuilder()
        mapId?.takeIf { it.isNotBlank() }?.let { build.setMapId(it) }
        taskId?.takeIf { it.isNotBlank() }?.let { build.setTaskId(it) }
        val frameData = slLinkManager.requestTaskResult(build.build().toByteArray(), dstId)
        return sendData(frameData)
    }

    /** Cancellable serialized query shared by record, statistics and device screens. */
    suspend fun loadTaskExecutionHistory(
        mapId: String? = null,
        taskId: String? = null,
        startTime: Long = 0L,
        endTime: Long = 0L
    ): TaskExecutionHistoryPayload = awaitTaskHistory(
        replies = TaskSchedulerStream.taskExecutionHistory,
        connection = getConnectionStateFlow(),
        accepts = { payload ->
            matchesTaskHistoryQuery(payload, mapId.orEmpty(), taskId.orEmpty(), startTime, endTime)
        },
        reset = { TaskSchedulerStream.resetTaskExecutionHistory() },
        send = { requestTaskExecutionHistory(mapId, taskId, startTime, endTime) }
    )

    /** 查询任务执行历史；时间单位为 Unix epoch 秒，0 表示不限制。 */
    fun requestTaskExecutionHistory(
        mapId: String? = null,
        taskId: String? = null,
        startTime: Long = 0L,
        endTime: Long = 0L,
        maxChunkSize: Int = 4096,
        dstId: UByte = 0x10u
    ): Boolean {
        val request = buildTaskExecutionHistoryRequest(
            mapId = mapId,
            taskId = taskId,
            startTime = startTime,
            endTime = endTime,
            maxChunkSize = maxChunkSize
        )
        val frameData = slLinkManager.requestTaskExecutionHistory(
            request.toByteArray(),
            dstId
        )
        return sendData(frameData)
    }

    /** 精确删除某一次任务执行记录及其关联文件。 */
    fun requestTaskExecutionDelete(
        executionId: String,
        dstId: UByte = 0x10u
    ): Boolean {
        if (executionId.isBlank()) return false
        val request = buildTaskExecutionDeleteRequest(executionId)
        val frameData = slLinkManager.requestTaskExecutionDelete(request.toByteArray(), dstId)
        return sendData(frameData)
    }

    /** 按选择项清理设备侧内存缓存、临时文件和运行日志。 */
    fun requestSystemCacheClear(
        clearMemoryCache: Boolean,
        clearTemporaryFiles: Boolean,
        clearLogs: Boolean,
        dstId: UByte = 0x10u
    ): Boolean {
        val request = buildSystemCacheClearRequest(
            clearMemoryCache = clearMemoryCache,
            clearTemporaryFiles = clearTemporaryFiles,
            clearLogs = clearLogs
        ) ?: return false
        val frameData = slLinkManager.requestSystemCacheClear(request.toByteArray(), dstId)
        return sendData(frameData)
    }

    /** 查询某轮任务轨迹；时间单位为 Unix epoch 秒，0 表示不限制。 */
    fun requestTaskTrajectory(
        executionId: String? = null,
        taskId: String? = null,
        startTime: Long = 0L,
        endTime: Long = 0L,
        startIndex: Int = 0,
        maxPoints: Int = 14_400,
        sampleStep: Int = 1,
        maxChunkSize: Int = 4096,
        dstId: UByte = 0x10u
    ): Boolean {
        if (executionId.isNullOrBlank() && taskId.isNullOrBlank()) return false
        val request = buildTaskTrajectoryRequest(
            executionId = executionId,
            taskId = taskId,
            startTime = startTime,
            endTime = endTime,
            startIndex = startIndex,
            maxPoints = maxPoints,
            sampleStep = sampleStep,
            maxChunkSize = maxChunkSize
        )
        val frameData = slLinkManager.requestTaskTrajectory(request.toByteArray(), dstId)
        return sendData(frameData)
    }

    /**
     * 清除地图缓存和雷达图缓存
     */
    fun requestLiveMapCacheClear(dstId: UByte = 0x10u): Boolean {
        val liveMapPayload = SlLink.LiveMapCacheClearRequest.newBuilder().build().toByteArray()
        val liveMapFrameData = slLinkManager.requestLiveMapCacheClear(liveMapPayload, dstId)
        val liveMapSent = sendData(liveMapFrameData)
        val radarMapSent = requestRadarMapCacheClear(dstId)
        return liveMapSent
    }

    fun requestRadarMapCacheClear(dstId: UByte = 0x10u): Boolean {
        val payload = SlLink.RadarMapCacheClearRequest.newBuilder().build().toByteArray()
        val frameData = slLinkManager.requestRadarMapCacheClear(payload, dstId)
        return sendData(frameData)
    }

    /**
     * 按 map_id 将本地保存地图导入雷达（先清雷达地图缓存，导入后进入建图模式）
     */
    fun requestMapImportToRadar(mapId: String, dstId: UByte = 0x10u): Boolean {
        val payload = SlLink.MapImportToRadarRequest.newBuilder()
            .setMapId(mapId)
            .build()
            .toByteArray()
        val frameData = slLinkManager.requestMapImportToRadar(payload, dstId)
        return sendData(frameData)
    }

    /**
     * 发送地图对齐偏航角。
     *
     * [rotationDeg] 是 Step2 当前显示使用的最终对齐角，调用方应保证已经合并后端的
     * alignmentYawDeg 与 rotationAlignmentDeltaDeg，避免在协议层再次叠加。
     */
    fun sendMapAlignment(mapId: String, rotationDeg: Float, dstId: UByte = 0x10u): Boolean {
        LogUtils.d("MapAlignment_Debug: TcpManager.sendMapAlignment 开始组包, mapId=$mapId, rotationDeg=$rotationDeg")
        val builder = SlLink.MapAlignmentRequest.newBuilder()
            .setMapId(mapId)
            .setRotationDeg(rotationDeg)
        val frameData = slLinkManager.requestMapAlignment(builder.build().toByteArray(), dstId)
        val success = sendData(frameData)
        LogUtils.d("MapAlignment_Debug: TcpManager.sendMapAlignment 物理发包结果=$success")
        return success
    }

    /** 查询雷达系统状态。 */
    fun requestRadarSystemStatus(dstId: UByte = 0x10u): Boolean {
        val payload = SlLink.RadarSystemStatusRequest.newBuilder().build().toByteArray()
        val frameData = slLinkManager.requestRadarSystemStatus(payload, dstId)
        return sendData(frameData)
    }

    /** 请求将当前地图同步到雷达。 */
    fun requestRadarMapSync(dstId: UByte = 0x10u): Boolean {
        val payload = SlLink.RadarMapSyncRequest.newBuilder().build().toByteArray()
        val frameData = slLinkManager.requestRadarMapSync(payload, dstId)
        return sendData(frameData)
    }

    /** 请求雷达执行重定位，并携带 ROS map 坐标系中的初始位姿。 */
    fun requestRadarRelocalization(
        mapId: String,
        mapRevision: String,
        xMeters: Float,
        yMeters: Float,
        headingDegrees: Float,
        dstId: UByte = 0x10u,
        positionVariance: Float = 0.25f,
        yawVariance: Float = 0.06853892f
    ): Boolean {
        val normalizedMapId = mapId.trim()
        val normalizedMapRevision = mapRevision.trim().lowercase()
        if (normalizedMapId.isEmpty() || !normalizedMapRevision.matches(Regex("[0-9a-f]{64}"))) {
            LogUtils.w("拒绝发送缺少有效 map_id/map_revision 的重定位请求")
            return false
        }
        val initialPose = SlLink.Pose2D.newBuilder()
            .setX(xMeters)
            .setY(yMeters)
            .setHeadingDeg(headingDegrees)
            .build()
        val covariance = SlLink.LocalizationCovariance.newBuilder()
            .setValid(true)
            .setXVariance(positionVariance)
            .setYVariance(positionVariance)
            .setYawVariance(yawVariance)
            .build()
        val payload = SlLink.RadarRelocalizationRequest.newBuilder()
            .setMapId(normalizedMapId)
            .setMapRevision(normalizedMapRevision)
            .setInitialPoseAvailable(true)
            .setInitialPose(initialPose)
            .setInitialPoseCovariance(covariance)
            .build()
            .toByteArray()
        val frameData = slLinkManager.requestRadarRelocalization(payload, dstId)
        return sendData(frameData)
    }

    /** 查询雷达重定位执行状态。 */
    fun requestRadarRelocalizationStatus(dstId: UByte = 0x10u): Boolean {
        val payload = SlLink.RadarRelocalizationStatusRequest.newBuilder().build().toByteArray()
        val frameData = slLinkManager.requestRadarRelocalizationStatus(payload, dstId)
        return sendData(frameData)
    }

    fun requestMapPreview(mapId: String? = null, dstId: UByte = 0x10u): Boolean {
        val payload = mapId?.let {
            SlLink.MapPreviewRequest.newBuilder()
                .setMapId(it)
                .setIncludeOverlay(true)
                .build()
                .toByteArray()
        } ?: byteArrayOf()

        val frameData = slLinkManager.requestMapPreview(payload, dstId)

        return sendData(frameData)
    }

    /** 空 mapId 查询当前地图；只请求区域，Step2–4 的图片仍取会话缓存。 */
    fun requestMapRegionPoints(mapId: String? = null, dstId: UByte = 0x10u): Boolean {
        val payload = SlLink.MapRegionPointRequest.newBuilder().setMapId(mapId.orEmpty()).build()
        return sendData(slLinkManager.requestMapRegionPoints(payload.toByteArray(), dstId))
    }

    /**
     * 请求立即执行路径规划
     */
    fun requestPathPlan(
        mapId: String? = null,
        taskId: String? = null,
        maxChunkSize: Int = 2048,
        dstId: UByte = 0x10u,
        returnPathChunks: Boolean = true,
        requestId: String? = null
    ): Boolean {
        // 旧调用默认仍返回路径分片；Step4 对比弹窗关闭分片，并用 requestId 隔离重试响应。
        val request = buildPathPlanRequest(mapId, taskId, maxChunkSize, returnPathChunks, requestId)
        val frameData = slLinkManager.requestPathPlan(request.toByteArray(), dstId)
        return sendData(frameData)
    }

    /**
     * 任务显示规划路径（首页任务专用）
     */
    fun requestTaskPathPlan(taskId: String, mapId: String? = null, dstId: UByte = 0x10u): Boolean {
        return requestPathPlan(mapId = mapId, taskId = taskId, dstId = dstId)
    }

    /** 0x0505 只返回路径点；空任务不关联配置，空地图使用 LIVE_MAP。等待方须提前持有 requestId。 */
    fun requestPathPointPlan(
        taskId: String = "",
        maxChunkSize: Int = 4096,
        dstId: UByte = 0x10u,
        requestId: String = UUID.randomUUID().toString(),
        mapId: String? = null,
        forceReplan: Boolean = false,
        drawingDraftId: String = "",
        drawingDraftVersion: Int = 0,
        readOnly: Boolean = false
    ): Boolean {
        val payload = buildPathPointPlanRequest(
            taskId,
            maxChunkSize,
            requestId,
            mapId,
            forceReplan,
            drawingDraftId,
            drawingDraftVersion,
            readOnly
        ).toByteArray()
        val frameData = slLinkManager.requestPathPointPlan(payload, dstId)
        return sendData(frameData) {
            LogUtils.d("PlanTiming requestId=$requestId stage=request_written mono_ns=${System.nanoTime()}")
        }
    }

    /**
     * 请求保存地图
     */
    fun requestSaveMap(mapId: String, mapName: String, dstId: UByte = 0x10u,
        drawingDraftId: String = "", drawingDraftVersion: Int = 0, requestId: String = ""): Boolean {
        val builder = SlLink.MapSaveRequest.newBuilder()
        builder.setMapId(mapId).setMapName(mapName)
        builder.setDrawingDraftId(drawingDraftId).setDrawingDraftVersion(drawingDraftVersion).setRequestId(requestId)
        val frameData = slLinkManager.requestMapSave(builder.build().toByteArray(), dstId)
        return sendData(frameData)
    }

    /**
     * 删除已保存的地图,根据mapId
     */
    fun requestDeleteMap(mapId: String, dstId: UByte = 0x10u): Boolean {
        val builder = SlLink.MapDeleteRequest.newBuilder()
        builder.setMapId(mapId)
        val frameData = slLinkManager.requestMapDelete(builder.build().toByteArray(), dstId)
        return sendData(frameData)
    }

    /**
     * 请求任务地图列表
     */
    fun requestMapCatalog(dstId: UByte = 0x10u): Boolean {
        val frameData = slLinkManager.requestMapCatalog(byteArrayOf(), dstId)
        return sendData(frameData)
    }

    /**
     * 发送任务配置
     */
    fun requestTaskConfig(
        taskId: String? = "",
        taskName: String,
        mapId: String,
        regionRepeats: List<TaskRegionRepeatConfig> = emptyList(),
        obstacles: List<TaskObstacleRegionConfig> = emptyList(),
        dstId: UByte = 0x10u
    ): Boolean {
        if (taskName.isBlank()) return false
        val policy = com.sinelynx.grindingrobot.core.model.state.DrawingTaskPolicy
        val layer = policy.layer(mapId)
        val taskConfig = buildTaskConfig(taskId, taskName, mapId, regionRepeats, obstacles).toBuilder()
            .setExpectedDrawingLayerVersion(layer?.version ?: 0)
            .setSkipStaleDrawingLayer(layer?.stale == true && policy.allows(taskId.orEmpty(), mapId, layer.version)).build()
        val serializedObstacles = taskConfig.obstacleRegionsList.joinToString(
            prefix = "[",
            postfix = "]"
        ) { region ->
            val points = region.pointsList.joinToString(
                prefix = "[",
                postfix = "]"
            ) { point -> "(${point.x},${point.y})" }
            "{regionId=${region.regionId}, points=$points}"
        }
        LogUtils.d(
            "StartGrindingObstacleWire",
            "taskId=${taskConfig.taskId} mapId=${taskConfig.mapId} " +
                "obstacleCount=${taskConfig.obstacleRegionsCount} obstacles=$serializedObstacles"
        )
        val frameData = slLinkManager.requestTaskConfig(taskConfig.toByteArray(), dstId)
        return sendData(frameData)
    }

    /**
     * 发送任务控制指令（序列化 [sl_link.SlLink.TaskCommand]）
     */
    fun sendTaskCommand(
        taskType: SlLink.TaskCommandType,
        taskId: String? = "",
        dstId: UByte = 0x10u
    ): Boolean {
        val frameData = taskCommandFrame(taskType, taskId.orEmpty(), dstId)
        val tracker = slLinkManager.taskCommandReplies
        val ticket = tracker.register(frameData, taskId.orEmpty())
        val sent = sendData(frameData)
        if (!sent) tracker.remove(ticket)
        else scope.launch {
            try { withTimeoutOrNull(5_000L) { ticket.reply.await() } }
            finally { tracker.remove(ticket) }
        }
        return sent
    }

    private fun taskCommandFrame(taskType: SlLink.TaskCommandType, taskId: String, dstId: UByte): ByteArray =
        slLinkManager.requestTaskCommand(
            SlLink.TaskCommand.newBuilder().setCommand(taskType).setTaskId(taskId).build().toByteArray(), dstId
        )

    private fun resetCommandReplies(controlChannel: Boolean? = null) {
        slLinkManager.taskCommandReplies.resetConnection(controlChannel)
        if (controlChannel != false) {
            slLinkManager.emergencyStopReplies.resetConnection()
            slLinkManager.emergencyReleaseReplies.resetConnection()
        }
        if (controlChannel != true) {
            slLinkManager.taskRuntimeReplies.resetConnection()
            slLinkManager.mapProcessReplies.resetConnection()
        }
    }

    suspend fun executeTaskCommand(
        taskType: SlLink.TaskCommandType,
        taskId: String,
        timeoutMs: Long = 5_000L,
        dstId: UByte = 0x10u
    ): DeviceCommandResult = executeConfirmedCommand(
        taskCommandFrame(taskType, taskId, dstId), slLinkManager.taskCommandReplies,
        taskId, taskType.name, timeoutMs
    )

    private suspend fun executeConfirmedCommand(
        frame: ByteArray, tracker: CommandReplyTracker, taskId: String, action: String, timeoutMs: Long
    ): DeviceCommandResult {
        val ticket = tracker.register(frame, taskId)
        try {
            LogUtils.i("TaskControl", "send action=$action seq=${ticket.seq} taskId=$taskId")
            if (!sendData(frame, onWritten = {
                    LogUtils.i("TaskControl", "socket written action=$action seq=${ticket.seq} taskId=$taskId")
                })) {
                LogUtils.w("TaskControl", "send failed action=$action seq=${ticket.seq}")
                return DeviceCommandResult.SendFailed
            }
            val response = withTimeoutOrNull(timeoutMs) { ticket.reply.await() }
            return when {
                response == null -> {
                    LogUtils.w("TaskControl", "timeout action=$action seq=${ticket.seq} taskId=$taskId")
                    DeviceCommandResult.TimedOut
                }
                response.resultValue == SlLink.ResultCode.RESULT_SUCCESS_VALUE -> DeviceCommandResult.Confirmed(response.message, response.runtimeSettings)
                else -> DeviceCommandResult.Rejected(response.message)
            }
        } finally {
            tracker.remove(ticket)
        }
    }

    /**
     * 发送机器人控制命令
     * @param remoteX x方向坐标
     * @param remoteY y方向坐标
     * @param speed 速度
     * @param steeringSpeed 转向速度（正常速度百分比）
     * @param maxSpeedMps 本次控制指令的最大直行速度（m/s），0 保持旧版行为
     */
    fun sendRobotControlCommand(
        remoteX: Float,
        remoteY: Float,
        speed: Float,
        steeringSpeed: Float,
        maxSpeedMps: Float = 0f
    ): Boolean {
        val command = buildRobotControlCommand(remoteX, remoteY, speed, maxSpeedMps)
        val data = slLinkManager.sendControlCommand(command.toByteArray())
        return tcpService.sendManualData(data, speed <= 0f || (remoteX == 0f && remoteY == 0f))
    }

    /** Independent manual axes; gain and wheel envelope apply only to this command. */
    fun sendManualDriveCommand(
        remoteX: Float,
        remoteY: Float,
        speedRatio: Float,
        maxSpeedMps: Float,
        maxTurnSpeedRatio: Float,
    ): Boolean {
        val command = buildRobotControlCommand(remoteX, remoteY, speedRatio,
            maxSpeedMps, maxTurnSpeedRatio)
        return tcpService.sendManualData(slLinkManager.sendControlCommand(command.toByteArray()),
            speedRatio <= 0f || (remoteX == 0f && remoteY == 0f))
    }

    /**
     * 发送紧急停止命令
     */
    fun sendEmergencyStop(dstId: UByte = 0x10u): Boolean {
        val estopOnCmd = buildEmergencyStopCommand(enabled = true)

        val frameData = slLinkManager.sendControlCommand(estopOnCmd.toByteArray(), dstId)
        return sendData(frameData)
    }

    suspend fun executeEmergencyStop(timeoutMs: Long = 5_000L, dstId: UByte = 0x10u): DeviceCommandResult {
        val command = buildEmergencyStopCommand(enabled = true)
        return executeConfirmedCommand(
            slLinkManager.sendControlCommand(command.toByteArray(), dstId),
            slLinkManager.emergencyStopReplies, "", "EMERGENCY_STOP", timeoutMs
        )
    }

    suspend fun executeEmergencyRelease(timeoutMs: Long = 10_000L, dstId: UByte = 0x10u): DeviceCommandResult =
        executeConfirmedCommand(
            slLinkManager.sendControlCommand(buildEmergencyStopCommand(enabled = false).toByteArray(), dstId),
            slLinkManager.emergencyReleaseReplies, "", "EMERGENCY_RELEASE", timeoutMs
        )

    /** Null setpoints query capabilities; updates are task-scoped and never write defaults. */
    suspend fun executeTaskRuntimeSettings(
        taskId: String,
        runSpeed: Float? = null,
        discSpeedRpm: Int? = null,
        dstId: UByte = 0x10u,
        discUturnSpeedRatio: Float? = null,
        pillarLowSpeedRpm: Int? = null
    ): DeviceCommandResult {
        val request = SlLink.TaskRuntimeSettingsRequest.newBuilder().setTaskId(taskId)
        runSpeed?.let { request.setRunSpeed(it) }
        discSpeedRpm?.let { request.setDiscSpeedRpm(it) }
        discUturnSpeedRatio?.let { request.setDiscUturnSpeedRatio(it) }
        pillarLowSpeedRpm?.let { request.setPillarLowSpeedRpm(it) }
        return executeConfirmedCommand(
            sl_link.SlMessageBuilder.buildTaskRuntimeSettingsRequestRaw(request.build().toByteArray(), dstId),
            slLinkManager.taskRuntimeReplies, taskId, "TASK_RUNTIME_SETTINGS", 5_000L
        )
    }

    /**
     * 请求视频流
     */
    fun requestVideoStreamInfo(dstId: UByte = 0x10u): Boolean {
        val frameData = slLinkManager.requestVideoStreamInfo(byteArrayOf(), dstId)
        return sendData(frameData)
    }

    /**
     * 读取参数设置
     * @param readChassis 是否读取底盘参数
     * @param readMap 是否读取地图参数
     */
    fun requestSettingRead(
        readChassis: Boolean?,
        readMap: Boolean?,
        readRpp: Boolean? = null,
        dstId: UByte = 0x10u
    ): Boolean {
        LogUtils.d("请求参数设置")
        val builder = SlLink.SettingsReadRequest.newBuilder()
        readChassis?.let {
            builder.setReadChassis(it)
        }
        readMap?.let {
            builder.setReadMap(it)
        }
        readRpp?.let {
            builder.setReadRpp(it)
        }
        val frameData = slLinkManager.requestSettingRead(builder.build().toByteArray(), dstId)
        return sendData(frameData)
    }

    /** Confirm a map recipe without actuating the chassis; old firmware cannot silently accept it. */
    suspend fun executeMapProcessWrite(process: SlLink.MapProcessSettings, mapId: String?, regionId: String): DeviceCommandResult {
        val request = buildMapProcessWriteRequest(process, mapId, regionId)
        return executeConfirmedCommand(
            slLinkManager.requestSettingWrite(request.toByteArray(), 0x10u),
            slLinkManager.mapProcessReplies, "", "SAVE_MAP_PROCESS", 10_000L
        )
    }

    /** Disc edits must not overwrite the persisted task speed with proto3's absent-field zero. */
    fun requestDiscSettingsWrite(speedRpm: Int, enabled: Boolean, dstId: UByte = 0x10u): Boolean {
        val settings = buildDiscSettingsUpdate(appState.chassisSettings.value, speedRpm, enabled)
        if (settings == null) {
            requestSettingRead(readChassis = true, readMap = null, dstId = dstId)
            return false
        }
        return requestSettingWrite(chassisSettings = settings, dstId = dstId)
    }

    fun requestTurnRatioSettingsWrite(ratio: Float, dstId: UByte = 0x10u): Boolean {
        val settings = buildTurnRatioSettingsUpdate(appState.chassisSettings.value, ratio)
        if (settings == null) {
            requestSettingRead(readChassis = true, readMap = null, dstId = dstId)
            return false
        }
        return requestSettingWrite(chassisSettings = settings, dstId = dstId)
    }

    /** Chassis writes replace all scalar fields. Use the dedicated snapshot helpers for partial edits. */
    fun requestSettingWrite(
        chassisSettings: SlLink.ChassisSettings? = null,
        mapSettings: SlLink.MapSettings? = null,
        rppSettings: SlLink.RppSettings? = null,
        applyRppTemporarily: Boolean = false,
        saveRppDefault: Boolean = false,
        rppFieldMask: Long = 0L,
        dstId: UByte = 0x10u
    ): Boolean {
        val request = SlLink.SettingsWriteRequest.newBuilder()
        chassisSettings?.let { request.setChassis(it) }
        mapSettings?.let { request.setMap(it) }
        rppSettings?.let { request.setRpp(it) }
        if (applyRppTemporarily) request.setApplyRppTemporarily(true)
        if (saveRppDefault) request.setSaveRppDefault(true)
        if (rppFieldMask != 0L) request.setRppFieldMask(rppFieldMask)
        val serializedData = request.build().toByteArray()
        val frameData = slLinkManager.requestSettingWrite(serializedData, dstId)
        return sendData(frameData)
    }

    /**
     * 构建WiFi配置数据
     * 用于通过蓝牙发送WiFi配置
     *
     * @param ssid WiFi名称
     * @param password WiFi密码
     * @return 构建的数据包
     * @author Dreamj
     */
    fun buildWifiConfigData(ssid: String, password: String): ByteArray {
        return slLinkManager.sendWifiConfig(ssid, password)
    }

    /**
     * 获取链路质量统计
     *
     * @author Dreamj
     */
    fun logLinkStats() {
        slLinkManager.logLinkStats()
    }

}

internal fun buildRobotControlCommand(
    remoteX: Float,
    remoteY: Float,
    speed: Float,
    maxSpeedMps: Float = 0f,
    maxTurnSpeedRatio: Float = 0f,
): SlLink.ControlCommand = SlLink.ControlCommand.newBuilder()
    .setManualDrive(
        SlLink.ManualDriveControl.newBuilder()
            .setRemoteX(remoteX)
            .setRemoteY(remoteY)
            .setSpeedRatio(speed)
            .setMaxSpeedMps(maxSpeedMps)
            .setMaxTurnSpeedRatio(maxTurnSpeedRatio)
    )
    .build()

/** 不指定端点或方向时保留设备默认值；请求 ID 在发送前生成，不能从返回的任务 ID 推断本轮结果。 */
internal fun buildPathPointPlanRequest(
    taskId: String = "",
    maxChunkSize: Int = 4096,
    requestId: String = UUID.randomUUID().toString(),
    mapId: String? = null,
    forceReplan: Boolean = false,
    drawingDraftId: String = "",
    drawingDraftVersion: Int = 0,
    readOnly: Boolean = false
): SlLink.PathPointPlanRequest = SlLink.PathPointPlanRequest.newBuilder()
    .setTaskId(taskId)
    .setMaxChunkSize(maxChunkSize.coerceIn(256, 4096))
    .setRequestId(requestId)
    .setMapId(mapId.orEmpty())
    .setForceReplan(forceReplan)
    .setDrawingDraftId(drawingDraftId)
    .setDrawingDraftVersion(drawingDraftVersion)
    .setReadOnly(readOnly)
    .build()

/** 抽出纯构造函数以验证默认协议兼容性；测试预览不设置 forceReplan，也不下发任务执行指令。 */
internal fun buildPathPlanRequest(
    mapId: String? = null,
    taskId: String? = null,
    maxChunkSize: Int = 2048,
    returnPathChunks: Boolean = true,
    requestId: String? = null
): SlLink.PathPlanRequest = SlLink.PathPlanRequest.newBuilder()
    .setReturnPathChunks(returnPathChunks)
    .setMaxChunkSize(maxChunkSize.coerceAtLeast(1))
    .apply {
        if (!mapId.isNullOrEmpty()) setMapId(mapId)
        if (!taskId.isNullOrEmpty()) setTaskId(taskId)
        if (requestId != null) setRequestId(requestId)
    }.build()
