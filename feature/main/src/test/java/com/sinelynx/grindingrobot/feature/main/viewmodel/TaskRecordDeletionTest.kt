package com.sinelynx.grindingrobot.feature.main.viewmodel

import com.sinelynx.grindingrobot.core.model.state.TaskExecutionDeletePayload
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import sl_link.SlLink

class TaskRecordDeletionTest {
    @Test fun waitsForMatchingReplyBeforeSendingNextRecord() = runBlocking {
        val replies = MutableStateFlow<TaskExecutionDeletePayload?>(reply("unrelated"))
        val sent = Channel<String>(Channel.UNLIMITED)
        val removed = mutableListOf<String>()
        val result = async {
            deleteTaskRecords(listOf("a", "b"), replies, { sent.trySend(it).isSuccess }, 2_000) {
                removed += it
            }
        }

        assertEquals("a", withTimeout(2_000) { sent.receive() })
        assertFalse(sent.tryReceive().isSuccess)
        replies.value = reply("a")
        assertEquals("b", withTimeout(2_000) { sent.receive() })
        assertEquals(listOf("a"), removed)
        replies.value = reply("b")

        assertEquals(TaskRecordDeletionResult(2, null), result.await())
        assertEquals(listOf("a", "b"), removed)
    }

    @Test fun leavesRejectedRecordAndProcessesTheRest() = runBlocking {
        val replies = MutableStateFlow<TaskExecutionDeletePayload?>(null)
        val removed = mutableListOf<String>()
        val result = deleteTaskRecords(listOf("active", "old"), replies, { id ->
            replies.value = reply(id, success = id != "active")
            true
        }, 2_000) { removed += it }

        assertEquals(TaskRecordDeletionResult(1, "当前任务正在执行，无法删除"), result)
        assertEquals(listOf("old"), removed)
    }

    @Test fun timeoutStopsTheBatchAndPreservesUnconfirmedRecords() = runBlocking {
        val replies = MutableStateFlow<TaskExecutionDeletePayload?>(null)
        val sent = mutableListOf<String>()
        val removed = mutableListOf<String>()
        val result = deleteTaskRecords(listOf("a", "b", "c"), replies, { id ->
            sent += id
            if (id == "a") replies.value = reply(id)
            true
        }, 50) { removed += it }

        assertEquals(TaskRecordDeletionResult(1, "任务记录删除请求超时", confirmationTimedOut = true), result)
        assertEquals(listOf("a", "b"), sent)
        assertEquals(listOf("a"), removed)
    }

    private fun reply(id: String, success: Boolean = true) = TaskExecutionDeletePayload(
        resultValue = if (success) SlLink.ResultCode.RESULT_SUCCESS_VALUE else SlLink.ResultCode.RESULT_BUSY_VALUE,
        isSuccess = success,
        message = "",
        executionId = id,
        taskId = "",
        mapId = "",
        deleted = success,
        executionFilesDeleted = success
    )
}
