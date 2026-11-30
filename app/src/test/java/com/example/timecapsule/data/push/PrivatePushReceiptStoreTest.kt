package com.example.timecapsule.data.push

import org.junit.Assert.assertEquals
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
}
