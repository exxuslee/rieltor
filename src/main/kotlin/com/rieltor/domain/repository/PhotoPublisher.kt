package com.rieltor.domain.repository

import com.rieltor.domain.model.PublishReceipt
import com.rieltor.domain.model.RepostDestination

interface PhotoPublisher {
    val profileId: String get() = "iryna"
    val accountId: String? get() = profileId
    val destination: RepostDestination
    val maxPhotoCount: Int
    /** Waits until this destination is ready before expensive media preparation starts. */
    suspend fun awaitPublishSlot() = Unit
    suspend fun publishAssigned(account: String, photoUrls: List<String>, caption: String?, beforeSend: () -> Unit): PublishReceipt {
        check(account == accountId) { "Binding changed" }
        beforeSend()
        return publish(photoUrls, caption)
    }

    suspend fun publishManual(account: String, photoUrls: List<String>, caption: String?, beforeSend: () -> Unit): PublishReceipt =
        publishAssigned(account, photoUrls, caption, beforeSend)

    suspend fun publish(photoUrls: List<String>, caption: String?): PublishReceipt
}

/** A definitive rejection from the publication endpoint permits retry of the same assignment. */
interface RepostRejected

/** The platform cannot currently accept another post. */
open class PublisherBackpressureException(message: String) : Exception(message)
