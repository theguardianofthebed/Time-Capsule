package com.example.timecapsule.data.adapter

import com.example.timecapsule.domain.result.OperationResult
import com.google.android.gms.tasks.Tasks
import com.google.firebase.auth.AuthResult
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import android.os.Parcel
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.AdditionalUserInfo
import com.google.firebase.auth.AuthCredential
import com.google.firebase.auth.UserProfileChangeRequest
import com.google.firebase.auth.internal.zzab
import com.google.firebase.auth.internal.zzaf
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject

/**
 * Unit tests directly exercising production [DefaultAuthAdapter] validation and error mapping.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DefaultAuthAdapterTest {

    @Test
    fun signUp_blankEmail_returnsInvalid() = runBlocking {
        val adapter = DefaultAuthAdapter()
        val result = adapter.signUp("", "pass123", "Name")
        assertTrue(result is OperationResult.Invalid)
        assertEquals("Email and password must not be blank for registration.", (result as OperationResult.Invalid).message)
    }

    @Test
    fun signUp_blankPassword_returnsInvalid() = runBlocking {
        val adapter = DefaultAuthAdapter()
        val result = adapter.signUp("user@example.com", "", "Name")
        assertTrue(result is OperationResult.Invalid)
        assertEquals("Email and password must not be blank for registration.", (result as OperationResult.Invalid).message)
    }

    @Test
    fun signIn_blankEmail_returnsInvalid() = runBlocking {
        val adapter = DefaultAuthAdapter()
        val result = adapter.signIn("", "pass123")
        assertTrue(result is OperationResult.Invalid)
        assertEquals("Email and password must not be blank.", (result as OperationResult.Invalid).message)
    }

    @Test
    fun signIn_blankPassword_returnsInvalid() = runBlocking {
        val adapter = DefaultAuthAdapter()
        val result = adapter.signIn("user@example.com", "")
        assertTrue(result is OperationResult.Invalid)
        assertEquals("Email and password must not be blank.", (result as OperationResult.Invalid).message)
    }

    /** Exercise both awaited SDK tasks, including the failure after Firebase allocated a UID. */
    @Test
    @Config(shadows = [Registration::class, ProfileUpdate::class])
    fun signUp_authCreationSucceedsAndProfileUpdateFails_returnsSuccessUid() = runBlocking {
        Registration.calls.clear()
        ProfileUpdate.calls.clear()
        val adapter = DefaultAuthAdapter(authSupplier = { FirebaseAuth.getInstance() })
        val result = adapter.signUp("reader@example.com", "pass123", "Reader")
        assertEquals(listOf("reader@example.com" to "pass123"), Registration.calls)
        assertEquals(listOf("created-uid-123" to "Reader"), ProfileUpdate.calls)
        assertEquals(OperationResult.Success("created-uid-123"), result)
    }

    /** Return the pinned SDK's concrete user as the successful creation task's AuthResult. */
    @Implements(value = FirebaseAuth::class, isInAndroidSdk = false)
    class Registration {
        companion object { val calls = mutableListOf<Pair<String, String>>() }
        @Implementation fun createUserWithEmailAndPassword(email: String, password: String): Task<AuthResult> {
            calls.add(email to password)
            val identity = zzab("created-uid-123", "firebase", email, null, null, null, false, null)
            val created = zzaf(FirebaseApp.getInstance(), listOf(identity))
            return Tasks.forResult(object : AuthResult {
                override fun getUser(): FirebaseUser = created
                override fun getCredential(): AuthCredential? = null
                override fun getAdditionalUserInfo(): AdditionalUserInfo? = null
                override fun describeContents() = 0
                override fun writeToParcel(parcel: Parcel, flags: Int) = Unit
            })
        }
    }

    /** Record the target user and requested name before failing the actual SDK update task. */
    @Implements(value = FirebaseUser::class, isInAndroidSdk = false)
    class ProfileUpdate {
        companion object { val calls = mutableListOf<Pair<String, String?>>() }
        @RealObject lateinit var user: FirebaseUser
        @Implementation fun updateProfile(request: UserProfileChangeRequest): Task<Void> {
            calls.add(user.uid to request.displayName)
            return Tasks.forException(FirebaseNetworkException("Profile update interrupted"))
        }
    }
}
