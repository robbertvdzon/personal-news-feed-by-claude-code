package com.vdzon.newsfeedbackend.feed.api.dto

import com.fasterxml.jackson.annotation.JsonProperty
import com.vdzon.newsfeedbackend.feed.FeedItem
import java.time.Instant

/** Kleine artikelkaartjes voor MCP; volledige tekst uitsluitend via detaillezing. */
data class FeedItemSummaryDto(
    val id: String, val title: String, val titleNl: String, val shortSummary: String,
    val url: String?, val category: String, val source: String,
    @get:JsonProperty("isRead") @field:JsonProperty("isRead") @param:JsonProperty("isRead") val isRead: Boolean,
    val starred: Boolean, val liked: Boolean?, val createdAt: Instant, val mediaType: String,
)
data class FeedPageDto(val items: List<FeedItemSummaryDto>, val nextCursor: String?)
fun FeedItem.toSummaryDto() = FeedItemSummaryDto(id,title.take(500),titleNl.take(500),shortSummary.take(1200),url?.take(2000),category.take(200),source.take(200),isRead,starred,liked,createdAt,mediaType.take(30))
