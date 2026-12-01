package com.rieltor.infrastructure.config

import com.rieltor.domain.model.StoredGoogleDriveTokens
import com.rieltor.domain.model.StoredThreadsTokens
import com.rieltor.domain.model.StoredTokens
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class JsonCredentialStoreTest {
    @Test
    fun `stores secrets and all oauth tokens in one json file`() {
        val path = Files.createTempDirectory("rieltor-credentials-test").resolve("secrets.json")
        val store = JsonCredentialStore(path)
        val tikTok = JsonTikTokTokenRepository(store)
        val google = JsonGoogleDriveTokenRepository(store)
        val threads = JsonThreadsTokenRepository(store)

        store.putIfAbsent("secret", "first")
        store.putIfAbsent("secret", "second")
        val tikTokTokens = StoredTokens("open", "access", "refresh", 100, 200)
        val googleTokens = StoredGoogleDriveTokens("google-access", "google-refresh", 300)
        val threadsTokens = StoredThreadsTokens("user", "threads-access", 400)
        tikTok.save(tikTokTokens)
        google.save(googleTokens)
        threads.save(threadsTokens)

        val reloaded = JsonCredentialStore(path)
        assertEquals("first", reloaded.get("secret"))
        assertEquals(tikTokTokens, JsonTikTokTokenRepository(reloaded).load())
        assertEquals(tikTokTokens, JsonTikTokTokenRepository(reloaded).find("open"))
        assertEquals(googleTokens, JsonGoogleDriveTokenRepository(reloaded).load())
        assertEquals(threadsTokens, JsonThreadsTokenRepository(reloaded).load())
        assertTrue(Files.readString(path).contains("\"schemaVersion\": 2"))
    }
    @Test fun `legacy accounts migrate once and stale refresh cannot undo a reconnection`() {
        val path = Files.createTempDirectory("legacy-bindings").resolve("secrets.json")
        val old = StoredTokens("active", "a", "r", 100, 200)
        val unused = old.copy(openId = "inactive")
        val google = StoredGoogleDriveTokens("g", "r", 100)
        val threads = StoredThreadsTokens("threads-a", "t", 100)
        val json = kotlinx.serialization.json.Json
        Files.writeString(path, """{"schemaVersion":1,"tokens":{
            "latestTikTokOpenId":"active","tikTok":${json.encodeToString(listOf(unused, old).associateBy { it.openId })},
            "googleDrive":${json.encodeToString(google)},"threads":${json.encodeToString(threads)}
        }}""")
        val store = JsonCredentialStore(path)
        val a = JsonTikTokTokenRepository(store, IRYNA)
        val b = JsonTikTokTokenRepository(store, KATERYNA)
        assertEquals(old, a.load())
        assertEquals(null, b.load())
        kotlin.test.assertFails { b.save(old) }
        b.save(old.copy(openId = "second"))
        a.save(old.copy(openId = "replacement"))
        kotlin.test.assertFails { a.refresh(old, old.copy(accessToken = "stale")) }
        assertEquals("replacement", a.load()?.openId)
        val reload = JsonCredentialStore(path)
        assertEquals("second", JsonTikTokTokenRepository(reload, KATERYNA).load()?.openId)
        assertEquals(threads, JsonThreadsTokenRepository(reload, IRYNA).load())
        assertEquals(google, JsonGoogleDriveTokenRepository(reload).load())
    }

}
