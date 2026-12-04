package com.example.timecapsule.data.push

import org.junit.Assert.assertEquals
import java.io.IOException
import java.time.Duration
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Verifies Android AtomicFile behavior across store instances. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PrivatePushReceiptStoreTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    /** Duplicate and conflicting deliveries remain detectable after recreating the store. */
    @Test fun claimSurvivesStoreRecreation() {
        val root = temporaryFolder.newFolder()
        val key = PushReceiptKey("account", "binding", "event")
        assertEquals(PushClaimResult.CLAIMED, PrivatePushReceiptStore(root).claim(key, "original"))
        val reopened = PrivatePushReceiptStore(root)
        assertEquals(PushClaimResult.DUPLICATE, reopened.claim(key, "original"))
        assertEquals(PushClaimResult.CONFLICT, reopened.claim(key, "changed"))
        reopened.releaseUnattempted(key, "changed")
        assertEquals(PushClaimResult.DUPLICATE, reopened.claim(key, "original"))
        reopened.releaseUnattempted(key, "original")
        assertEquals(PushClaimResult.CLAIMED, reopened.claim(key, "original"))
    }

    /** Live claims still suppress duplicates when capacity is reached, including after restart. */
    @Test fun fullStoreFailsClosedUntilOldReceiptsExpire() {
        val root = temporaryFolder.newFolder()
        val store = PrivatePushReceiptStore(root, maxFiles = 1)
        val key = PushReceiptKey("account", "binding", "first")
        val next = PushReceiptKey("other-account", "other-binding", "second")
        store.claim(key, "one")
        val oldFile = root.walk().single { it.isFile }

        val restarted = PrivatePushReceiptStore(root, maxFiles = 1)
        assertThrows(IOException::class.java) { restarted.claim(next, "two") }
        assertEquals(PushClaimResult.DUPLICATE, restarted.claim(key, "one"))
        assertEquals(PushClaimResult.CONFLICT, restarted.claim(key, "changed"))
        assertTrue(oldFile.setLastModified(System.currentTimeMillis() - Duration.ofDays(3).toMillis()))

        assertEquals(PushClaimResult.CLAIMED, restarted.claim(next, "two"))
        assertFalse(oldFile.exists())
        assertEquals(1, root.walk().count { it.isFile })
    }
}
