package com.rieltor.infrastructure.oauth

import com.rieltor.application.port.OAuthProvider
import com.rieltor.application.service.OAuthRegistry
import com.rieltor.domain.model.StoredThreadsTokens
import com.rieltor.infrastructure.config.*
import com.rieltor.web.routing.oauthRoutes
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import java.nio.file.Files
import kotlin.test.*

class ProfileOAuthTest {
    @Test fun `five buttons authorize only their profile and callback consumes bound state`() {
        val dir = Files.createTempDirectory("profile-auth")
        val credentials = JsonCredentialStore(dir.resolve("secrets.json"))
        JsonSettingsStore(dir.resolve("settings.json")).use { settings ->
            val calls = mutableListOf<Pair<String, String>>()
            val cards = listOf(IRYNA to "google", IRYNA to "tiktok", IRYNA to "threads",
                KATERYNA to "tiktok", KATERYNA to "threads")
            val providers = cards.associateWith { card ->
                object : OAuthProvider {
                    override val id = card.second
                    override val title = id
                    override fun authorizeUrl(state: String) = "https://provider.example/login?state=$state"
                    override suspend fun exchangeCode(code: String): String {
                        if (id == "threads") JsonThreadsTokenRepository(credentials, card.first)
                            .save(StoredThreadsTokens(code, "token-$code", 500))
                        calls += card
                        return code
                    }
                }
            }
            for (profile in listOf(IRYNA, KATERYNA)) credentials.putIfAbsent("CONNECT_${profile.uppercase()}_PASSWORD", "$profile-pass")
            testApplication {
                application { routing { oauthRoutes(OAuthRegistry(providers, settings), credentials) } }
                val browser = createClient { followRedirects = false }
                assertEquals(HttpStatusCode.NotFound, browser.get("/auth/google/login?profile=kateryna").status)
                for ((profile, service) in cards + (KATERYNA to "threads") + (KATERYNA to "threads")) {
                    val login = "/auth/$service/login?profile=$profile"
                    assertEquals(HttpStatusCode.Unauthorized, browser.get(login).status)
                    val other = if (profile == IRYNA) KATERYNA else IRYNA
                    assertEquals(HttpStatusCode.Unauthorized, browser.get(login) { basicAuth(other, "$other-pass") }.status)
                    val response = browser.get(login) { basicAuth(profile, "$profile-pass") }
                    val state = Url(response.headers[HttpHeaders.Location]!!).parameters["state"]!!
                    val cookie = response.headers[HttpHeaders.SetCookie]!!.substringBefore(';')
                    val occupied = calls.count { it == (KATERYNA to "threads") } >= 2
                    val code = if (occupied) "iryna-2" else "$profile-${calls.size}"
                    val callback = "/auth/$service/callback?state=$state&code=$code"
                    assertEquals(HttpStatusCode.Unauthorized, browser.get(callback).status)
                    assertEquals(HttpStatusCode.Unauthorized, browser.get(callback.replace("/$service/", "/other/")) {
                        header(HttpHeaders.Cookie, cookie)
                    }.status)
                    val redirect = browser.get(callback) { header(HttpHeaders.Cookie, cookie) }
                    val result = if (occupied) "failed" else "connected"
                    assertTrue(redirect.headers[HttpHeaders.Location]!!.endsWith("?result=$result#$profile-$service"))
                    assertEquals(HttpStatusCode.Unauthorized, browser.get(callback) { header(HttpHeaders.Cookie, cookie) }.status)
                }
                assertEquals(cards + (KATERYNA to "threads"), calls)
                assertEquals("iryna-2", JsonThreadsTokenRepository(credentials, IRYNA).load()?.userId)
                assertEquals("kateryna-5", JsonThreadsTokenRepository(credentials, KATERYNA).load()?.userId)
                assertNotNull(settings.profile(KATERYNA).connectedAt)
            }
        }
    }
}
