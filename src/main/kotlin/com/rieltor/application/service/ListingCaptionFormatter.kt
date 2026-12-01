package com.rieltor.application.service

import com.rieltor.domain.model.ListingMessage
import com.rieltor.domain.model.MediaTextOverlay

/** Presentation of already prepared public content; no source parsing. */
class ListingCaptionFormatter {
    fun format(listing: ListingMessage?): String? {
        listing ?: return null
        val governmentPrograms = listing.governmentPrograms?.takeIf(String::isNotBlank)

        return buildList {
            add("$TITLE_PREFIX${listing.title}")
            listing.address?.let { add("📍 $it") }
            add("💰 ${listing.price}")
            if (listing.keyParameters.isNotEmpty()) {
                add("")
                listing.keyParameters.forEach { add("$ITEM_PREFIX$it") }
            }
            if (listing.additionalParameters.isNotEmpty()) {
                add("")
                listing.additionalParameters.forEach(::add)
            }
            governmentPrograms?.let { add("🏦 $it") }
            listing.registration?.let { add("📄 $it") }
            add("")
            add("🤙 ${listing.phone} ${listing.contactName}")
            add("")
            add(listing.hashtags.joinToString(" "))
        }.joinToString("\n")
    }

    fun photoOverlay(listing: ListingMessage?): MediaTextOverlay? = listing?.let {
        MediaTextOverlay(it.title, it.price, "${it.phone} ${it.contactName}")
    }

    private companion object {
        const val TITLE_PREFIX = "🏠 "
        const val ITEM_PREFIX = "• "
    }
}
