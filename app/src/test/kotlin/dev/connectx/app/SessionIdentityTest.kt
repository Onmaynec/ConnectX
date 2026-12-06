package dev.connectx.app

import org.junit.Assert.*
import org.junit.Test

class SessionIdentityTest {
    @Test
    fun staleCompletionCannotReplaceNewSession() {
        val identity = SessionIdentity()
        val previous = identity.begin()
        assertTrue(identity.accepts(previous))
        val current = identity.begin()
        identity.finish(previous)
        assertFalse(identity.accepts(previous))
        assertTrue(identity.accepts(current))
        identity.finish(current)
        assertFalse(identity.accepts(current))
        assertFalse(identity.accepts(0L))
    }
}
