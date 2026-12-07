package com.rieltor.tools

import com.rieltor.application.worker.RepostWorker
import com.rieltor.di.applicationModules
import com.rieltor.domain.model.RepostDestination
import com.rieltor.infrastructure.config.IRYNA
import com.rieltor.infrastructure.config.JsonCredentialStore
import com.rieltor.infrastructure.config.JsonSettingsStore
import com.rieltor.infrastructure.config.KATERYNA
import com.rieltor.infrastructure.config.LocalSettings
import com.rieltor.infrastructure.config.SettingsInUseException
import com.rieltor.infrastructure.database.local.RoomDatabaseStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.basicAuth
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.koin.dsl.koinApplication
import java.nio.file.Files
import java.nio.file.Path

internal fun parseManualRepostId(args: Array<String>): Long {
    val id = args.singleOrNull()?.toLongOrNull()
    require(id != null && id > 0) {
        "Expected a positive adsTab.id"
    }
    return id
}

private val configJson = Json { ignoreUnknownKeys = true }

/** Use the same worker offline, or forward to the service when it owns the settings lock. */
internal fun runManualRepost(args: Array<String>, destination: RepostDestination) = runBlocking {
    val profile = args.getOrNull(1) ?: IRYNA
    require(args.size in 1..2 && profile in setOf(IRYNA, KATERYNA))
    val id = parseManualRepostId(arrayOf(args.first()))
    val root = Path.of(System.getenv("APP_PROJECT_ROOT") ?: ".").toAbsolutePath().normalize()
    val path = root.resolve("settings.json")
    val local = try { JsonSettingsStore(path) } catch (_: SettingsInUseException) { null }
    if (local != null) {
        local.use { settings ->
            val app = koinApplication { modules(applicationModules(settings)) }
            try {
                app.koin.get<RoomDatabaseStore>().use {
                    app.koin.get<HttpClient>().use {
                        app.koin.get<RepostWorker>().use { worker ->
                            println("$profile/$destination: listing=$id, status=${worker.repost(id, profile, destination).code}")
                        }
                    }
                }
            } finally { app.close() }
        }
        return@runBlocking
    }
    val settings = configJson.decodeFromString<LocalSettings>(Files.readString(path))
    val secrets = JsonCredentialStore(root.resolve(settings.secretsPath))
    val password = checkNotNull(secrets.get("CONNECT_${profile.uppercase()}_PASSWORD")) { "Missing profile password" }
    HttpClient(CIO) {
        followRedirects = false
        install(HttpTimeout) { requestTimeoutMillis = Long.MAX_VALUE }
    }.use { client ->
        val response = client.post("http://127.0.0.1:${settings.serverPort}/internal/repost/${destination.name.lowercase()}/$profile/$id") {
            basicAuth(profile, password)
        }
        val result = response.bodyAsText()
        check(response.status.isSuccess()) { result }
        println("$profile/$destination: listing=$id, status=$result")
    }
}
