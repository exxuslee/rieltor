package com.rieltor.infrastructure.config

import com.rieltor.domain.model.StoredGoogleDriveTokens
import com.rieltor.domain.model.StoredThreadsTokens
import com.rieltor.domain.model.StoredTokens
import com.rieltor.domain.repository.GoogleDriveTokenRepository
import com.rieltor.domain.repository.SecretRepository
import com.rieltor.domain.repository.ThreadsTokenRepository
import com.rieltor.domain.repository.TikTokTokenRepository
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission

class JsonCredentialStore(
    private val path: Path,
    private val json: Json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    },
) : SecretRepository {
    private val lock = Any()

    /** Resolve legacy bindings while the service owns the settings lock, before workers start. */
    fun initialize() = synchronized(lock) {
        val tokens = read().tokens
        val profiles = setOf(IRYNA, KATERYNA)
        require(tokens.tikTokBindings.all { (profile, id) ->
            profile in profiles && id.isNotBlank() && tokens.tikTok[id]?.openId == id
        } && tokens.tikTokBindings.values.distinct().size == tokens.tikTokBindings.size) { "Invalid TikTok bindings" }
        require(tokens.threadsAccounts.all { (profile, token) -> profile in profiles && token.userId.isNotBlank() } &&
            tokens.threadsAccounts.values.distinctBy { it.userId }.size == tokens.threadsAccounts.size) { "Invalid Threads bindings" }
    }

    override fun get(name: String): String? = synchronized(lock) {
        read(migrate = false).secrets[name]
    }

    override fun putIfAbsent(name: String, value: String) {
        if (value.isBlank()) return
        synchronized(lock) {
            val current = read()
            if (name in current.secrets) return
            write(current.copy(secrets = current.secrets + (name to value)))
        }
    }

    internal fun saveTikTok(profile: String, tokens: StoredTokens, expected: StoredTokens? = null) = synchronized(lock) {
        val current = read()
        val stored = current.tokens
        require(tokens.openId.isNotBlank())
        check(stored.tikTokBindings.none { it.key != profile && it.value == tokens.openId }) { "Account already connected" }
        if (expected != null) check(expected.openId == tokens.openId &&
            stored.tikTokBindings[profile] == expected.openId && stored.tikTok[expected.openId] == expected) { "Binding changed" }
        write(current.copy(tokens = stored.copy(tikTok = stored.tikTok + (tokens.openId to tokens),
            tikTokBindings = stored.tikTokBindings + (profile to tokens.openId))))
    }

    internal fun boundTikTok(profile: String): StoredTokens? = synchronized(lock) {
        val stored = read().tokens
        stored.tikTokBindings[profile]?.let(stored.tikTok::get)
    }

    internal fun saveGoogleDrive(tokens: StoredGoogleDriveTokens) = synchronized(lock) {
        val current = read()
        write(current.copy(tokens = current.tokens.copy(googleDrive = tokens)))
    }

    internal fun loadGoogleDrive(): StoredGoogleDriveTokens? = synchronized(lock) {
        read().tokens.googleDrive
    }

    internal fun saveThreads(profile: String, tokens: StoredThreadsTokens, expected: StoredThreadsTokens? = null) = synchronized(lock) {
        val current = read()
        val bindings = current.tokens.threadsAccounts
        require(tokens.userId.isNotBlank())
        check(bindings.none { it.key != profile && it.value.userId == tokens.userId }) { "Account already connected" }
        if (expected != null) check(expected.userId == tokens.userId && bindings[profile] == expected) { "Binding changed" }
        write(current.copy(tokens = current.tokens.copy(threadsAccounts = bindings + (profile to tokens))))
    }

    internal fun loadThreads(profile: String): StoredThreadsTokens? = synchronized(lock) {
        read().tokens.threadsAccounts[profile]
    }

    private fun read(migrate: Boolean = true): CredentialFile {
        if (!Files.exists(path)) return CredentialFile(schemaVersion = 2)
        val content = Files.readString(path)
        if (content.isBlank()) return CredentialFile(schemaVersion = 2)
        val current = runCatching { json.decodeFromString<CredentialFile>(content) }
            .getOrElse { error("Cannot read credentials file '${path.toAbsolutePath()}': ${it.message}") }
        if (current.schemaVersion == 2 || !migrate) return current
        require(current.schemaVersion == 1)
        val old = current.tokens
        val id = old.latestTikTokOpenId?.takeIf { it in old.tikTok } ?: old.tikTok.keys.firstOrNull()
        return current.copy(schemaVersion = 2, tokens = old.copy(
            tikTokBindings = id?.let { mapOf(IRYNA to it) }.orEmpty(),
            threadsAccounts = old.threads?.let { mapOf(IRYNA to it) }.orEmpty(),
            latestTikTokOpenId = null, threads = null,
        )).also(::write)

    }

    private fun write(credentials: CredentialFile) {
        path.parent?.let(Files::createDirectories)
        val absolutePath = path.toAbsolutePath()
        val temporaryPath = absolutePath.resolveSibling("${absolutePath.fileName}.tmp")
        Files.writeString(temporaryPath, json.encodeToString(credentials) + System.lineSeparator())
        restrictFilePermissions(temporaryPath)
        try {
            Files.move(
                temporaryPath,
                absolutePath,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporaryPath, absolutePath, StandardCopyOption.REPLACE_EXISTING)
        }
        restrictFilePermissions(absolutePath)
    }

    private fun restrictFilePermissions(file: Path) {
        runCatching {
            Files.setPosixFilePermissions(
                file,
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            )
        }
    }
}

class JsonTikTokTokenRepository(private val store: JsonCredentialStore, private val profile: String = IRYNA) : TikTokTokenRepository {
    override fun save(tokens: StoredTokens) = store.saveTikTok(profile, tokens)
    override fun find(openId: String): StoredTokens? = load()?.takeIf { it.openId == openId }
    override fun load(): StoredTokens? = store.boundTikTok(profile)
    override fun refresh(previous: StoredTokens, next: StoredTokens) = store.saveTikTok(profile, next, previous)
}

class JsonGoogleDriveTokenRepository(private val store: JsonCredentialStore) : GoogleDriveTokenRepository {
    override fun save(tokens: StoredGoogleDriveTokens) = store.saveGoogleDrive(tokens)
    override fun load(): StoredGoogleDriveTokens? = store.loadGoogleDrive()
}

class JsonThreadsTokenRepository(private val store: JsonCredentialStore, private val profile: String = IRYNA) : ThreadsTokenRepository {
    override fun save(tokens: StoredThreadsTokens) = store.saveThreads(profile, tokens)
    override fun load(): StoredThreadsTokens? = store.loadThreads(profile)
    override fun refresh(previous: StoredThreadsTokens, next: StoredThreadsTokens) = store.saveThreads(profile, next, previous)
}

@Serializable
private data class CredentialFile(
    val schemaVersion: Int = 1,
    val secrets: Map<String, String> = emptyMap(),
    val tokens: CredentialTokens = CredentialTokens(),
)

@Serializable
private data class CredentialTokens(
    val tikTok: Map<String, StoredTokens> = emptyMap(),
    val tikTokBindings: Map<String, String> = emptyMap(),
    val threadsAccounts: Map<String, StoredThreadsTokens> = emptyMap(),
    val latestTikTokOpenId: String? = null,
    val googleDrive: StoredGoogleDriveTokens? = null,
    val threads: StoredThreadsTokens? = null,
)
