package dev.vinny.gsd.auth

import dev.vinny.gsd.sync.AuthManager
import dev.vinny.gsd.sync.PocketBaseApi
import dev.vinny.gsd.sync.TokenStore
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Before

/**
 * Stands in for the Keystore store. Its writes apply one at a time and in order, as DataStore's do,
 * and a test can hold one mid-write.
 */
private class SlowDisk : TokenStore {
    @Volatile var stored: String? = null
    private val edits = Mutex()
    val clearStarted = CompletableDeferred<Unit>()
    val saveStarted = CompletableDeferred<Unit>()
    @Volatile var holdClear: CompletableDeferred<Unit>? = null
    @Volatile var holdSave: CompletableDeferred<Unit>? = null

    override suspend fun token(): String? = stored

    override suspend fun save(token: String) {
        saveStarted.complete(Unit)
        holdSave?.await() // the encrypt that comes before the write
        edits.withLock { stored = token }
    }

    override suspend fun clear() = edits.withLock {
        clearStarted.complete(Unit)
        holdClear?.await()
        stored = null
    }
}

/**
 * A token write is an encrypt and a disk write, and [CachedTokenStore] updates its memory copy after
 * both. So "compare the stored token, then save" is two steps with room between them, and Sign out
 * is slow enough to fit there. [AuthManager] runs every write one at a time (spec §10.3). These run
 * the production pair, AuthManager over the real CachedTokenStore.
 */
class RefreshDuringSignOutTest {
    private val now = Instant.parse("2026-07-19T12:00:00.000Z")
    private lateinit var server: MockWebServer
    private lateinit var disk: SlowDisk
    private lateinit var tokens: CachedTokenStore
    private lateinit var auth: AuthManager

    private fun jwt(expiresAt: Instant, salt: String = ""): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val header = encoder.encodeToString("""{"alg":"HS256"}""".toByteArray())
        val body = encoder.encodeToString("""{"id":"user-1","exp":${expiresAt.epochSecond},"salt":"$salt"}""".toByteArray())
        return "$header.$body.sig"
    }

    private val stale = jwt(now.plusSeconds(86_400))
    private val refreshed = jwt(now.plusSeconds(14L * 86_400))

    private fun answer(token: String) = MockResponse().setBody("""{"token":"$token","record":{"id":"user-1"}}""")

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
        disk = SlowDisk().also { it.stored = stale }
        tokens = CachedTokenStore(disk)
        val api = PocketBaseApi(server.url("/").toString().trimEnd('/'), { tokens.cachedToken() })
        auth = AuthManager(api, tokens, Clock.fixed(now, ZoneOffset.UTC))
        runBlocking { tokens.warm() }
    }

    @After
    fun tearDown() = server.shutdown()

    // Sign out has started its disk write, the memory copy still holds the old token, and the answer lands.
    @Test
    fun `an answer that lands while sign-out is still writing is not saved`() = runBlocking {
        val held = CompletableDeferred<Unit>().also { disk.holdClear = it }
        val requestOut = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestOut.countDown()
                runBlocking { disk.clearStarted.await() } // the answer leaves once Sign out is mid-write
                return answer(refreshed)
            }
        }

        val refresh = launch(Dispatchers.Default) { auth.ensureFreshToken() }
        assertTrue(requestOut.await(5, TimeUnit.SECONDS))
        val signOut = launch(Dispatchers.Default) { auth.signOut() }
        withTimeout(5_000) { disk.clearStarted.await() }
        Thread.sleep(200) // room for the answer to pass a compare that doesn't wait for Sign out
        held.complete(Unit)
        withTimeout(5_000) { refresh.join(); signOut.join() }

        assertNull(tokens.token())
        assertNull(disk.stored) // the next launch reads this
    }

    // The answer passed the compare and is being encrypted when Sign out runs.
    @Test
    fun `a sign-out that runs while the answer is being saved stays signed out`() = runBlocking {
        val held = CompletableDeferred<Unit>().also { disk.holdSave = it }
        server.enqueue(answer(refreshed))

        val refresh = launch(Dispatchers.Default) { auth.ensureFreshToken() }
        withTimeout(5_000) { disk.saveStarted.await() }
        val signOut = launch(Dispatchers.Default) { auth.signOut() }
        Thread.sleep(200) // room for a Sign out that doesn't wait for the save
        held.complete(Unit)
        withTimeout(5_000) { refresh.join(); signOut.join() }

        assertNull(tokens.token())
        assertNull(disk.stored)
    }

    // Sync and Erase can both refresh one live session at once. Neither may end signed out.
    @Test
    fun `two refreshes at once for one live session both end signed in`() = runBlocking {
        val bothOut = CountDownLatch(2)
        val issued = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                bothOut.countDown()
                bothOut.await(5, TimeUnit.SECONDS) // neither answer leaves until both requests are out
                return answer(jwt(now.plusSeconds(14L * 86_400), salt = "n${issued.incrementAndGet()}"))
            }
        }

        val first = async(Dispatchers.Default) { auth.ensureFreshToken(); auth.currentUserId() }
        val second = async(Dispatchers.Default) { auth.ensureFreshToken(); auth.currentUserId() }

        assertEquals("user-1", withTimeout(5_000) { first.await() })
        assertEquals("user-1", withTimeout(5_000) { second.await() })
        assertNotEquals(stale, tokens.token())
        assertEquals(tokens.token(), disk.stored)
    }
}
