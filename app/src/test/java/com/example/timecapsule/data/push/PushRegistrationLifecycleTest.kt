package com.example.timecapsule.data.push

import com.example.timecapsule.data.session.DefaultSessionTracker
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Exercises the production lifecycle and disk record with deterministic Firebase responses. */
class PushRegistrationLifecycleTest {
    @get:Rule val temporary = TemporaryFolder()
    private val transport = Transport()
    private val tracker = DefaultSessionTracker()
    private var permitted = true

    /** Recreates the registration object as Android would after a process restart. */
    private fun open(sessions: DefaultSessionTracker = tracker) = PushRegistrationLifecycle(
        sessions, PushInstallationState(File(temporary.root, "installation")), transport, { permitted }
    )

    /** Controls asynchronous acknowledgements independently of the currently signed-in identity. */
    private class Transport : PushRegistrationTransport {
        var owner = "Alice"
        var tokenGeneration = 0
        var offline = false
        var acknowledgement = CompletableDeferred<Void?>().apply { complete(null) }
        val registrations = mutableListOf<Pair<String, String>>()
        val deletions = mutableListOf<String>()

        /** Exposes the simulated SDK credentials. */
        override fun uid() = owner

        /** Issues a different token after every successful revocation. */
        override suspend fun revokeToken() {
            if (offline) throw IOException("offline")
            tokenGeneration++
        }

        /** Returns the token active for this simulated installation. */
        override suspend fun token() = "token-$tokenGeneration"

        /** Records the actual owner and token passed to the transport. */
        override fun register(uid: String, installation: String, bindingId: String, token: String): Deferred<Void?> {
            registrations += uid to token
            return acknowledgement
        }

        /** Confirms that unregister ran under the old owner's credentials. */
        override fun unregister(uid: String, installation: String): Deferred<Void?> {
            assertEquals(owner, uid)
            deletions += uid
            if (offline) throw IOException("offline")
            return CompletableDeferred<Void?>().apply { complete(null) }
        }
    }

    /** A cold process cannot receive before auth restoration, and reuses the confirmed binding afterward. */
    @Test fun coldProcessUsesConfirmedBindingOnlyAfterAccountRestoration() = runBlocking {
        tracker.startSession("Alice")
        val first = open()
        first.refresh()
        val prior = requireNotNull(first.currentBinding())
        val restartedTracker = DefaultSessionTracker()
        val cold = open(restartedTracker)
        assertNull(cold.currentBinding())
        restartedTracker.startSession("Alice")
        assertEquals(prior.bindingId, cold.currentBinding()?.bindingId)
        transport.owner = "Bob"
        assertNull(cold.currentBinding())
    }

    /** A failed remote delete still retires locally; another account must rotate the old token first. */
    @Test fun offlineRetirementPreventsCrossAccountTokenReuse() = runBlocking {
        tracker.startSession("Alice")
        val lifecycle = open()
        lifecycle.refresh()
        val oldToken = transport.registrations.single().second
        tracker.clearSession()
        transport.offline = true
        assertThrows(IOException::class.java) { runBlocking { lifecycle.beforeSignOut("Alice") } }
        assertEquals(listOf("Alice"), transport.deletions)
        tracker.startSession("Bob")
        transport.owner = "Bob"
        val restarted = open()
        assertNull(restarted.currentBinding())
        assertThrows(IOException::class.java) { runBlocking { restarted.refresh() } }
        assertEquals(1, transport.registrations.size)
        transport.offline = false
        restarted.refresh()
        assertEquals("Bob", restarted.currentBinding()?.session?.uid)
        assertNotEquals(oldToken, transport.registrations.last().second)
    }

    /** A late success cannot resurrect a binding after logout, including a new login by the same UID. */
    @Test fun sameUidNewLoginRejectsLateRegistrationAcknowledgement() = runBlocking {
        tracker.startSession("Alice")
        val lifecycle = open()
        transport.acknowledgement = CompletableDeferred()
        val first = launch(start = CoroutineStart.UNDISPATCHED) { lifecycle.refresh() }
        assertTrue(transport.registrations.isNotEmpty())
        val state = PushInstallationState(File(temporary.root, "installation"))
        val pending = requireNotNull(state.read()?.bindingId)
        assertNull(lifecycle.currentBinding())
        tracker.clearSession()
        lifecycle.beforeSignOut("Alice")
        tracker.startSession("Alice")
        transport.acknowledgement.complete(null)
        first.join()
        assertNull(lifecycle.currentBinding())
        lifecycle.refresh()
        assertNotEquals(pending, requireNotNull(lifecycle.currentBinding()).bindingId)
    }

    /** Permission removal retires a formerly confirmed registration before another delivery can be posted. */
    @Test fun permissionRevocationRetiresExistingBinding() = runBlocking {
        tracker.startSession("Alice")
        val lifecycle = open()
        lifecycle.refresh()
        val previous = requireNotNull(lifecycle.currentBinding()).bindingId
        permitted = false
        lifecycle.refresh()
        assertNull(lifecycle.currentBinding())
        assertEquals(listOf("Alice"), transport.deletions)
        permitted = true
        lifecycle.refresh()
        assertNotEquals(previous, requireNotNull(lifecycle.currentBinding()).bindingId)
    }
}
