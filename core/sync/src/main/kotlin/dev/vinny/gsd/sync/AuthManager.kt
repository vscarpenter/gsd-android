package dev.vinny.gsd.sync

import java.net.URLEncoder
import java.time.Clock
import java.time.Duration
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Token persistence port — the Android impl is Keystore-encrypted (spec §3). */
interface TokenStore {
    suspend fun token(): String?
    suspend fun save(token: String)
    suspend fun clear()
}

/** What [AuthManager.signOutEverywhere] did. */
enum class SessionsEnded {
    EVERYWHERE,

    /** The server has no route to end sessions, so only this device signed out. */
    THIS_DEVICE_ONLY,
}

/**
 * OAuth2 + PKCE via the web bounce (spec §10): PocketBase issues per-attempt
 * PKCE material; we hold it in memory only, validate `state` on the callback,
 * and never sign the user out on a transient refresh failure.
 */
class AuthManager(
    private val api: PocketBaseApi,
    private val tokens: TokenStore,
    private val clock: Clock,
    private val redirectUrl: String = "https://api.vinny.io/ios-oauth-redirect/",
) {
    class UnknownProvider(name: String) : Exception("Provider $name not configured")
    class StateMismatch : Exception("OAuth state mismatch")
    class MissingCode : Exception("OAuth callback carried no code")
    class InvalidToken : Exception("Token has no user id claim")
    class NotSignedIn : Exception("There is no session to end")

    data class PendingAuth(val provider: String, val state: String, val codeVerifier: String, val url: String)

    private var pending: PendingAuth? = null

    /** Held by every token write, so a compare and the write it guards are one step. */
    private val writes = Mutex()

    /** The provider of the most recent successful token exchange (spec P§7 two-tier Apple note). */
    var lastProvider: String? = null
        private set

    suspend fun beginOAuth(providerName: String): PendingAuth {
        val provider = api.authMethods().firstOrNull { it.name == providerName }
            ?: throw UnknownProvider(providerName)
        val url = provider.authURL + URLEncoder.encode(redirectUrl, "UTF-8")
        return PendingAuth(provider.name, provider.state, provider.codeVerifier, url)
            .also { pending = it }
    }

    suspend fun completeOAuth(callbackUri: String): AuthResult {
        val attempt = pending ?: throw StateMismatch()
        val params = queryParams(callbackUri)
        if (params["state"] != attempt.state) throw StateMismatch()
        val code = params["code"] ?: throw MissingCode()
        val result = api.authWithOAuth2(attempt.provider, code, attempt.codeVerifier, redirectUrl)
        if (Jwt.decodePayload(result.token) == null) throw InvalidToken()
        writes.withLock { tokens.save(result.token) }
        lastProvider = attempt.provider
        pending = null
        return result
    }

    suspend fun currentUserId(): String? =
        tokens.token()?.let { Jwt.decodePayload(it)?.userId }

    suspend fun tokenExpiresAt(): java.time.Instant? =
        tokens.token()?.let { Jwt.decodePayload(it)?.expiresAt }

    /**
     * Refresh inside the 7-day skew (spec §10.3). Transient failures fall back
     * to the still-valid stored token; only a 401 clears it. A 403 isn't the
     * server refusing the token, so it counts as transient.
     *
     * The session can change while the request is out: a sign-out, or a sign-out and another account's
     * sign-in. The answer belongs to the token it was sent with, so it's saved, or clears the store, only
     * while that token is still the stored one. Otherwise a late answer would sign the device back in, or
     * end the new account's session.
     *
     * A token write is an encrypt and a disk write, so the compare and the write hold [writes] together.
     * Sign out holds it too, and can't land between them. The request itself runs outside the lock.
     */
    suspend fun ensureFreshToken() {
        val current = tokens.token() ?: return
        val payload = Jwt.decodePayload(current) ?: return
        val remaining = Duration.between(clock.instant(), payload.expiresAt)
        if (remaining > Duration.ofDays(7)) return
        try {
            val refreshed = api.authRefresh().token
            writes.withLock { if (tokens.token() == current) tokens.save(refreshed) }
        } catch (refused: PocketBaseApi.Unauthorized) {
            if (refused.endsSession) writes.withLock { if (tokens.token() == current) tokens.clear() }
        } catch (_: Exception) {
            // transient (network/5xx): offline-first never signs the user out (spec §10.3)
        }
    }

    suspend fun signOut() = writes.withLock { tokens.clear() }

    /** Replaces the stored JWT (e.g. fresh session token returned by `/api/gsd/sessions/revoke-others`). */
    suspend fun replaceToken(token: String) = writes.withLock {
        if (Jwt.decodePayload(token) != null) tokens.save(token)
    }

    /**
     * Clears the session that a refused sync run started with. [refused] is the token it held then, or null if it
     * held none. A different token in the store belongs to a later sign-in, which this refusal says nothing about,
     * so it stays and this returns false.
     */
    suspend fun endRefusedSession(refused: String?): Boolean = writes.withLock {
        val stored = tokens.token()
        if (stored != null && stored != refused) return@withLock false
        tokens.clear()
        true
    }

    /**
     * Ends every session for the account, then signs out here (spec §10.3, web `signOutEverywhere`). Any answer
     * that leaves the other sessions in doubt throws and keeps this one, so nobody believes a lost phone is
     * signed out when it isn't.
     *
     * With no token there's nothing to send: the server would answer 401 to a request it can't tie to an account.
     */
    suspend fun signOutEverywhere(): SessionsEnded {
        val sent = tokens.token() ?: throw NotSignedIn()
        val ended = try {
            api.revokeSessions()
            SessionsEnded.EVERYWHERE
        } catch (absent: PocketBaseApi.HttpError) {
            if (absent.code != 404) throw absent
            SessionsEnded.THIS_DEVICE_ONLY
        } catch (refused: PocketBaseApi.Unauthorized) {
            // A 401 on an unexpired token means the key has already changed, for example when an earlier try
            // worked and its reply was lost. An expired token is refused either way, so it proves nothing.
            if (!refused.endsSession || !isUnexpired(sent)) throw refused
            SessionsEnded.EVERYWHERE
        }
        signOut()
        return ended
    }

    private fun isUnexpired(token: String): Boolean =
        Jwt.decodePayload(token)?.expiresAt?.isAfter(clock.instant()) == true

    companion object {
        fun queryParams(uri: String): Map<String, String> {
            val query = uri.substringAfter('?', "")
            if (query.isEmpty()) return emptyMap()
            return query.split('&').mapNotNull { pair ->
                val separator = pair.indexOf('=')
                if (separator <= 0) return@mapNotNull null
                val key = pair.substring(0, separator)
                val value = java.net.URLDecoder.decode(pair.substring(separator + 1), "UTF-8")
                key to value
            }.toMap()
        }
    }
}
