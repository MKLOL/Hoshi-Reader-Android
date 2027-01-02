package moe.antimony.hoshi.features.sync.http

import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import moe.antimony.hoshi.R
import moe.antimony.hoshi.network.readLimited
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

// Ordinary classes intentionally avoid data-class toString() on any credential.
internal class BookSyncSession(val username: String, val token: String)
internal class BookSyncLoginFailure(val messageResource: Int) : IOException()

/** Only the hosted service gets sign-in requests. A self-hosted server uses its own token editor. */
internal class BookSyncLogin(private val http: OkHttpClient = client) {
    suspend fun signIn(name: String, password: String): BookSyncSession = withContext(Dispatchers.IO) {
        val username = name.trim()
        if (username.isBlank() || password.isEmpty()) throw BookSyncLoginFailure(R.string.http_sync_login_invalid)
        val body = buildJsonObject {
            put("username", username)
            put("password", derive(username, password))
            put("tokenProof", tokenProof(username, password))
        }
        val result = request(
            Request.Builder().url("${HttpSyncSettings.DEFAULT_BASE_URL}/v1/login")
                .post(body.toString().toRequestBody("application/json".toMediaType())).build(),
        )
        if (username != result.username) throw BookSyncLoginFailure(R.string.http_sync_login_failed)
        val token = if (result.useToken) {
            // Some old libraries retain only a hash. Verify the original token against /me
            // before saving, and never present a typed secret to a custom server.
            if (result.token != null || !validToken.matches(password) || this@BookSyncLogin.username(password) != result.username) {
                throw BookSyncLoginFailure(R.string.http_sync_login_failed)
            }
            password
        } else result.token
        if (token == null || !validToken.matches(token)) {
            throw BookSyncLoginFailure(R.string.http_sync_login_failed)
        }
        BookSyncSession(result.username, token)
    }

    suspend fun username(token: String): String = withContext(Dispatchers.IO) {
        if (!validToken.matches(token)) throw BookSyncLoginFailure(R.string.http_sync_login_invalid)
        request(
            Request.Builder().url("${HttpSyncSettings.DEFAULT_BASE_URL}/v1/me")
                .header("Authorization", "Bearer $token").build(),
        ).username
    }

    @Serializable
    private class Response(val username: String, val token: String? = null, val useToken: Boolean = false)

    private fun request(request: Request): Response {
        try {
            val privateRequest = request.newBuilder().header("Cache-Control", "no-store")
                .header("Accept", "application/json").build()
            http.newCall(privateRequest).execute().use { response ->
                val error = when (response.code) {
                    200 -> null
                    401 -> R.string.http_sync_login_invalid
                    403 -> R.string.http_sync_login_requires_token
                    429 -> R.string.http_sync_login_rate_limit
                    else -> R.string.http_sync_login_failed
                }
                if (error != null) throw BookSyncLoginFailure(error)
                val bytes = response.body?.byteStream()?.readLimited(4096) ?: throw IOException()
                val account = json.decodeFromString<Response>(bytes.decodeToString())
                if (account.username.isBlank() || account.username.length > 256 || account.username.any(Char::isISOControl)) {
                    throw IOException()
                }
                return account
            }
        } catch (error: BookSyncLoginFailure) {
            throw error
        } catch (_: IOException) {
            throw BookSyncLoginFailure(R.string.http_sync_login_failed)
        } catch (_: IllegalArgumentException) {
            // Parsing exceptions may contain sensitive response fragments. Do not propagate them.
            throw BookSyncLoginFailure(R.string.http_sync_login_failed)
        }
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private val validToken = Regex("[A-Za-z0-9_-]{1,128}|reader[.][A-Za-z0-9_-]{32,100}")
        private val client by lazy {
            OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
                .callTimeout(20, TimeUnit.SECONDS).build()
        }
        val hosted by lazy { BookSyncLogin() }

        internal fun tokenProof(username: String, password: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(password.toByteArray())
            val hex = digest.joinToString("") { "%02x".format(it) }
            return derive("book-sync-token:$username", hex)
        }

        // Match the web client, including spaces in passwords. Never save the input or proof.
        internal fun derive(username: String, password: String): String {
            val spec = PBEKeySpec(password.toCharArray(), username.lowercase().toByteArray(), 100_000, 256)
            return try {
                val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
                try { Base64.getEncoder().encodeToString(bytes) } finally { bytes.fill(0) }
            } finally {
                spec.clearPassword()
            }
        }
    }
}
