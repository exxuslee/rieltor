package com.rieltor.infrastructure.oauth

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OAuthStateStoreTest {
    @Test
    fun `state is valid only once`() {
        val store = OAuthStateStore { 1_000L }
        val state = store.issue("iryna", "threads", "browser")

        assertTrue(store.consume(state, "threads", "browser") == "iryna")
        assertFalse(store.consume(state, "threads", "browser") != null)
    }

    @Test
    fun `state expires after ten minutes`() {
        var now = 1_000L
        val store = OAuthStateStore { now }
        val state = store.issue("iryna", "threads", "browser")

        now += 601

        assertFalse(store.consume(state, "threads", "browser") != null)
    }
}
