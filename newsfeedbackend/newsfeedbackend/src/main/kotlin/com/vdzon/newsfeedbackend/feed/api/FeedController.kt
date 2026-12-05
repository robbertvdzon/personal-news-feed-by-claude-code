package com.vdzon.newsfeedbackend.feed.api

import com.vdzon.newsfeedbackend.feed.FeedService
import com.vdzon.newsfeedbackend.feed.api.dto.FeedItemDto
import com.vdzon.newsfeedbackend.feed.api.dto.toDto
import com.vdzon.newsfeedbackend.common.FeedbackBody
import com.vdzon.newsfeedbackend.common.SecurityHelpers
import org.slf4j.LoggerFactory
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.http.CacheControl
import org.springframework.http.ResponseEntity
import com.vdzon.newsfeedbackend.feed.api.dto.FeedItemSummaryDto
import com.vdzon.newsfeedbackend.feed.api.dto.FeedPageDto
import com.vdzon.newsfeedbackend.feed.api.dto.toSummaryDto
import com.vdzon.newsfeedbackend.common.BadRequestException
import com.vdzon.newsfeedbackend.common.NotFoundException
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/feed")
class FeedController(private val service: FeedService) {

    private val log = LoggerFactory.getLogger(javaClass)
    private fun user(): String = SecurityHelpers.currentUsername()

    @GetMapping
    fun list(): List<FeedItemDto> = service.list(user()).map { it.toDto() }

    @GetMapping("/page")
    fun page(@RequestParam(defaultValue="25") limit: String, @RequestParam(required=false) cursor: String?): ResponseEntity<FeedPageDto> {
        val count=limit.toIntOrNull() ?: throw BadRequestException("Ongeldige paginalimiet")
        val page=service.page(user(),cursor,count)
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(FeedPageDto(page.items.map { it.toSummaryDto() },page.nextCursor))
    }

    @GetMapping("/{id}")
    fun detail(@PathVariable id: String): ResponseEntity<FeedItemDto> = ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(
        (service.get(user(),id) ?: throw NotFoundException("Feed-item niet gevonden")).toDto())

    @DeleteMapping("/cleanup")
    fun cleanup(
        @RequestParam(defaultValue = "30") olderThanDays: Int,
        @RequestParam(defaultValue = "true") keepStarred: Boolean,
        @RequestParam(defaultValue = "true") keepLiked: Boolean,
        @RequestParam(defaultValue = "false") keepUnread: Boolean
    ): Map<String, Int> = mapOf("removed" to service.cleanup(user(), olderThanDays, keepStarred, keepLiked, keepUnread))

    @PutMapping("/{id}/read")
    fun markRead(@PathVariable id: String): Map<String, String> {
        service.setRead(user(), id, true); return mapOf("status" to "ok")
    }

    @PutMapping("/{id}/unread")
    fun markUnread(@PathVariable id: String): Map<String, String> {
        service.setRead(user(), id, false); return mapOf("status" to "ok")
    }

    @PostMapping("/markAllRead")
    fun markAllRead(): Map<String, Int> {
        val u = user()
        val n = service.markAllRead(u)
        log.info("[Feed] markAllRead voor '{}': {} items als gelezen aangemerkt", u, n)
        return mapOf("updated" to n)
    }

    @PutMapping("/{id}/star")
    fun toggleStar(@PathVariable id: String): Map<String, String> {
        service.toggleStar(user(), id); return mapOf("status" to "ok")
    }

    @PutMapping("/{id}/feedback")
    fun feedback(@PathVariable id: String, @RequestBody body: FeedbackBody): Map<String, String> {
        service.setFeedback(user(), id, body.liked); return mapOf("status" to "ok")
    }

    @DeleteMapping("/{id}")
    fun delete(@PathVariable id: String): Map<String, String> {
        service.delete(user(), id); return mapOf("status" to "ok")
    }
}
