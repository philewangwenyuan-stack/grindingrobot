package com.sinelynx.grindingrobot.feature.main.viewmodel

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.provider.MediaStore
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.sinelynx.grindingrobot.core.tcp.TcpManager
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import sl_link.SlLink.LogArchiveEntry
import sl_link.SlLink.LogArchiveOperation
import sl_link.SlLink.LogArchiveRequest
import sl_link.SlLink.LogArchiveResponse
import sl_link.SlLink.ResultCode

internal data class LogArchiveState(
    val start: LocalDate? = null,
    val end: LocalDate? = null,
    val entries: List<LogArchiveEntry> = emptyList(),
    val active: List<LogArchiveEntry> = emptyList(),
    val selected: Set<String> = emptySet(),
    val usedBytes: Long = 0,
    val archiveCount: Int = 0,
    val retentionBytes: Long = 0,
    val retentionCount: Int = 0,
    val loading: Boolean = false,
    val downloading: Boolean = false,
    val status: String? = null,
    val progress: Float? = null,
    val canRetry: Boolean = false
)

@HiltViewModel
class LogArchiveViewModel @Inject constructor(
    @ApplicationContext context: Context,
    private val tcp: TcpManager
) : ViewModel() {
    private val _state = MutableStateFlow(LogArchiveState())
    internal val state = _state.asStateFlow()
    private val storage = LogArchiveStorage(context)
    private var loadJob: Job? = null
    private var downloadJob: Job? = null
    private var listedEndpoint: String? = null
    @Volatile private var retryEntries = emptyList<LogArchiveEntry>()

    internal fun setDate(start: Boolean, date: LocalDate) {
        _state.update { if (start) it.copy(start = date) else it.copy(end = date) }
    }

    internal fun reset() {
        _state.update { it.copy(start = null, end = null) }
        refresh()
    }

    internal fun refresh() {
        val filter = _state.value
        if (filter.start != null && filter.end != null && filter.end < filter.start) {
            _state.update { it.copy(status = "结束日期不能早于开始日期") }
            return
        }
        loadJob?.cancel()
        listedEndpoint = null
        retryEntries = emptyList()
        _state.update { it.copy(loading = true, entries = emptyList(), active = emptyList(),
            selected = emptySet(), status = null, canRetry = false) }
        loadJob = viewModelScope.launch {
            try {
                val endpoint = tcp.logArchiveEndpoint() ?: throw IOException("请先连接设备")
                val zone = ZoneId.systemDefault()
                val start = filter.start?.atStartOfDay(zone)?.toInstant()?.toEpochMilli() ?: 0
                val end = filter.end?.plusDays(1)?.atStartOfDay(zone)?.toInstant()?.toEpochMilli() ?: 0
                val entries = linkedMapOf<String, LogArchiveEntry>()
                var offset = 0
                var reply: LogArchiveResponse
                do {
                    reply = tcp.requestLogArchive(endpoint, LogArchiveRequest.newBuilder()
                        .setOperation(LogArchiveOperation.LOG_ARCHIVE_LIST)
                        .setStartMs(start).setEndMs(end).setPageOffset(offset))
                    reply.requireSuccess()
                    reply.entriesList.forEach { entries[it.archiveId] = it }
                    val next = reply.nextPageOffset
                    if (next != 0 && (next <= offset || next > 10_000)) throw IOException("设备返回的归档页无效")
                    offset = next
                } while (offset != 0)
                listedEndpoint = endpoint
                _state.update { it.copy(loading = false, entries = entries.values.toList(),
                    active = reply.activeEntriesList, usedBytes = reply.usedBytes,
                    archiveCount = reply.archiveCount, retentionBytes = reply.retentionBytes,
                    retentionCount = reply.retentionCount) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(loading = false, status = "无法读取日志：${e.message}") }
            }
        }
    }

    internal fun toggle(id: String) {
        _state.update { it.copy(selected = if (id in it.selected) it.selected - id else it.selected + id) }
    }

    internal fun toggleAll() {
        _state.update { value ->
            val ids = value.entries.map { it.archiveId }.toSet()
            value.copy(selected = if (value.selected == ids) emptySet() else ids)
        }
    }

    internal fun downloadSelected() = download(state.value.entries.filter { it.archiveId in state.value.selected })

    internal fun retry() = download(retryEntries)

    internal fun cancelDownload() {
        downloadJob?.cancel()
    }

    internal fun download(entries: List<LogArchiveEntry>) {
        if (entries.isEmpty() || downloadJob?.isActive == true) return
        val endpoint = listedEndpoint
        if (endpoint == null || endpoint != tcp.logArchiveEndpoint()) {
            _state.update { it.copy(status = "设备已切换，请重新加载归档") }
            return
        }
        _state.update { it.copy(downloading = true, canRetry = false, progress = null) }
        downloadJob = viewModelScope.launch(Dispatchers.IO) {
            val remaining = entries.toMutableList()
            val failed = mutableListOf<LogArchiveEntry>()
            var lastError = ""
            var completed = 0
            try {
                storage.prune()
                for ((index, entry) in entries.withIndex()) {
                    val label = "${index + 1}/${entries.size}  ${entry.name}"
                    _state.update { it.copy(status = "$label  正在打包", progress = null) }
                    try {
                        downloadOne(endpoint, entry, label)
                        completed++
                        _state.update { it.copy(selected = it.selected - entry.archiveId) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failed += entry
                        lastError = e.message.orEmpty()
                    }
                    remaining.remove(entry)
                    if (!tcp.isConnected() || tcp.logArchiveEndpoint() != endpoint) break
                }
                val retry = failed + remaining
                retryEntries = retry
                _state.update { it.copy(status = if (retry.isEmpty()) "已下载 $completed 份"
                    else "已下载 $completed 份，${retry.size} 份待重试。$lastError",
                    canRetry = retry.isNotEmpty()) }
            } catch (e: CancellationException) {
                retryEntries = failed + remaining
                _state.update { it.copy(status = "下载已暂停，已接收的分块会保留",
                    canRetry = retryEntries.isNotEmpty()) }
                throw e
            } catch (e: Exception) {
                retryEntries = failed + remaining
                _state.update { it.copy(status = "无法下载：${e.message}", canRetry = retryEntries.isNotEmpty()) }
            } finally {
                _state.update { it.copy(downloading = false, progress = null) }
            }
        }
    }

    private suspend fun downloadOne(endpoint: String, entry: LogArchiveEntry, label: String) {
        storage.requirePermission()
        val previous = storage.ticket(endpoint, entry.archiveId)
        val export = prepare(endpoint, entry.archiveId, previous)
        val part = storage.part(export.exportId)
        if (previous != export.exportId) {
            storage.removePart(previous)
            storage.saveTicket(endpoint, entry.archiveId, export.exportId)
        }
        if (part.length() > export.sizeBytes && !part.delete()) throw IOException("无法重置下载文件")
        storage.checkSpace(export.sizeBytes, part.length())
        RandomAccessFile(part, "rw").use { file ->
            var offset = file.length()
            file.seek(offset)
            while (offset < export.sizeBytes) {
                val reply = retryConnection(endpoint, LogArchiveRequest.newBuilder()
                    .setOperation(LogArchiveOperation.LOG_ARCHIVE_READ)
                    .setArchiveId(entry.archiveId).setExportId(export.exportId).setOffset(offset))
                reply.requireSuccess()
                val data = reply.data
                if (reply.exportId != export.exportId || reply.offset != offset ||
                    data.isEmpty() || data.size().toLong() > export.sizeBytes - offset
                ) throw IOException("设备返回的分块与下载文件不一致")
                file.write(data.toByteArray())
                offset += data.size()
                val fraction = (offset.toDouble() / export.sizeBytes).toFloat()
                _state.update { it.copy(status = "$label  ${logSize(offset)} / ${logSize(export.sizeBytes)}",
                    progress = fraction) }
            }
        }
        _state.update { it.copy(status = "$label  正在校验并保存") }
        if (!storage.verify(part, export.sizeBytes, export.sha256)) {
            part.delete()
            throw IOException("ZIP 校验失败，请重新下载")
        }
        storage.publish(part, export.fileName)
        part.delete()
        storage.saveTicket(endpoint, entry.archiveId, "")
        withContext(NonCancellable) {
            try {
                tcp.requestLogArchive(endpoint, LogArchiveRequest.newBuilder()
                    .setOperation(LogArchiveOperation.LOG_ARCHIVE_RELEASE)
                    .setArchiveId(entry.archiveId).setExportId(export.exportId))
            } catch (_: IOException) {
                // The file is already saved. The board expires an unreleased export.
            }
        }
    }

    private suspend fun prepare(endpoint: String, archiveId: String, previous: String): LogArchiveResponse {
        var ticket = previous
        val deadline = SystemClock.elapsedRealtime() + 20 * 60_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            val reply = retryConnection(endpoint, LogArchiveRequest.newBuilder()
                .setOperation(LogArchiveOperation.LOG_ARCHIVE_PREPARE).setArchiveId(archiveId).setExportId(ticket))
            if (reply.result != ResultCode.RESULT_BUSY) {
                reply.requireSuccess()
                if (!LogArchiveStorage.validTicket(reply.exportId) || reply.sizeBytes <= 0 ||
                    !Regex("[a-f0-9]{64}").matches(reply.sha256)
                ) throw IOException("设备返回的 ZIP 信息无效")
                return reply
            }
            if (LogArchiveStorage.validTicket(reply.exportId)) ticket = reply.exportId
            delay(1000)
        }
        throw IOException("设备打包超时")
    }

    private suspend fun retryConnection(endpoint: String, request: LogArchiveRequest.Builder): LogArchiveResponse {
        val deadline = SystemClock.elapsedRealtime() + 30_000L
        while (true) {
            try {
                return tcp.requestLogArchive(endpoint, request)
            } catch (e: IOException) {
                if (endpoint != tcp.logArchiveEndpoint() || SystemClock.elapsedRealtime() >= deadline) throw e
                delay(1000)
            }
        }
    }
}

internal fun logSize(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> String.format(java.util.Locale.ROOT, "%.1f GiB", bytes / 1073741824.0)
    bytes >= 1024L * 1024 -> String.format(java.util.Locale.ROOT, "%.1f MiB", bytes / 1048576.0)
    bytes >= 1024L -> String.format(java.util.Locale.ROOT, "%.1f KiB", bytes / 1024.0)
    else -> "$bytes B"
}

private fun LogArchiveResponse.requireSuccess() {
    if (result == ResultCode.RESULT_SUCCESS) return
    throw IOException(when (message) {
        "archive_expired" -> "归档已被清理"
        "export_expired" -> "导出包已过期，可重试重新打包"
        "archive_busy" -> "正在轮转日志，请稍后再试"
        "export_disk_full" -> "板端导出空间不足"
        "export_io_failed" -> "板端打包或读取失败"
        else -> message.ifBlank { "设备处理失败" }
    })
}

private class LogArchiveStorage(private val context: Context) {
    private val directory = File(context.noBackupFilesDir, "log-downloads")
    private val preferences = context.getSharedPreferences("log-downloads", Context.MODE_PRIVATE)

    fun prune() {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("无法创建下载缓存")
        val expiration = System.currentTimeMillis() - 2 * 60 * 60_000L
        directory.listFiles()?.filter { it.extension == "part" && it.lastModified() < expiration }
            ?.forEach { it.delete() }
    }

    fun ticket(endpoint: String, id: String) = preferences.getString("$endpoint/$id", "").orEmpty()

    fun saveTicket(endpoint: String, id: String, ticket: String) {
        preferences.edit().apply {
            if (ticket.isEmpty()) remove("$endpoint/$id") else putString("$endpoint/$id", ticket)
        }.apply()
    }

    fun part(ticket: String): File {
        require(validTicket(ticket))
        return File(directory, "$ticket.part")
    }

    fun removePart(ticket: String) {
        if (validTicket(ticket)) part(ticket).delete()
    }

    fun requirePermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) throw IOException("请在系统设置中允许存储权限")
    }

    fun checkSpace(total: Long, downloaded: Long) {
        // Internal storage and emulated Downloads commonly share the same physical disk.
        if (StatFs(directory.absolutePath).availableBytes - (total - downloaded) < total) {
            throw IOException("平板可用空间不足")
        }
    }

    suspend fun verify(file: File, size: Long, expected: String): Boolean {
        if (file.length() != size) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) } == expected
    }

    suspend fun publish(part: File, name: String) {
        if (!Regex("[A-Za-z0-9_-]{1,100}\\.zip").matches(name)) throw IOException("归档文件名无效")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "application/zip")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/Grinder")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("无法创建平板下载文件")
            try {
                val output = resolver.openOutputStream(uri) ?: throw IOException("无法写入平板下载目录")
                output.use { copy(part, it) }
                if (resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                        null, null) != 1
                ) throw IOException("无法完成平板文件保存")
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
        } else {
            val downloads = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Grinder")
            if (!downloads.isDirectory && !downloads.mkdirs()) throw IOException("无法创建平板下载目录")
            val temp = File.createTempFile("grinder-", ".part", downloads)
            try {
                temp.outputStream().use { copy(part, it) }
                val target = generateSequence(0) { it + 1 }.map { index ->
                    File(downloads, if (index == 0) name else "${name.removeSuffix(".zip")}-$index.zip")
                }.first { !it.exists() }
                if (!temp.renameTo(target)) throw IOException("无法完成平板文件保存")
            } finally {
                temp.delete()
            }
        }
    }

    private suspend fun copy(file: File, output: java.io.OutputStream) {
        file.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
            }
        }
    }

    companion object {
        private val ticketPattern = Regex("[a-f0-9]{32}")
        fun validTicket(value: String) = ticketPattern.matches(value)
    }
}
