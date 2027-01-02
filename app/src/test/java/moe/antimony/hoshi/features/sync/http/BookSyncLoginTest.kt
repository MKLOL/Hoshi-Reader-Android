package moe.antimony.hoshi.features.sync.http

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import moe.antimony.hoshi.R
import moe.sui.booksync.LEGACY_BOOK_SYNC_BASE_URL
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BookSyncLoginTest {
    @get:Rule val temp = TemporaryFolder()

    private fun login(respond: (Request) -> Pair<Int, String>) = BookSyncLogin(
        OkHttpClient.Builder().followRedirects(false).addInterceptor { chain ->
            val (status, body) = respond(chain.request())
            Response.Builder().request(chain.request()).code(status).protocol(Protocol.HTTP_1_1)
                .message("fixture").body(body.toResponseBody()).build()
        }.build(),
    )

    private fun withLibrary(block: suspend (HttpSyncSettingsRepository) -> Unit) = runBlocking {
        val owner = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = PreferenceDataStoreFactory.create(scope = owner) { temp.root.resolve("login.preferences_pb") }
            store.edit {
                it[stringPreferencesKey("baseUrl")] = LEGACY_BOOK_SYNC_BASE_URL
                it[stringPreferencesKey("bearerToken")] = "existing"
                it[stringPreferencesKey("lastSyncedAt")] = "previous-cursor"
            }
            block(HttpSyncSettingsRepository(store))
        } finally {
            owner.cancel()
        }
    }

    @Test fun signInUsesBothBrowserProofsAndOnlyStoresTheIssuedCredential() = withLibrary { repo ->
        val alias = "reader." + "a".repeat(42)
        val service = login { request ->
            assertEquals("POST", request.method)
            assertEquals("${HttpSyncSettings.DEFAULT_BASE_URL}/v1/login", request.url.toString())
            assertNull(request.header("Authorization"))
            val buffer = Buffer()
            request.body!!.writeTo(buffer)
            val form = Json.parseToJsonElement(buffer.readUtf8()).jsonObject.mapValues { it.value.jsonPrimitive.content }
            assertEquals(setOf("username", "password", "tokenProof"), form.keys)
            assertEquals("SeiunReader", form["username"])
            assertEquals("iTicdhHkqKPXpO3QH6zjnXD9/kfCYXB7TBB+8EkJEu4=", form["password"])
            assertEquals("ofIb32Ku7Y7PrKmRfSPtXFRDQnKTQ5h6/qRNQLRUqMA=", form["tokenProof"])
            200 to """{"username":"SeiunReader","token":"$alias"}"""
        }
        repo.signIn("  SeiunReader ", " あ🍊 ", service)
        val settings = repo.settings.first()
        assertEquals(alias, settings.bearerToken)
        assertEquals("SeiunReader", settings.username)
        assertFalse(settings.toString().contains(alias))
        assertTrue(settings.hasCompletedOnboarding)
        assertNull(settings.lastSyncedAt)
        repo.update { it.copy(bearerToken = "") }
        assertNull(repo.settings.first().username)
    }

    @Test fun tokenOnlyUpgradeRecoversOnReconnectWithoutReopeningOrSwitchingLibraries() = withLibrary { repo ->
        kotlinx.coroutines.coroutineScope {
            val online = MutableStateFlow(false)
            val visible = MutableStateFlow(true)
            val calls = java.util.concurrent.atomic.AtomicInteger()
            val upgrade = launch {
                repo.recoverIdentity(visible, online, login {
                    calls.incrementAndGet()
                    200 to """{"username":"dragos"}"""
                })
            }
            try {
                withTimeout(5000) { online.subscriptionCount.first { it > 0 } }
                assertTrue(repo.cardDestination.first().needsChoice)
                assertEquals(0, calls.get())
                visible.value = false
                withTimeout(5000) { online.subscriptionCount.first { it == 0 } }
                visible.value = true
                withTimeout(5000) { online.subscriptionCount.first { it > 0 } }
                online.value = true
                val recovered = withTimeout(5000) { repo.settings.first { it.username == "dragos" } }
                assertEquals("previous-cursor", recovered.lastSyncedAt)
                assertEquals(CardDestination(recovered.account, true), repo.cardDestination.first())
                withTimeout(5000) { online.subscriptionCount.first { it == 0 } }
                assertEquals(1, calls.get())
            } finally {
                upgrade.cancelAndJoin()
            }
        }
    }

    @Test fun cardDestinationFollowsAuthenticatedOwnerWithoutLeakingAcrossLogins() = withLibrary { repo ->
        val owner = repo.settings.first().account
        assertEquals(CardDestination(owner, false, needsChoice = true), repo.cardDestination.first())
        assertTrue(runCatching { repo.currentStudyTransport() }.exceptionOrNull() is UnresolvedCardDestination)
        repo.recoverUsername(login { request ->
            assertEquals("/api/book_sync/v1/me", request.url.encodedPath)
            200 to """{"username":"dragos"}"""
        })
        assertEquals(CardDestination(owner, true), repo.cardDestination.first())
        assertEquals(CardDestination(owner, true) to "dragos", repo.namedCardDestination.first())
        assertEquals(owner, repo.currentStudyTransport()?.cacheIdentity)
        repo.setCardDestination(owner, false)
        assertNull(repo.currentStudyTransport())
        // Using Anki for new cards does not disconnect Study or its reviewer.
        assertEquals(owner, repo.currentTransport()?.cacheIdentity)
        repo.update { it.copy(bearerToken = "different") }
        repo.recoverUsername(login { 200 to """{"username":"student"}""" })
        val student = repo.settings.first().account
        assertEquals(CardDestination(student, false), repo.cardDestination.first())
        assertEquals(CardDestination(student, false) to "student", repo.namedCardDestination.first())
        repo.setCardDestination(owner, true) // stale settings callback
        assertFalse(repo.cardDestination.first().useBookSync)
        repo.setCardDestination(student, true)
        assertEquals(student, repo.currentStudyTransport()?.cacheIdentity)
        repo.update { it.copy(bearerToken = "existing") }
        repo.recoverUsername(login { 200 to """{"username":"dragos"}""" })
        assertEquals(CardDestination(owner, false), repo.cardDestination.first())
        repo.update { it.copy(bearerToken = "") }
        assertEquals(CardDestination(), repo.cardDestination.first())
        assertNull(repo.currentStudyTransport())
    }

    @Test fun explicitCardDestinationTakesPriorityOverLateRecoveryAndCustomServerUsesAnki() = withLibrary { repo ->
        val owner = repo.settings.first().account
        repo.setCardDestination(owner, false)
        repo.recoverUsername(login { 200 to """{"username":"dragos"}""" })
        assertEquals("dragos", repo.settings.first().username)
        assertNull(repo.currentStudyTransport())
        repo.setCardDestination(owner, true)
        assertEquals(owner, repo.currentStudyTransport()?.cacheIdentity)
        repo.update { it.copy(baseUrl = "https://private.example/library") }
        assertFalse(repo.cardDestination.first().useBookSync)
        assertNull(repo.currentStudyTransport())
    }

    @Test fun legacyTokenMigratesOnceWithoutChangingItsCursorIdentityOrOnboarding() = withLibrary { repo ->
        val before = repo.settings.first()
        var calls = 0
        val service = login { request ->
            calls++
            assertEquals("GET", request.method)
            assertEquals("${HttpSyncSettings.DEFAULT_BASE_URL}/v1/me", request.url.toString())
            assertEquals("Bearer existing", request.header("Authorization"))
            if (calls == 1) throw IOException("offline")
            200 to """{"username":"guest:1"}"""
        }
        repo.recoverUsername(service)
        assertEquals(before, repo.settings.first())
        repo.recoverUsername(service)
        repo.recoverUsername(service)
        val after = repo.settings.first()
        assertEquals(before.copy(username = "guest:1"), after)
        assertEquals(before.account, after.account)
        repo.update { it.copy(baseUrl = "https://private.example/library") }
        repo.recoverUsername(service)
        assertEquals(2, calls)
        assertNull(repo.settings.first().username)
    }

    @Test fun hashOnlyTokenNeedsMatchingBearerVerificationAndPreservesExistingLibrary() = withLibrary { repo ->
        val before = repo.settings.first()
        var verification = "wrong"
        val service = login { request ->
            if (request.method == "POST") 200 to """{"username":"guest:1","useToken":true}"""
            else {
                assertEquals("Bearer existing", request.header("Authorization"))
                200 to """{"username":"$verification"}"""
            }
        }
        val failure = runCatching { repo.signIn("guest:1", "existing", service) }.exceptionOrNull()
        assertTrue(failure is BookSyncLoginFailure)
        assertEquals(before, repo.settings.first())
        verification = "guest:1"
        repo.signIn("guest:1", "existing", service)
        assertEquals(before.copy(username = "guest:1", hasCompletedOnboarding = true), repo.settings.first())
    }

    @Test fun refusedMalformedOrMismatchedRepliesNeverReplaceWorkingCredentials() = withLibrary { repo ->
        val before = repo.settings.first()
        for ((response, expected) in listOf(
            (401 to "sensitive") to R.string.http_sync_login_invalid,
            (403 to "") to R.string.http_sync_login_requires_token,
            (429 to "") to R.string.http_sync_login_rate_limit,
            (307 to "") to R.string.http_sync_login_failed,
            (200 to "sensitive") to R.string.http_sync_login_failed,
            (200 to """{"username":"Reader","token":"wrong-case"}""") to R.string.http_sync_login_failed,
            (200 to """{"username":"reader","token":"ambiguous","useToken":true}""") to R.string.http_sync_login_failed,
            (200 to """{"username":"reader","token":"illegal value"}""") to R.string.http_sync_login_failed,
        )) {
            val failure = runCatching { repo.signIn("reader", "value", login { response }) }.exceptionOrNull()
            assertEquals(expected, (failure as BookSyncLoginFailure).messageResource)
            assertFalse(failure.toString().contains("sensitive"))
            assertEquals(before, repo.settings.first())
        }
    }

    @Test fun delayedLookupAndLoginCannotReattachAfterDisconnectAndReconnect() = withLibrary { repo ->
        for (recovery in listOf(true, false)) {
            val gate = CountDownLatch(1)
            val ready = CountDownLatch(1)
            val service = login {
                ready.countDown()
                assertTrue(gate.await(15, TimeUnit.SECONDS))
                200 to """{"username":"reader","token":"different"}"""
            }
            kotlinx.coroutines.coroutineScope {
                val operation = async(Dispatchers.IO) {
                    if (recovery) repo.recoverUsername(service)
                    else assertTrue(runCatching { repo.signIn("reader", "input", service) }.exceptionOrNull() is BookSyncLoginFailure)
                }
                assertTrue(ready.await(15, TimeUnit.SECONDS))
                repo.update { it.copy(bearerToken = "") }
                repo.update { it.copy(bearerToken = "existing") }
                gate.countDown()
                operation.await()
            }
            assertEquals("existing", repo.settings.first().bearerToken)
            assertNull(repo.settings.first().username)
        }
    }
}
