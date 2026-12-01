package com.rieltor.infrastructure.config

import com.rieltor.domain.model.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

@Serializable
data class SlotReservation(val attemptId: String, val listingId: Long, val reservedAt: Long)

@Serializable
data class CaptionRotation(
    val nextStyle: RepostCaptionStyle = RepostCaptionStyle.STANDARD,
    val lastAttemptId: String? = null,
    val lastStyle: RepostCaptionStyle = RepostCaptionStyle.STANDARD,
    val nextConversationalVariant: ConversationalCaptionVariant = ConversationalCaptionVariant.DIRECT,
    val lastConversationalVariant: ConversationalCaptionVariant? = null,
    val nextBalancedVariant: BalancedCaptionVariant = BalancedCaptionVariant.STRUCTURED,
    val lastBalancedVariant: BalancedCaptionVariant? = null,
)

/** A Telegram chat and the forum topics to import from it. An empty list means the whole chat. */
@Serializable
data class MonitoredTelegramChat(
    val chatId: Long,
    val messageThreadIds: List<Long> = emptyList(),
    val name: String = "",
)

const val IRYNA = "iryna"
const val KATERYNA = "kateryna"

@Serializable
data class RepostProfile(
    val name: String = "Ірина",
    val repostContactPhone: String = "066-372-71-02",
    val connectedAt: Long? = null,
    val minIntervalMs: Long = 20 * 60_000,
    val maxMessagesPer24Hours: Int = 36,
    val threadsMaxMessagesPer24Hours: Int = 10,
    val tiktokEnabled: Boolean = true,
    val threadsEnabled: Boolean = false,
    val blockedUntil: Long = 0,
    /** TikTok reservations; retain the legacy field and history when upgrading. Failed sends also count. */
    val slotReservations: List<SlotReservation> = emptyList(),
    val threadsSlotReservations: List<SlotReservation> = emptyList(),
    val tiktokCaptionRotation: CaptionRotation = CaptionRotation(),
    val threadsCaptionRotation: CaptionRotation = CaptionRotation(),
) {
    fun enabled(destination: RepostDestination) =
        if (destination == RepostDestination.TIKTOK) tiktokEnabled else threadsEnabled
}

internal fun defaultProfiles(iryna: RepostProfile = RepostProfile()) = mapOf(
    IRYNA to iryna,
    KATERYNA to RepostProfile(name = "Катерина", repostContactPhone = "050-971-83-79",
        tiktokEnabled = false, threadsEnabled = false, minIntervalMs = iryna.minIntervalMs,
        maxMessagesPer24Hours = iryna.maxMessagesPer24Hours, threadsMaxMessagesPer24Hours = iryna.threadsMaxMessagesPer24Hours),
)

@Serializable
data class LocalSettings(
    val schemaVersion: Int = 2,
    val profiles: Map<String, RepostProfile> = defaultProfiles(),
    val generation: Long = 0,
    val stabilityWindowMinutes: Long = 20,
    val topicTypeMapping: Map<String, String> = emptyMap(),
    val topicNames: Map<String, String> = emptyMap(),
    val uahPerUsd: Double = 45.0,
    val usdPerEur: Double = 1.1,
    val driveFileDelayMs: Long = 500,
    val driveJobDelayMin: Long = 1,
    val driveMaxAttempts: Int = 5,
    val driveRetryBaseMs: Long = 60_000,
    val maxCatalogPhotos: Int = 50,
    val serverPort: Int = 8383,
    val databasePath: String = "rieltor.db",
    val secretsPath: String = "secrets.json",
    val mediaDirectory: String = "media",
    val tikTokMode: String = "POST",
    val tikTokDailyLimitCooldownHours: Long = 8,
    val repostMaxPhotoCount: Int = 10,
    val telegramListingBotMaxPhotoCount: Int = 100,
    val monitoredTelegramChats: List<MonitoredTelegramChat> = emptyList(),
)

class SettingsInUseException : IllegalStateException("settings.json is owned by another process")

/** The process lock covers JSON state and workers sharing its database. */
class JsonSettingsStore(val path: Path, defaults: LocalSettings = LocalSettings()) : AutoCloseable {
    private val json = Json { prettyPrint = true; encodeDefaults = true; ignoreUnknownKeys = true }
    private val lockChannel: FileChannel
    private val processLock: java.nio.channels.FileLock
    private var state: LocalSettings
    private var writeFailed = false

    init {
        path.toAbsolutePath().parent.let(Files::createDirectories)
        lockChannel = FileChannel.open(
            path.resolveSibling("${path.fileName}.lock"),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE
        )
        try {
            processLock = try { lockChannel.tryLock() } catch (_: java.nio.channels.OverlappingFileLockException) { null }
                ?: throw SettingsInUseException()
            val file = if (Files.exists(path)) json.parseToJsonElement(Files.readString(path)).jsonObject else null
            val legacy = file != null && (file["schemaVersion"]?.jsonPrimitive?.int ?: 1) == 1
            state = when {
                file == null -> defaults
                legacy -> json.decodeFromJsonElement<LocalSettings>(file).copy(schemaVersion = 2,
                    profiles = defaultProfiles(json.decodeFromJsonElement<RepostProfile>(file)))
                else -> json.decodeFromJsonElement(file)
            }
            validate(state)
            if (file == null || legacy) persist(state)
        } catch (error: Throwable) {
            lockChannel.close(); throw error
        }
    }

    @Synchronized
    fun snapshot(): LocalSettings = state

    @Synchronized
    fun update(change: (LocalSettings) -> LocalSettings) {
        check(!writeFailed) { "Settings persistence failed; restart after restoring settings.json" }
        val next = change(state).copy(generation = state.generation + 1)
        validate(next)
        try {
            persist(next); state = next
        } catch (error: Throwable) {
            writeFailed = true; throw error
        }
    }

    @Synchronized
    fun profile(id: String = IRYNA) = state.profiles.getValue(id)

    fun updateProfile(id: String = IRYNA, change: (RepostProfile) -> RepostProfile) =
        update { it.copy(profiles = it.profiles + (id to change(it.profiles.getValue(id)))) }

    @Synchronized
    fun waitMillis(
        now: Long, destination: RepostDestination = RepostDestination.TIKTOK, profileId: String = IRYNA,
    ): Long {
        check(!writeFailed) { "Settings storage unavailable" }
        val profile = profile(profileId)
        val max = if (destination == RepostDestination.TIKTOK) profile.maxMessagesPer24Hours else profile.threadsMaxMessagesPer24Hours
        val interval = if (destination == RepostDestination.TIKTOK) profile.minIntervalMs else 0
        val reservations = reservations(destination, profileId)
        val active = reservations.filter { it.reservedAt > now - REPOST_WINDOW_MS }
        val quota = if (active.size >= max) active.sortedBy { it.reservedAt }[active.size - max].reservedAt + REPOST_WINDOW_MS else 0
        val spacing = (reservations.maxOfOrNull { it.reservedAt } ?: -interval) + interval
        val blockedUntil = if (destination == RepostDestination.TIKTOK) profile.blockedUntil else 0
        return (maxOf(blockedUntil, quota, spacing) - now).coerceAtLeast(0)
    }

    @Synchronized
    fun reserve(
        attemptId: String, listingId: Long, now: Long,
        destination: RepostDestination = RepostDestination.TIKTOK, profileId: String = IRYNA,
        renew: Boolean = false,
    ): Long {
        if (!renew && reservations(destination, profileId).any { it.attemptId == attemptId && it.reservedAt > now - REPOST_WINDOW_MS }) return 0
        val wait = waitMillis(now, destination, profileId)
        if (wait > 0) return wait
        val reservation = SlotReservation(attemptId, listingId, now)
        updateProfile(profileId) {
            it.copy(
                slotReservations = retainedReservations(it.slotReservations, now).filterNot { r -> destination == RepostDestination.TIKTOK && r.attemptId == attemptId } +
                    if (destination == RepostDestination.TIKTOK) listOf(reservation) else emptyList(),
                threadsSlotReservations = retainedReservations(it.threadsSlotReservations, now).filterNot { r -> destination == RepostDestination.THREADS && r.attemptId == attemptId } +
                    if (destination == RepostDestination.THREADS) listOf(reservation) else emptyList(),
            )
        }
        return 0
    }

    private fun reservations(destination: RepostDestination, profileId: String) = when (destination) {
        RepostDestination.TIKTOK -> profile(profileId).slotReservations
        RepostDestination.THREADS -> profile(profileId).threadsSlotReservations
    }

    /** Called after local validation and publisher backpressure, immediately before sending. */
    @Synchronized
    fun reserveCaption(attemptId: String, destination: RepostDestination, profileId: String = IRYNA): RepostCaptionSelection {
        check(!writeFailed) { "Settings storage unavailable" }
        require(attemptId.isNotBlank())
        val profile = profile(profileId)
        val rotation = when (destination) {
            RepostDestination.TIKTOK -> profile.tiktokCaptionRotation
            RepostDestination.THREADS -> profile.threadsCaptionRotation
        }
        if (rotation.lastAttemptId == attemptId) {
            return RepostCaptionSelection(rotation.lastStyle, rotation.lastConversationalVariant, rotation.lastBalancedVariant)
        }
        val style = rotation.nextStyle
        val variant = rotation.nextConversationalVariant.takeIf { style == RepostCaptionStyle.CONVERSATIONAL }
        val balancedVariant = rotation.nextBalancedVariant.takeIf { style == RepostCaptionStyle.BALANCED }
        val next = rotation.copy(
            nextStyle = style.next(), lastAttemptId = attemptId, lastStyle = style,
            nextConversationalVariant = variant?.next() ?: rotation.nextConversationalVariant,
            lastConversationalVariant = variant,
            nextBalancedVariant = balancedVariant?.next() ?: rotation.nextBalancedVariant,
            lastBalancedVariant = balancedVariant,
        )
        updateProfile(profileId) {
            when (destination) {
                RepostDestination.TIKTOK -> it.copy(tiktokCaptionRotation = next)
                RepostDestination.THREADS -> it.copy(threadsCaptionRotation = next)
            }
        }
        return RepostCaptionSelection(style, variant, balancedVariant)
    }

    private fun retainedReservations(reservations: List<SlotReservation>, now: Long): List<SlotReservation> {
        // Keep the latest reservation even outside the daily window: TikTok's configured interval may be longer.
        val latest = reservations.maxOfOrNull { it.reservedAt }
        return reservations.filter { it.reservedAt > now - REPOST_WINDOW_MS || it.reservedAt == latest }
    }

    private fun validate(value: LocalSettings) {
        require(value.uahPerUsd.isFinite() && value.uahPerUsd > 0 && value.usdPerEur.isFinite() && value.usdPerEur > 0)
        require(value.schemaVersion == 2 && value.stabilityWindowMinutes >= 20)
        require(value.profiles.keys == setOf(IRYNA, KATERYNA))
        value.profiles.values.forEach {
            require(it.name.isNotBlank() && it.repostContactPhone.isNotBlank())
            require(it.minIntervalMs >= 0 && it.maxMessagesPer24Hours > 0 && it.threadsMaxMessagesPer24Hours > 0)
        }
        require(value.driveMaxAttempts > 0 && value.driveRetryBaseMs > 0 && value.maxCatalogPhotos in 1..1000)
        require(value.driveFileDelayMs >= 0 && value.driveJobDelayMin >= 0)
        require(value.serverPort in 1..65535)
        require(value.databasePath.isNotBlank() && value.secretsPath.isNotBlank() && value.mediaDirectory.isNotBlank())
        require(value.tikTokMode.uppercase() in setOf("POST", "DRAFT"))
        require(value.tikTokDailyLimitCooldownHours in 1..48)
        require(value.repostMaxPhotoCount in 1..35)
        require(value.telegramListingBotMaxPhotoCount in 1..1000)
        require(value.monitoredTelegramChats.map { it.chatId }.distinct().size == value.monitoredTelegramChats.size)
        require(value.monitoredTelegramChats.all { chat ->
            chat.messageThreadIds.all { it > 0 } && chat.messageThreadIds.distinct().size == chat.messageThreadIds.size
        })
        require(value.topicTypeMapping.all { (key, type) -> key.matches(Regex("-?\\d+:\\d+")) && CatalogCodes.normalizeType(type) in CatalogCodes.types })
    }

    private fun persist(value: LocalSettings) {
        val temporary = path.resolveSibling("${path.fileName}.tmp")
        val bytes = json.encodeToString(value).toByteArray()
        FileChannel.open(
            temporary,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE
        ).use {
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) it.write(buffer)
            it.force(true)
        }
        if (Files.exists(path)) Files.copy(
            path,
            path.resolveSibling("${path.fileName}.bak"),
            StandardCopyOption.REPLACE_EXISTING
        )
        Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    override fun close() {
        processLock.release(); lockChannel.close()
    }

    private companion object {
        const val REPOST_WINDOW_MS = 86_400_000L
    }
}
