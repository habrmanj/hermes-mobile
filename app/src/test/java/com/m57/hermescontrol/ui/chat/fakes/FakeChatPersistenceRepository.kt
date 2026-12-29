package com.m57.hermescontrol.ui.chat.fakes

import com.m57.hermescontrol.data.local.DataScope
import com.m57.hermescontrol.ui.chat.ChatPersistenceRepository

internal val TEST_OWNER = DataScope("local", "https://example.test", "main")

/**
 * In-memory [ChatPersistenceRepository] for tests.
 *
 * Wraps [FakeChatMessageDao] so tests can read/write messages
 * without Room or SQLCipher. Pass to [ChatViewModel]'s `repo`
 * constructor parameter in tests.
 *
 * ```
 * val fakeRepo = FakeChatPersistenceRepository()
 * fakeRepo.dao.addMessageDirect(someEntity)
 * val vm = ChatViewModel(app, startCleanup, fakeRepo)
 * ```
 */
class FakeChatPersistenceRepository(
    val dao: FakeChatMessageDao = FakeChatMessageDao(),
) : ChatPersistenceRepository(TEST_OWNER, dao),
    ChatPersistenceRepository.Factory {
    // Older VM fixtures leave AuthManager unstubbed. Keep their synthetic owner local to this fake.
    override fun forScope(owner: DataScope?): ChatPersistenceRepository =
        if (owner == null || owner == TEST_OWNER) this else ChatPersistenceRepository(owner, dao)

    /** Clear all stored messages. */
    fun clear() = dao.clear()
}
