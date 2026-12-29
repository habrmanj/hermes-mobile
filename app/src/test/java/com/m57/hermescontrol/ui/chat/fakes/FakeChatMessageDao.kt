package com.m57.hermescontrol.ui.chat.fakes

import com.m57.hermescontrol.data.local.ChatMessageDao
import com.m57.hermescontrol.data.local.ChatMessageEntity
import com.m57.hermescontrol.data.local.canonicalMessageOrder
import com.m57.hermescontrol.data.local.isSessionStartMarker
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentMap

/**
 * In-memory [ChatMessageDao] for use in tests.
 * Paging mirrors the DAO's numeric cursor; writes use its default order allocation methods.
 */
class FakeChatMessageDao : ChatMessageDao {
    private val ChatMessageEntity.key get() = Triple(scopeKey, sessionId, id)

    override suspend fun verifyOpen() = 1

    private val messages: ConcurrentMap<Triple<String, String, String>, ChatMessageEntity> = ConcurrentHashMap()

    private val ordering = compareBy<ChatMessageEntity> { it.sortGroup }.thenBy { it.sortOrder }.thenBy { it.id }

    private var insertionSequence = 0L

    var fullSessionReads = 0
        private set

    var beforeRead: suspend () -> Unit = {}

    override suspend fun sessionExists(
        scopeKey: String,
        sessionId: String,
    ): Boolean =
        messages.values.any {
            it.scopeKey == scopeKey && it.sessionId == sessionId
        }

    override suspend fun getMessagesForSession(
        scopeKey: String,
        sessionId: String,
    ): List<ChatMessageEntity> {
        fullSessionReads++
        beforeRead()
        return messages.values
            .filter {
                it.scopeKey == scopeKey && it.sessionId == sessionId && it.messageProvenance != "COMPRESSED_ALIAS"
            }.sortedWith(ordering)
    }

    val pageLimits = mutableListOf<Int>()

    override suspend fun getLatestMessagePage(
        scopeKey: String,
        sessionId: String,
        limit: Int,
    ): List<ChatMessageEntity> {
        pageLimits += limit
        beforeRead()
        return messages.values
            .filter {
                it.scopeKey == scopeKey && it.sessionId == sessionId && it.messageProvenance != "COMPRESSED_ALIAS"
            }.sortedWith(ordering.reversed())
            .take(limit)
    }

    override suspend fun getMessagePage(
        scopeKey: String,
        sessionId: String,
        beforeGroup: Int,
        beforeOrder: Long,
        beforeId: String,
        limit: Int,
    ): List<ChatMessageEntity> {
        pageLimits += limit
        beforeRead()
        return messages.values
            .filter {
                it.scopeKey == scopeKey && it.sessionId == sessionId && it.messageProvenance != "COMPRESSED_ALIAS" &&
                    (
                        it.sortGroup < beforeGroup ||
                            (
                                it.sortGroup == beforeGroup &&
                                    (it.sortOrder < beforeOrder || (it.sortOrder == beforeOrder && it.id < beforeId))
                            )
                    )
            }.sortedWith(ordering.reversed())
            .take(limit)
    }

    override suspend fun getMessage(
        scopeKey: String,
        sessionId: String,
        id: String,
    ): ChatMessageEntity? = messages[Triple(scopeKey, sessionId, id)]

    override suspend fun nextLocalOrder(): Long = insertionSequence + 1

    override suspend fun latestCanonicalOrder(
        scopeKey: String,
        sessionId: String,
    ): Long? =
        messages.values
            .filter {
                it.scopeKey == scopeKey && it.sessionId == sessionId && it.sortGroup == 0
            }.maxOfOrNull { it.sortOrder }

    override suspend fun insertMessage(message: ChatMessageEntity) {
        check(message.key !in messages) { "UNIQUE constraint failed: chat_messages.id (duplicate id=${message.id})" }
        insertionSequence++
        messages[message.key] = message
    }

    override suspend fun updateMessage(message: ChatMessageEntity) {
        if (message.key in messages) {
            messages[message.key] = message
        }
    }

    override suspend fun deleteCanonicalIds(
        scopeKey: String,
        sessionId: String,
        ids: List<String>,
    ) {
        ids.forEach { id -> messages.remove(Triple(scopeKey, sessionId, id)) }
    }

    override suspend fun deleteMessagesForSession(
        scopeKey: String,
        sessionId: String,
    ) {
        messages.values.removeAll { it.scopeKey == scopeKey && it.sessionId == sessionId }
    }

    override suspend fun deleteUnconfirmedMessage(
        scopeKey: String,
        sessionId: String,
        id: String,
    ) {
        if (messages[Triple(scopeKey, sessionId, id)]?.restId == null) messages.remove(Triple(scopeKey, sessionId, id))
    }

    /** Direct access for test setup — bypasses the suspend modifier. */
    fun addMessageDirect(message: ChatMessageEntity) {
        val existing = messages[message.key]
        if (existing == null) insertionSequence++
        val order =
            if (message.isSessionStartMarker()) {
                -1L
            } else {
                canonicalMessageOrder(message.restId ?: message.id, message.sessionId)
            }
        messages[message.key] =
            message.copy(
                sortGroup = if (order != null) 0 else 1,
                sortOrder = order ?: existing?.sortOrder ?: insertionSequence,
            )
    }

    /** Reset all stored messages. */
    fun clear() {
        messages.clear()
        insertionSequence = 0L
    }

    fun idsForSession(
        sessionId: String,
        scopeKey: String = TEST_OWNER.persistentKey(),
    ): Set<String> =
        messages.values.filter { it.scopeKey == scopeKey && it.sessionId == sessionId }.mapTo(mutableSetOf()) { it.id }

    /** Returns the number of stored messages. */
    fun count(): Int = messages.size
}
