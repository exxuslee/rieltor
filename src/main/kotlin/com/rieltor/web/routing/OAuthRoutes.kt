package com.rieltor.web.routing

import com.rieltor.application.service.OAuthRegistry
import com.rieltor.application.worker.RepostWorker
import com.rieltor.domain.repository.SecretRepository
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import com.rieltor.domain.model.RepostDestination
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

private suspend fun ApplicationCall.authorized(profile: String, secrets: SecretRepository): Boolean {
    val password = secrets.get("CONNECT_${profile.uppercase()}_PASSWORD")
    val expected = "Basic " + Base64.getEncoder().encodeToString("$profile:$password".toByteArray())
    if (!password.isNullOrBlank() && MessageDigest.isEqual(expected.toByteArray(),
            request.headers[HttpHeaders.Authorization].orEmpty().toByteArray())) return true
    response.headers.append(HttpHeaders.WWWAuthenticate, "Basic realm=\"Rieltor $profile\", charset=\"UTF-8\"")
    respondText("Введіть ім’я профілю та пароль для підключення.", status = HttpStatusCode.Unauthorized)
    return false
}

fun Route.oauthRoutes(registry: OAuthRegistry, secrets: SecretRepository) {
    get("/auth/{service}/login") {
        val service = call.parameters["service"].orEmpty()
        val profile = call.request.queryParameters["profile"].orEmpty()
        if (!registry.supports(profile, service)) return@get call.respond(HttpStatusCode.NotFound)
        if (!call.authorized(profile, secrets)) return@get
        val browser = UUID.randomUUID().toString()
        val url = registry.start(profile, service, browser)
        // A separate cookie per flow allows two tabs to connect the same provider independently.
        val state = Url(url).parameters["state"]!!
        call.response.cookies.append(Cookie("oauth-$state", browser, maxAge = 600, path = "/auth/$service/callback",
            secure = true, httpOnly = true, extensions = mapOf("SameSite" to "Lax")))
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        call.respondRedirect(url)
    }

    get("/auth/{service}/callback") {
        val service = call.parameters["service"].orEmpty()
        val query = call.request.queryParameters
        val state = query["state"].orEmpty()
        val result = registry.complete(service, state, call.request.cookies["oauth-$state"].orEmpty(),
            query["code"].takeIf { query["error"] == null })
            ?: return@get call.respondText("Посилання недійсне або вже використане.", status = HttpStatusCode.Unauthorized)
        val card = "${result.profile}-$service"
        val status = if (result.connected) "connected" else "failed"
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        call.respondRedirect("https://rieltor.dpdns.org/connect.html?result=$status#$card")
    }

}

fun Route.manualRepostRoute(registry: OAuthRegistry, secrets: SecretRepository, worker: RepostWorker) {
    // The production reverse proxy excludes this local operator endpoint.
    post("/internal/repost/{service}/{profile}/{id}") {
        if (call.request.local.remoteAddress !in setOf("127.0.0.1", "::1", "0:0:0:0:0:0:0:1"))
            return@post call.respond(HttpStatusCode.NotFound)
        val profile = call.parameters["profile"].orEmpty()
        val service = call.parameters["service"].orEmpty()
        val destination = RepostDestination.entries.firstOrNull { it.name.lowercase() == service }
            ?: return@post call.respond(HttpStatusCode.NotFound)
        if (!registry.supports(profile, service)) return@post call.respond(HttpStatusCode.NotFound)
        if (!call.authorized(profile, secrets)) return@post
        val id = call.parameters["id"]?.toLongOrNull()?.takeIf { it > 0 } ?: return@post call.respond(HttpStatusCode.BadRequest)
        try { call.respondText(worker.repost(id, profile, destination).code) }
        catch (e: IllegalStateException) { call.respondText(e.message.orEmpty(), status = HttpStatusCode.Conflict) }
    }
}
