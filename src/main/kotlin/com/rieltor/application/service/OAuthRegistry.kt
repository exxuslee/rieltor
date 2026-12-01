package com.rieltor.application.service

import com.rieltor.application.port.OAuthProvider
import com.rieltor.infrastructure.config.JsonSettingsStore
import com.rieltor.infrastructure.config.KATERYNA
import com.rieltor.infrastructure.oauth.OAuthStateStore
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory

class OAuthRegistry(
    private val providers: Map<Pair<String, String>, OAuthProvider>,
    private val settings: JsonSettingsStore,
    private val states: OAuthStateStore = OAuthStateStore(),
) {
    fun supports(profile: String, service: String) = (profile to service) in providers

    fun start(profile: String, service: String, browser: String): String {
        val provider = providers.getValue(profile to service)
        return provider.authorizeUrl(states.issue(profile, service, browser))
    }

    data class Result(val profile: String, val connected: Boolean)

    suspend fun complete(service: String, state: String, browser: String, code: String?): Result? {
        val profile = states.consume(state, service, browser) ?: return null
        val provider = providers.getValue(profile to service)
        if (code.isNullOrBlank()) return Result(profile, false)
        return try {
            provider.exchangeCode(code)
            if (profile == KATERYNA) settings.updateProfile(profile) {
                it.copy(connectedAt = it.connectedAt ?: System.currentTimeMillis(),
                    tiktokEnabled = it.tiktokEnabled || service == "tiktok", threadsEnabled = it.threadsEnabled || service == "threads")
            }
            Result(profile, true)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            LoggerFactory.getLogger(javaClass).warn("Connection failed for {}/{}: {}", profile, service, e.javaClass.simpleName)
            Result(profile, false)
        }
    }
}
