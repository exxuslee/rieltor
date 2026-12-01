package com.rieltor.infrastructure.tiktok

import com.rieltor.domain.model.StoredTokens
import com.rieltor.domain.repository.TikTokTokenRepository
import com.rieltor.infrastructure.config.ApplicationSettings
import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.content.*
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.time.Instant

open class TikTokAuthException(message: String) : Exception(message)

class TikTokAuthService(
    private val httpClient: HttpClient,
    private val settings: ApplicationSettings,
    private val tokens: TikTokTokenRepository,
    private val json: Json,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    fun buildAuthorizeUrl(state: String): String = URLBuilder(AUTHORIZE_URL).apply {
        parameters.append("client_key", settings.tikTokClientKey)
        parameters.append("scope", "user.info.basic,video.publish,video.upload")
        parameters.append("response_type", "code")
        parameters.append("redirect_uri", settings.tikTokRedirectUri)
        parameters.append("state", state)
    }.buildString()

    suspend fun exchangeCodeForTokens(code: String): StoredTokens {
        logger.info("Exchanging TikTok authorization code. code={}", mask(code))
        return requestTokens(
            Parameters.build {
                append("client_key", settings.tikTokClientKey)
                append("client_secret", settings.tikTokClientSecret)
                append("code", code)
                append("grant_type", "authorization_code")
                append("redirect_uri", settings.tikTokRedirectUri)
            }
        ).also(tokens::save)
    }

    fun accountId(): String? {
        val now = Instant.now().epochSecond
        return tokens.load()?.takeIf { now < it.accessTokenExpiresAt - 60 || now < it.refreshTokenExpiresAt }?.openId
    }

    suspend fun validAccessToken(expectedAccount: String? = null): String {
        val current = tokens.load()
            ?: throw TikTokAuthException("TikTok account is not connected. Open /auth/tiktok/login first.")
        check(expectedAccount == null || current.openId == expectedAccount) { "Binding changed" }
        if (Instant.now().epochSecond < current.accessTokenExpiresAt - 60) return current.accessToken
        if (Instant.now().epochSecond >= current.refreshTokenExpiresAt) {
            throw TikTokAuthException("TikTok refresh token expired. Reconnect the account.")
        }
        return requestTokens(
            Parameters.build {
                append("client_key", settings.tikTokClientKey)
                append("client_secret", settings.tikTokClientSecret)
                append("grant_type", "refresh_token")
                append("refresh_token", current.refreshToken)
            }
        ).also { tokens.refresh(current, it) }.accessToken
    }

    private suspend fun requestTokens(parameters: Parameters): StoredTokens {
        val response: HttpResponse = httpClient.post(TOKEN_URL) {
            header(HttpHeaders.CacheControl, "no-cache")
            setBody(TextContent(parameters.formUrlEncode(), ContentType.Application.FormUrlEncoded))
        }
        val raw = response.bodyAsText()
        logger.info("TikTok token endpoint responded. status={}", response.status)
        val payload = runCatching { json.decodeFromString<TikTokTokenResponse>(raw) }
            .getOrElse {
                throw TikTokAuthException(
                    "TikTok token endpoint returned an unreadable response (HTTP ${response.status.value})."
                )
            }
        if (
            !response.status.isSuccess() ||
            payload.error != null ||
            payload.accessToken == null ||
            payload.refreshToken == null ||
            payload.openId == null
        ) {
            throw TikTokAuthException(
                "TikTok token request failed: ${payload.error ?: response.status.value} - " +
                    (payload.errorDescription ?: "unknown error")
            )
        }
        val now = Instant.now().epochSecond
        return StoredTokens(
            openId = payload.openId,
            accessToken = payload.accessToken,
            refreshToken = payload.refreshToken,
            accessTokenExpiresAt = now + (payload.expiresIn ?: 0),
            refreshTokenExpiresAt = now + (payload.refreshExpiresIn ?: 0),
        )
    }

    private fun mask(value: String): String =
        if (value.length < 9) "***" else "${value.take(4)}...${value.takeLast(4)}"

    companion object {
        private const val AUTHORIZE_URL = "https://www.tiktok.com/v2/auth/authorize/"
        private const val TOKEN_URL = "https://open.tiktokapis.com/v2/oauth/token/"
    }
}
