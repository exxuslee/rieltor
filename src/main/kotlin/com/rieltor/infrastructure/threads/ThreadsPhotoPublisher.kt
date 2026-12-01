package com.rieltor.infrastructure.threads

import com.rieltor.domain.model.PublishReceipt
import com.rieltor.domain.model.RepostDestination
import com.rieltor.domain.repository.PhotoPublisher
import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds

class ThreadsPhotoPublisher(
    private val httpClient: HttpClient,
    private val auth: ThreadsAuthService,
    private val json: Json,
    private val statusPollDelayMillis: Long = 15_000,
    private val maxStatusAttempts: Int = 20,
    private val includeCatalogLink: () -> Boolean = { Random.nextInt(10) == 0 },
    override val profileId: String = "iryna",
) : PhotoPublisher {
    override val accountId get() = auth.accountId()
    private val logger = LoggerFactory.getLogger(javaClass)
    override val destination = RepostDestination.THREADS
    override val maxPhotoCount = MAX_PHOTO_COUNT

    override suspend fun publish(photoUrls: List<String>, caption: String?): PublishReceipt =
        publishAssigned(checkNotNull(accountId), photoUrls, caption) {}

    override suspend fun publishAssigned(account: String, photoUrls: List<String>, caption: String?, beforeSend: () -> Unit): PublishReceipt {
        require(photoUrls.isNotEmpty()) { "At least one photo URL is required." }
        require(photoUrls.size <= maxPhotoCount) { "Threads accepts at most $maxPhotoCount photos per carousel." }
        val token = auth.validAccessToken(account)
        logger.info("Threads publishing started. photoCount={}", photoUrls.size)
        val description = caption.orEmpty().trim().take(MAX_TEXT_LENGTH)
        val catalogUrl = if (includeCatalogLink()) CATALOG_URL else ""
        val withCatalog = listOf(description, catalogUrl).filter(String::isNotBlank).joinToString("\n\n")
        val text = if (catalogUrl.isNotBlank() && withCatalog.length <= MAX_TEXT_LENGTH) withCatalog else description
        val containerId = if (photoUrls.size == 1) {
            createContainer(token, "IMAGE", mapOf("image_url" to photoUrls.single(), "text" to text))
        } else {
            val children = photoUrls.map { imageUrl ->
                createContainer(
                    token,
                    "IMAGE",
                    mapOf("image_url" to imageUrl, "is_carousel_item" to "true"),
                ).also { waitUntilReady(it, token) }
            }
            createContainer(
                token,
                "CAROUSEL",
                mapOf("children" to children.joinToString(","), "text" to text),
            )
        }
        waitUntilReady(containerId, token)
        beforeSend()
        val response = httpClient.post("$GRAPH_URL/me/threads_publish") {
            parameter("creation_id", containerId)
            parameter("access_token", token)
        }
        val published = decodeId(
            response.status.value, response.bodyAsText(), response.status.isSuccess(), "publish", token
        )
        logger.info("Threads publishing completed. publishId={}", published)

        return PublishReceipt(
            publishId = published,
            creatorName = account,
            privacyLevel = "PROFILE_DEFAULT",
            destination = destination,
        )
    }

    private fun formatDescription(caption: String?): String {
        val body = caption.orEmpty().replace(HASHTAG, "")
            .lines().joinToString("\n") { it.trimEnd() }.trim()
            .take(MAX_TEXT_LENGTH - TOPIC_TAG.length - 2).trimEnd()
        return listOf(body, TOPIC_TAG).filter(String::isNotBlank).joinToString("\n\n")
    }

    private suspend fun createContainer(token: String, mediaType: String, values: Map<String, String>): String {
        val response = httpClient.post("$GRAPH_URL/me/threads") {
            parameter("media_type", mediaType)
            values.filterValues(String::isNotBlank).forEach { (name, value) -> parameter(name, value) }
            parameter("access_token", token)
        }
        return decodeId(
            response.status.value,
            response.bodyAsText(),
            response.status.isSuccess(),
            "container creation mediaType=$mediaType",
            token
        )
    }

    private suspend fun waitUntilReady(containerId: String, token: String) {
        repeat(maxStatusAttempts) { attempt ->
            val response = httpClient.get("$GRAPH_URL/$containerId") {
                parameter("fields", "status,error_message")
                parameter("access_token", token)
            }
            val payload = runCatching { json.decodeFromString<ThreadsContainerStatus>(response.bodyAsText()) }
                .getOrElse { throw ThreadsAuthException("Threads container status returned an unreadable response (HTTP ${response.status.value}).") }
            if (!response.status.isSuccess() || payload.error != null) {
                failResponse(response.status.value, "container status", payload.error, token)
            }
            when (payload.status) {
                "FINISHED" -> {
//                    logger.info(
//                        "Threads container status. containerId={}, attempt={}, status={}",
//                        containerId,
//                        attempt + 1,
//                        payload.status,
//                    )
                    return
                }

                "ERROR", "EXPIRED" -> {
                    logger.warn(
                        "Threads container status. containerId={}, attempt={}, status={}",
                        containerId,
                        attempt + 1,
                        payload.status,
                    )
                    throw ThreadsAuthException(
                        "Threads media container ${payload.status}: ${
                            safe(
                                payload.errorMessage ?: "unknown error",
                                token
                            )
                        }"
                    )
                }
            }
            if (attempt + 1 < maxStatusAttempts) delay(statusPollDelayMillis.milliseconds)
        }
        throw ThreadsAuthException("Threads media container did not become ready in time.")
    }

    private fun decodeId(status: Int, raw: String, success: Boolean, operation: String, token: String): String {
        val payload = runCatching { json.decodeFromString<ThreadsIdResponse>(raw) }
            .getOrElse { throw ThreadsAuthException("Threads $operation returned an unreadable response (HTTP $status).") }
        if (!success || payload.error != null || payload.id.isNullOrBlank()) {
            failResponse(status, operation, payload.error, token)
        }
        return payload.id
    }

    private fun failResponse(status: Int, operation: String, error: ThreadsApiError?, token: String): Nothing {
        val details = "operation=$operation, HTTP=$status, type=${safe(error?.type.orEmpty(), token)}, " +
                "code=${error?.code}, subcode=${error?.errorSubcode}, transient=${error?.isTransient}, " +
                "traceId=${
                    safe(
                        error?.traceId.orEmpty(),
                        token
                    )
                }, message=${safe(error?.message ?: "Missing response id or API error", token)}"
        logger.warn("Threads API request failed. {}", details)
        if (operation == "publish" && status in setOf(400, 401, 403, 429) && error != null && error.isTransient != true)
            throw ThreadsRejectedException("Threads request failed: $details")
        throw ThreadsAuthException("Threads request failed: $details")
    }

    private fun safe(value: String, token: String): String = value
        .replace(token, "[REDACTED]")
        .replace(Regex("https?://[^\\s]+"), "[URL]")
        .replace('\n', ' ').replace('\r', ' ').take(1000)

    private companion object {
        const val GRAPH_URL = "https://graph.threads.net/v1.0"
        const val MAX_PHOTO_COUNT = 20
        const val MAX_TEXT_LENGTH = 500
        const val TOPIC_TAG = "#нерухомість"
        val HASHTAG = Regex("(?<!\\S)#[\\p{L}\\p{M}\\p{N}_]+")
        const val CATALOG_URL = "https://rieltor.dpdns.org/catalog"
    }
}

private class ThreadsRejectedException(message: String) : ThreadsAuthException(message), com.rieltor.domain.repository.RepostRejected
