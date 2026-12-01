package com.rieltor.infrastructure.oauth

import java.time.Instant
import java.util.*
import java.util.concurrent.ConcurrentHashMap

class OAuthStateStore(
    private val nowEpochSeconds: () -> Long = { Instant.now().epochSecond },
) {
    private data class Pending(val profile: String, val service: String, val browser: String, val issued: Long)
    private val states = ConcurrentHashMap<String, Pending>()

    fun issue(profile: String, service: String, browser: String): String {
        val now = nowEpochSeconds()
        states.entries.removeIf { (_, issuedAt) -> now - issuedAt.issued > STATE_TTL_SECONDS }
        return UUID.randomUUID().toString().also { state ->
            states[state] = Pending(profile, service, browser, now)
        }
    }

    fun consume(state: String, service: String, browser: String): String? {
        val pending = states[state] ?: return null
        if (pending.service != service || pending.browser != browser || !states.remove(state, pending)) return null
        return pending.profile.takeIf { nowEpochSeconds() - pending.issued <= STATE_TTL_SECONDS }
    }

    private companion object {
        const val STATE_TTL_SECONDS = 10 * 60L
    }
}
