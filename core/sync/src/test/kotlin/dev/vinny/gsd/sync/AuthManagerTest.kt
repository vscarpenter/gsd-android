package dev.vinny.gsd.sync

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Before
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class FakeTokenStore : TokenStore {
    var stored: String? = null
    override suspend fun token(): String? = stored
    override suspend fun save(token: String) { stored = token }
    override suspend fun clear() { stored = null }
}

class AuthManagerTest {
    private val now = Instant.parse("2026-07-19T12:00:00.000Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private lateinit var server: MockWebServer
    private lateinit var tokens: FakeTokenStore
    private lateinit var auth: AuthManager

    private fun jwt(id: String?, expiresAt: Instant): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val header = encoder.encodeToString("""{"alg":"HS256"}""".toByteArray())
        val idField = id?.let { "\"id\":\"$it\"," } ?: ""
        val body = encoder.encodeToString("""{$idField"exp":${expiresAt.epochSecond}}""".toByteArray())
        return "$header.$body.sig"
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        tokens = FakeTokenStore()
        auth = AuthManager(
            api = PocketBaseApi(server.url("/").toString().trimEnd('/'), { tokens.stored }),
            tokens = tokens,
            clock = clock,
        )
    }

    @After
    fun tearDown() = server.shutdown()

    private fun enqueueAuthMethods(state: String = "state-1") {
        server.enqueue(MockResponse().setBody(
            """{"oauth2":{"providers":[{"name":"google","displayName":"Google","state":"$state",
               "authURL":"https://accounts.google.com/o/oauth2/auth?client_id=x&redirect_uri=",
               "codeVerifier":"verifier-1","codeChallenge":"chal","codeChallengeMethod":"S256"}]}}""",
        ))
    }

    @Test
    fun `begin builds the provider url with the percent-encoded bounce redirect`() = runBlocking {
        enqueueAuthMethods()
        val pending = auth.beginOAuth("google")
        assertTrue(pending.url.endsWith("redirect_uri=https%3A%2F%2Fapi.vinny.io%2Fios-oauth-redirect%2F"))
        assertEquals("state-1", pending.state)
        assertEquals("verifier-1", pending.codeVerifier)
    }

    @Test
    fun `complete validates state and persists the token`() = runBlocking {
        enqueueAuthMethods("expected-state")
        auth.beginOAuth("google")
        val token = jwt("user-1", now.plusSeconds(14L * 86_400))
        server.enqueue(MockResponse().setBody("""{"token":"$token","record":{"id":"user-1","email":"v@x.dev"}}"""))
        val result = auth.completeOAuth("gsd://oauth-callback?code=CODE&state=expected-state")
        assertEquals("user-1", result.record.id)
        assertEquals(token, tokens.stored)
    }

    @Test
    fun `state mismatch aborts without exchanging`() = runBlocking {
        enqueueAuthMethods("expected-state")
        auth.beginOAuth("google")
        assertFailsWith<AuthManager.StateMismatch> {
            auth.completeOAuth("gsd://oauth-callback?code=CODE&state=tampered")
        }
        assertNull(tokens.stored)
        assertEquals(1, server.requestCount) // only auth-methods was called
    }

    @Test
    fun `token without an id claim fails fast and is not persisted`(): Unit = runBlocking {
        enqueueAuthMethods("s")
        auth.beginOAuth("google")
        val bad = jwt(id = null, expiresAt = now.plusSeconds(1000))
        server.enqueue(MockResponse().setBody("""{"token":"$bad","record":{"id":"user-1"}}"""))
        assertFailsWith<AuthManager.InvalidToken> {
            auth.completeOAuth("gsd://oauth-callback?code=C&state=s")
        }
        assertNull(tokens.stored)
    }

    @Test
    fun `ensureFresh refreshes inside the seven day skew`() = runBlocking {
        tokens.stored = jwt("user-1", now.plusSeconds(3L * 86_400)) // 3 days left < 7
        val newToken = jwt("user-1", now.plusSeconds(14L * 86_400))
        server.enqueue(MockResponse().setBody("""{"token":"$newToken","record":{"id":"user-1"}}"""))
        auth.ensureFreshToken()
        assertEquals(newToken, tokens.stored)
    }

    @Test
    fun `ensureFresh does nothing when the token is comfortably valid`() = runBlocking {
        val fresh = jwt("user-1", now.plusSeconds(10L * 86_400))
        tokens.stored = fresh
        auth.ensureFreshToken()
        assertEquals(fresh, tokens.stored)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `transient refresh failure keeps the stored token`() = runBlocking {
        val stale = jwt("user-1", now.plusSeconds(86_400))
        tokens.stored = stale
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        auth.ensureFreshToken() // must not throw, must not clear
        assertEquals(stale, tokens.stored)
    }

    /** Answers auth-refresh after [whileOut] runs, which stands in for what the user did while the request was out. */
    private fun answerRefresh(response: MockResponse, whileOut: () -> Unit) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                whileOut()
                return response
            }
        }
    }

    // A refresh is a network round trip, and the session can change while it's out. The answer belongs to the
    // token the request was sent with, so it applies only while that token is still the stored one.
    @Test
    fun `a refresh answer that lands after sign-out is not saved`() = runBlocking {
        tokens.stored = jwt("user-1", now.plusSeconds(86_400))
        val refreshed = jwt("user-1", now.plusSeconds(14L * 86_400))
        answerRefresh(MockResponse().setBody("""{"token":"$refreshed","record":{"id":"user-1"}}""")) { tokens.stored = null }
        auth.ensureFreshToken()
        assertNull(tokens.stored)
    }

    @Test
    fun `a refresh answer for an ended session does not replace a new one`() = runBlocking {
        tokens.stored = jwt("user-1", now.plusSeconds(86_400))
        val refreshed = jwt("user-1", now.plusSeconds(14L * 86_400))
        val another = jwt("user-2", now.plusSeconds(14L * 86_400))
        answerRefresh(MockResponse().setBody("""{"token":"$refreshed","record":{"id":"user-1"}}""")) { tokens.stored = another }
        auth.ensureFreshToken()
        assertEquals(another, tokens.stored)
    }

    // The answer is matched on the token, not the account: the same user signing in again is a new session.
    @Test
    fun `a refresh answer for an ended session does not replace the same account's new one`() = runBlocking {
        tokens.stored = jwt("user-1", now.plusSeconds(86_400))
        val refreshed = jwt("user-1", now.plusSeconds(14L * 86_400))
        val signedInAgain = jwt("user-1", now.plusSeconds(20L * 86_400))
        answerRefresh(MockResponse().setBody("""{"token":"$refreshed","record":{"id":"user-1"}}""")) { tokens.stored = signedInAgain }
        auth.ensureFreshToken()
        assertEquals(signedInAgain, tokens.stored)
    }

    @Test
    fun `a rejected refresh for an ended session does not clear the same account's new one`() = runBlocking {
        tokens.stored = jwt("user-1", now.plusSeconds(86_400))
        val signedInAgain = jwt("user-1", now.plusSeconds(20L * 86_400))
        answerRefresh(MockResponse().setResponseCode(401)) { tokens.stored = signedInAgain }
        auth.ensureFreshToken()
        assertEquals(signedInAgain, tokens.stored)
    }

    @Test
    fun `a rejected refresh for an ended session does not clear a new one`() = runBlocking {
        tokens.stored = jwt("user-1", now.plusSeconds(86_400))
        val another = jwt("user-2", now.plusSeconds(14L * 86_400))
        answerRefresh(MockResponse().setResponseCode(401)) { tokens.stored = another }
        auth.ensureFreshToken()
        assertEquals(another, tokens.stored)
    }

    @Test
    fun `definitive 401 clears the token`() = runBlocking {
        tokens.stored = jwt("user-1", now.plusSeconds(86_400))
        server.enqueue(MockResponse().setResponseCode(401))
        auth.ensureFreshToken()
        assertNull(tokens.stored)
    }

    // A 403 more likely comes from something in front of the server. It says nothing about the token, so the
    // user stays signed in, as after any transient failure (spec §10.3, web `isSessionRefusal`).
    @Test
    fun `a 403 from the refresh keeps the token`() = runBlocking {
        val stale = jwt("user-1", now.plusSeconds(86_400))
        tokens.stored = stale
        server.enqueue(MockResponse().setResponseCode(403))
        auth.ensureFreshToken()
        assertEquals(stale, tokens.stored)
    }

    // Sign out everywhere. The server's answer decides what the app may claim (spec §10.3, web `signOutEverywhere`).
    private val live get() = jwt("user-1", now.plusSeconds(14L * 86_400))

    private fun answerRevoke(code: Int) {
        tokens.stored = live
        server.enqueue(MockResponse().setResponseCode(code))
    }

    @Test
    fun `a confirmed revoke ends every session and this one`() = runBlocking {
        val sent = live
        answerRevoke(204)
        assertEquals(SessionsEnded.EVERYWHERE, auth.signOutEverywhere())
        assertNull(tokens.stored)
        val request = server.takeRequest()
        assertEquals("DELETE /api/gsd/sessions", "${request.method} ${request.path}")
        assertEquals(sent, request.getHeader("Authorization"))
    }

    @Test
    fun `a server without the revoke route signs out only this device`() = runBlocking {
        answerRevoke(404)
        assertEquals(SessionsEnded.THIS_DEVICE_ONLY, auth.signOutEverywhere())
        assertNull(tokens.stored)
    }

    // The first try worked and its reply was lost. The retry is refused because every token, this one
    // included, has already stopped working.
    @Test
    fun `a refused unexpired token means the sessions have already ended`() = runBlocking {
        answerRevoke(401)
        assertEquals(SessionsEnded.EVERYWHERE, auth.signOutEverywhere())
        assertNull(tokens.stored)
    }

    // An expired token is refused whether or not the other sessions ended, so nothing is claimed.
    @Test
    fun `a refused expired token stays signed in`() = runBlocking {
        val expired = jwt("user-1", now.minusSeconds(60))
        tokens.stored = expired
        server.enqueue(MockResponse().setResponseCode(401))
        assertFailsWith<PocketBaseApi.Unauthorized> { auth.signOutEverywhere() }
        assertEquals(expired, tokens.stored)
    }

    @Test
    fun `any other answer to a revoke stays signed in`() = runBlocking {
        for (code in listOf(403, 429, 500, 503)) {
            answerRevoke(code)
            assertFailsWith<Exception>("HTTP $code") { auth.signOutEverywhere() }
            assertEquals(live, tokens.stored, "HTTP $code")
        }
    }

    @Test
    fun `a revoke that never reaches the server stays signed in`() = runBlocking {
        tokens.stored = live
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        assertFailsWith<java.io.IOException> { auth.signOutEverywhere() }
        assertEquals(live, tokens.stored)
    }

    // The session can end while the dialog is open. Without a token the server's 401 says nothing about it.
    @Test
    fun `with no session left there is nothing to send`() = runBlocking {
        tokens.stored = null
        server.enqueue(MockResponse().setResponseCode(401))
        assertFailsWith<AuthManager.NotSignedIn> { auth.signOutEverywhere() }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `current user id comes from the stored token`() = runBlocking {
        tokens.stored = jwt("user-42", now.plusSeconds(86_400))
        assertEquals("user-42", auth.currentUserId())
        tokens.stored = null
        assertNull(auth.currentUserId())
    }

    @Test
    fun `a refused run clears the token it started with`() = runBlocking {
        val refused = jwt("user-1", now.plusSeconds(30L * 24 * 3600))
        tokens.stored = refused

        assertTrue(auth.endRefusedSession(refused))
        assertNull(tokens.stored)
    }

    @Test
    fun `a refused run leaves a later sign-in alone`() = runBlocking {
        val later = jwt("user-1", now.plusSeconds(29L * 24 * 3600))
        tokens.stored = later

        assertFalse(auth.endRefusedSession(jwt("user-1", now.plusSeconds(30L * 24 * 3600))))
        assertFalse(auth.endRefusedSession(null)) // the run held no token, and the sign-in came during it
        assertEquals(later, tokens.stored)
    }

    @Test
    fun `a refused run ends the session when no token is left`() = runBlocking {
        assertTrue(auth.endRefusedSession(jwt("user-1", now.plusSeconds(30L * 24 * 3600))))
        assertTrue(auth.endRefusedSession(null))
    }
}
