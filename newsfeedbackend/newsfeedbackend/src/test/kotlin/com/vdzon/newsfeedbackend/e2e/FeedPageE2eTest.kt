package com.vdzon.newsfeedbackend.e2e

import com.vdzon.newsfeedbackend.feed.FeedItem
import com.vdzon.newsfeedbackend.feed.FeedService
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.UUID

class FeedPageE2eTest : E2eTestBase() {
    @Autowired private lateinit var feed: FeedService
    @Test fun `cursor bladert stabiel bij gelijke tijdstippen en een tussentijds nieuw artikel`() {
        val owner=registerUser("page-owner");val other=registerUser("page-other")
        val at=Instant.parse("2026-12-05T08:00:00Z")
        for(id in listOf("a","b","c")) feed.save(owner.username,FeedItem(id=id,title=id,summary="lang ".repeat(10000),createdAt=at))
        feed.save(other.username,FeedItem(id="z",title="Andere eigenaar",summary="Privé",createdAt=at))
        val first=get("/api/feed/page?limit=2",owner.token)
        assertEquals(200,first.status)
        val page=first.json(mapper)
        assertEquals(listOf("c","b"),page.path("items").values().map { it.path("id").asString() })
        assertFalse(page.path("items")[0].has("summary"))
        assertTrue(first.body.length<10000)
        feed.save(owner.username,FeedItem(id="new",title="Nieuwe invoeging",summary="nieuw",createdAt=at.plusSeconds(60)))
        val cursor=URLEncoder.encode(page.path("nextCursor").asString(),StandardCharsets.UTF_8)
        val second=getJson("/api/feed/page?limit=2&cursor=$cursor",owner.token)
        assertEquals(listOf("a"),second.path("items").values().map { it.path("id").asString() })
        assertTrue(second.path("nextCursor").isNull)
        assertEquals(50000,getJson("/api/feed/a",owner.token).path("summary").asString().length)
        assertEquals(404,get("/api/feed/z",owner.token).status)
    }
    @Test fun `leesroute vereist login en valide navigatie zonder leesvlag te wijzigen`() {
        val owner=registerUser("page-validation")
        val id=UUID.randomUUID().toString()
        feed.save(owner.username,FeedItem(id=id,title="Test",summary="Tekst",isRead=false))
        assertEquals(403,get("/api/feed/page").status)
        assertEquals(400,get("/api/feed/page?limit=51",owner.token).status)
        assertEquals(400,get("/api/feed/page?cursor=invalid",owner.token).status)
        assertEquals(200,get("/api/feed/$id",owner.token).status)
        assertFalse(feed.get(owner.username,id)!!.isRead)
    }
}
