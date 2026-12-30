package com.bunch.feed

import com.bunch.bunch.BunchIntegrationSupport
import com.bunch.feed.domain.AdvertisementRepository
import com.bunch.feed.application.AdvertisementService
import com.bunch.global.exception.ErrorCode
import com.bunch.global.redis.RefreshTokenRepository
import com.bunch.global.security.TokenProvider
import com.bunch.kok.application.KokService
import com.fasterxml.jackson.databind.ObjectMapper
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.context.ActiveProfiles
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class AdvertisementIntegrationTest : BunchIntegrationSupport() {
    @Autowired
    private lateinit var advertisements: AdvertisementService

    @Autowired
    private lateinit var rows: AdvertisementRepository

    @Autowired
    private lateinit var mvc: MockMvc

    @Autowired
    private lateinit var tokens: TokenProvider

    @Autowired
    private lateinit var sessions: RefreshTokenRepository

    @Autowired
    private lateinit var transactions: PlatformTransactionManager

    @Autowired
    private lateinit var pins: KokService

    @Autowired
    private lateinit var mapper: ObjectMapper

    private val ownSessions = mutableListOf<Pair<String, Long>>()

    @AfterEach
    fun cleanAdvertisements() {
        ownSessions.forEach { (sessionId, memberId) -> sessions.delete(sessionId, memberId) }
        ownSessions.clear()
        jdbc.update("DELETE FROM feed_advertisements")
    }

    @Test
    fun `catalog reads active member eligible rows and reflects operational edits immediately`() {
        val visitor = member()
        val first = advertisement()
        val second = advertisement(externalId = "second")
        val inactive = advertisement(active = false, externalId = "inactive")
        assertThat(rows.findEligible(visitor, Instant.now()).map { it.id }).containsExactly(first, second)
        advertisements.hide(visitor, first)
        assertThat(rows.findEligible(visitor, Instant.now()).map { it.id }).containsExactly(second)
        jdbc.update("UPDATE feed_advertisements SET active = true, introduction = '새 소개' WHERE id = ?", inactive)
        assertThat(rows.findEligible(visitor, Instant.now()).map { it.id }).containsExactly(second, inactive)
        assertThat(rows.findEligible(visitor, Instant.now()).last().introduction).isEqualTo("새 소개")
        assertThat(rows.findEligible(visitor, Instant.now()).last().tags).containsExactly("예약 가능", "4인")
        assertThat(rows.findEligible(visitor, Instant.now()).last().externalLink).isNull()
        assertThat(rows.findEligible(visitor, Instant.now()).last().place().provider).isEqualTo("kakao")
        jdbc.update("UPDATE feed_advertisements SET active = false WHERE id = ?", second)
        assertThat(rows.findEligible(visitor, Instant.now()).map { it.id }).containsExactly(inactive)
    }

    @Test
    fun `personal hide survives bunch switching and content edits without affecting another member`() {
        val actor = member()
        val bunch = create(actor).id
        val colleague = member()
        join(colleague, issue(actor, bunch))
        val ad = advertisement()
        advertisements.hide(actor, ad)
        advertisements.hide(actor, ad)
        assertThat(count("feed_advertisement_hides")).isEqualTo(1)
        assertThat(rows.findEligible(actor, Instant.now())).isEmpty()
        assertThat(rows.findEligible(colleague, Instant.now()).map { it.id }).containsExactly(ad)
        create(actor)
        jdbc.update("UPDATE feed_advertisements SET name = '갱신', active = false WHERE id = ?", ad)
        advertisements.hide(actor, ad)
        jdbc.update("UPDATE feed_advertisements SET active = true WHERE id = ?", ad)
        assertThat(rows.findEligible(actor, Instant.now())).isEmpty()
        assertThat(rows.findEligible(colleague, Instant.now()).single().name).isEqualTo("갱신")
    }

    @Test
    fun `legacy and current hides converge and rollback still reads by advertisement id`() {
        val actor = member()
        val bunch = create(actor).id
        val ad = advertisement(externalId = "first")
        val sibling = advertisement(externalId = "first")
        fun legacyHide() {
            jdbc.update(
                """INSERT INTO feed_advertisement_hides (member_id, advertisement_id, bunch_id)
                    VALUES (?, ?, ?) ON CONFLICT DO NOTHING""", actor, ad, bunch
            )
        }

        concurrently(listOf({ legacyHide() }, { advertisements.hide(actor, ad) })).forEach { it.getOrThrow() }
        assertThat(hiddenPlaces(actor, ad)).containsExactly("first")
        assertThat(rows.isHidden(actor, sibling)).isTrue()
        movePlace(ad, "second")
        assertThat(rows.findEligible(actor, Instant.now()).map { it.id }).containsExactly(ad)
        assertThat(jdbc.queryForList(
            """SELECT a.id FROM feed_advertisements a WHERE a.active
                AND (a.starts_at IS NULL OR a.starts_at <= now()) AND (a.ends_at IS NULL OR a.ends_at > now())
                AND NOT EXISTS (SELECT 1 FROM feed_advertisement_hides h
                    WHERE h.advertisement_id = a.id AND h.member_id = ?) ORDER BY a.id""",
            Long::class.java, actor
        )).containsExactly(sibling)
        advertisements.hide(actor, ad)
        legacyHide()
        assertThat(hiddenPlaces(actor, ad)).containsExactly("first", "second")
        assertThat(jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM feed_advertisement_hides WHERE member_id = ? AND advertisement_id = ?)",
            Boolean::class.java, actor, ad
        )).isTrue()
    }

    @Test
    fun `concurrent hides persist once and zero membership users can hide inactive ads`() {
        val visitor = member()
        val ad = advertisement(active = false)
        concurrently(List(6) { { advertisements.hide(visitor, ad) } }).forEach { it.getOrThrow() }
        assertThat(count("feed_advertisement_hides")).isEqualTo(1)
        assertThat(rows.isHidden(visitor, ad)).isTrue()
        assertError(ErrorCode.RESOURCE_NOT_FOUND) { advertisements.hide(visitor, Long.MAX_VALUE) }
        assertError(ErrorCode.INVALID_INPUT) { advertisements.hide(visitor, 0) }
        assertError(ErrorCode.SIGNUP_INCOMPLETE) { advertisements.hide(member(false), ad) }
        jdbc.update("UPDATE members SET account_status = 'WITHDRAWN' WHERE id = ?", visitor)
        assertError(ErrorCode.UNAUTHORIZED) { advertisements.hide(visitor, ad) }
    }

    @Test
    fun `HTTP hide enforces session signup and positive target while remaining idempotent`() {
        val visitor = member()
        val ad = advertisement()
        val path = "/api/v1/feed/advertisements/$ad/hide"
        mvc.perform(put(path)).andExpect(status().isUnauthorized)
        val bearer = bearer(visitor)
        repeat(2) {
            mvc.perform(put(path).header("Authorization", bearer))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data").isEmpty)
        }
        mvc.perform(put("/api/v1/feed/advertisements/0/hide").header("Authorization", bearer))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.error.code").value("COMMON_001"))
        mvc.perform(put("/api/v1/feed/advertisements/9223372036854775807/hide")
            .header("Authorization", bearer)).andExpect(status().isNotFound)
        mvc.perform(put(path).header("Authorization", bearer(member(false))))
            .andExpect(status().isForbidden)
            .andExpect(jsonPath("$.error.code").value("AUTH_015"))
    }

    @Test
    fun `hide participates in rollback rather than permanently hiding failed transactions`() {
        val visitor = member()
        val ad = advertisement()
        assertThatThrownBy {
            TransactionTemplate(transactions).executeWithoutResult {
                advertisements.hide(visitor, ad)
                error("rollback")
            }
        }.isInstanceOf(IllegalStateException::class.java)
        assertThat(rows.isHidden(visitor, ad)).isFalse()
        assertThat(rows.findEligible(visitor, Instant.now()).map { it.id }).containsExactly(ad)
    }

    @Test
    fun `batch fills supplied offsets from eligible DB pool without replacement and tracks last shown ad`() {
        val visitor = member()
        val first = advertisement(externalId = "first")
        val second = advertisement(externalId = "second")
        val third = advertisement(externalId = "third")
        val hidden = advertisement(externalId = "hidden")
        advertisement(active = false)
        advertisements.hide(visitor, hidden)
        val batch = advertisements.selectForFeed(visitor, 18, listOf(6, 12, 18), first)
        assertThat(batch.placements.map { it.afterBundle }).containsExactly(6, 12, 18)
        assertThat(batch.placements.map { it.advertisement.id }).containsExactlyInAnyOrder(first, second, third)
        assertThat(batch.placements.first().advertisement.id).isNotEqualTo(first)
        assertThat(batch.lastAdId).isEqualTo(batch.placements.last().advertisement.id)
        assertThat(batch.placements).allSatisfy {
            assertThat(it.advertisement.canPin).isFalse()
            assertThat(it.advertisement.pinned).isFalse()
            assertThat(it.advertisement.pinId).isNull()
        }
        val empty = advertisements.selectForFeed(visitor, 0, emptyList(), batch.lastAdId)
        assertThat(empty.placements).isEmpty()
        assertThat(empty.lastAdId).isEqualTo(batch.lastAdId)
        val noSlot = advertisements.selectForFeed(visitor, 5, emptyList(), batch.lastAdId)
        assertThat(noSlot.placements).isEmpty()
        assertThat(noSlot.lastAdId).isEqualTo(batch.lastAdId)
    }

    @Test
    fun `single remaining ad skips later slots and next requests refresh eligibility from DB`() {
        val visitor = member()
        val first = advertisement()
        val response = advertisements.selectForFeed(visitor, 18, listOf(6, 12, 18), null)
        assertThat(response.placements.map { it.afterBundle }).containsExactly(6)
        assertThat(response.lastAdId).isEqualTo(first)
        assertThat(advertisements.selectForFeed(visitor, 6, listOf(6), first, setOf(first)).placements).isEmpty()
        advertisements.hide(visitor, first)
        assertThat(advertisements.selectForFeed(visitor, 6, listOf(6), null).placements).isEmpty()
        val next = advertisement(externalId = "new")
        val refreshed = advertisements.selectForFeed(visitor, 6, listOf(6), first)
        assertThat(refreshed.placements.single().advertisement.id).isEqualTo(next)
        assertThat(refreshed.lastAdId).isEqualTo(next)
        jdbc.update("UPDATE feed_advertisements SET active = false WHERE id = ?", next)
        val skipped = advertisements.selectForFeed(visitor, 6, listOf(6), first)
        assertThat(skipped.placements).isEmpty()
        assertThat(skipped.lastAdId).isEqualTo(first)
    }

    @Test
    fun `every place is shown once before any comes again and never twice in a row`() {
        val visitor = member()
        val all = listOf("a", "b", "c").map { advertisement(externalId = it) }
        fun refresh(): Long {
            val batch = advertisements.selectForFeed(visitor, 4, listOf(4), null)
            return batch.placements.single().advertisement.id
        }

        val rounds = List(4) { List(all.size) { refresh() } }

        rounds.forEach { assertThat(it).containsExactlyInAnyOrderElementsOf(all) }
        assertThat(rounds.flatten().zipWithNext()).allMatch { it.first != it.second }
    }

    @Test
    fun `the only place left is shown again in a new feed and a place added later is shown first`() {
        val visitor = member()
        val only = advertisement()
        repeat(2) {
            val batch = advertisements.selectForFeed(visitor, 4, listOf(4), null)
            assertThat(batch.placements.single().advertisement.id).isEqualTo(only)
        }
        val added = advertisement(externalId = "added")
        assertThat(advertisements.selectForFeed(visitor, 4, listOf(4), null).placements.single().advertisement.id)
            .isEqualTo(added)
    }

    @Test
    fun `a place with two advertisements comes once in a feed even after the shown one is hidden`() {
        val visitor = member()
        val first = advertisement()
        val samePlace = advertisement()
        val different = advertisement(externalId = "different")
        val batch = advertisements.selectForFeed(visitor, 18, listOf(6, 12, 18), null)
        val shown = batch.placements.map { it.advertisement.id }
        assertThat(shown).hasSize(2).contains(different)
        val shownOfPlace = shown.single { it != different }
        assertThat(shownOfPlace).isIn(first, samePlace)

        advertisements.hide(visitor, shownOfPlace)
        assertThat(
            advertisements.selectForFeed(visitor, 6, listOf(6), batch.lastAdId, shown.toSet()).placements
        ).isEmpty()
        // Neither advertisement of the hidden place comes back in a new feed, nor can be opened.
        val next = advertisements.selectForFeed(visitor, 18, listOf(6, 12, 18), null)
        assertThat(next.placements.map { it.advertisement.id }).containsExactly(different)
        listOf(first, samePlace).forEach {
            assertError(ErrorCode.RESOURCE_NOT_FOUND) { advertisements.read(visitor, it) }
        }
        assertThat(advertisements.read(member(), samePlace).id).isEqualTo(samePlace)
    }

    @Test
    fun `a hide stays with the place that was hidden when the operator moves the advertisement`() {
        val visitor = member()
        val hidden = advertisement(externalId = "a")
        val sameOldPlace = advertisement(externalId = "a")
        val target = advertisement(externalId = "b")
        advertisements.hide(visitor, hidden)
        assertThat(rows.findEligible(visitor, Instant.now()).map { it.id }).containsExactly(target)

        movePlace(hidden, "b")

        // The place that was hidden stays hidden. The place the advertisement moved to is not hidden by it.
        assertThat(rows.findEligible(visitor, Instant.now()).map { it.id }).containsExactly(hidden, target)
        assertThat(rows.isHidden(visitor, hidden)).isFalse()
        assertThat(rows.isHidden(visitor, sameOldPlace)).isTrue()
        assertError(ErrorCode.RESOURCE_NOT_FOUND) { advertisements.read(visitor, sameOldPlace) }
        assertThat(advertisements.read(visitor, hidden).place.externalId).isEqualTo("b")
        assertThat(advertisements.read(visitor, target).id).isEqualTo(target)
        assertThat(
            jdbc.queryForObject(
                "SELECT place_external_id FROM feed_advertisement_hides WHERE member_id = ? AND advertisement_id = ?",
                String::class.java,
                visitor,
                hidden
            )
        ).isEqualTo("a")

        // The member hides the advertisement again, now at place b. Place a keeps its row, and place b gets its own.
        advertisements.hide(visitor, hidden)

        assertThat(rows.isHidden(visitor, hidden)).isTrue()
        assertThat(rows.isHidden(visitor, sameOldPlace)).isTrue()
        assertThat(rows.isHidden(visitor, target)).isTrue()
        assertThat(rows.findEligible(visitor, Instant.now())).isEmpty()
        assertError(ErrorCode.RESOURCE_NOT_FOUND) { advertisements.read(visitor, hidden) }
        assertThat(hiddenPlaces(visitor, hidden)).containsExactly("a", "b")

        // The same request again changes nothing.
        advertisements.hide(visitor, hidden)

        assertThat(hiddenPlaces(visitor, hidden)).containsExactly("a", "b")
        assertThat(rows.findEligible(visitor, Instant.now())).isEmpty()
    }

    @Test
    fun `a place shown before stays counted after its advertisement moves to another place`() {
        val visitor = member()
        val moved = advertisement(externalId = "a")
        assertThat(advertisements.selectForFeed(visitor, 4, listOf(4), null).picks.single().id).isEqualTo(moved)
        movePlace(moved, "b")
        advertisement(externalId = "a")

        // Place a was shown, and place b has not been, whichever advertisement stands there now.
        val next = advertisements.selectForFeed(visitor, 4, listOf(4), null)

        assertThat(next.placements.single().advertisement.id).isEqualTo(moved)
        assertThat(rows.findSeenInCycle(visitor).map { it.externalId }).containsExactlyInAnyOrder("a", "b")
    }

    @Test
    fun `a place shown before stays counted after its advertisement is deleted`() {
        val visitor = member()
        val shown = advertisement(externalId = "a")
        assertThat(advertisements.selectForFeed(visitor, 4, listOf(4), null).picks.single().id).isEqualTo(shown)
        jdbc.update("DELETE FROM feed_advertisements WHERE id = ?", shown)
        advertisement(externalId = "a")
        val unseen = advertisement(externalId = "b")

        val next = advertisements.selectForFeed(visitor, 4, listOf(4), null)

        assertThat(next.placements.single().advertisement.id).isEqualTo(unseen)
    }

    @Test
    fun `ids of deleted advertisements in a cursor are left out rather than taken for a place`() {
        val visitor = member()
        val live = advertisement(externalId = "a")
        val gone = live + 1_000

        val batch = advertisements.selectForFeed(visitor, 4, listOf(4), gone, setOf(gone))

        assertThat(batch.placements.single().advertisement.id).isEqualTo(live)
        assertThat(batch.lastAdId).isEqualTo(live)
    }

    @Test
    fun `a refresh waits while the same member is being served and ignores others`() {
        val visitor = member()
        val other = member()
        advertisement(externalId = "a")
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(3)
        try {
            val holder = pool.submit {
                TransactionTemplate(transactions).executeWithoutResult {
                    // Not FOR UPDATE: that would also block the foreign key check of any write for this member,
                    // and the refresh would wait even without a lock of its own.
                    jdbc.queryForList("SELECT id FROM members WHERE id = ? FOR NO KEY UPDATE", visitor)
                    holding.countDown()
                    check(release.await(20, TimeUnit.SECONDS))
                }
            }
            check(holding.await(10, TimeUnit.SECONDS))
            val same = pool.submit(Callable { advertisements.selectForFeed(visitor, 4, listOf(4), null) })
            val another = pool.submit(Callable { advertisements.selectForFeed(other, 4, listOf(4), null) })

            assertThat(another.get(10, TimeUnit.SECONDS).placements).hasSize(1)
            Thread.sleep(500)
            assertThat(same.isDone).withFailMessage("The refresh did not wait for the member's lock").isFalse()
            release.countDown()
            assertThat(same.get(10, TimeUnit.SECONDS).placements).hasSize(1)
            holder.get(10, TimeUnit.SECONDS)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `two refreshes of one member at once neither repeat the last unseen place nor erase the other round`() {
        repeat(10) {
            jdbc.update("DELETE FROM feed_advertisements")
            val visitor = member()
            val first = advertisement(externalId = "a")
            val second = advertisement(externalId = "b")
            // Place a is already shown in this round, so only place b is left when both requests start.
            jdbc.update(
                """INSERT INTO feed_advertisement_views
                    (member_id, place_provider, place_external_id, in_cycle, view_order)
                    VALUES (?, 'kakao', 'a', TRUE, nextval('feed_advertisement_view_order'))""",
                visitor
            )

            val results = concurrently(List(2) { { advertisements.selectForFeed(visitor, 4, listOf(4), null) } })

            val picked = results.map { it.getOrThrow().picks.single().id }
            // One takes the last place of the round, and the other starts the next round without it.
            assertThat(picked).containsExactlyInAnyOrder(first, second)
            assertThat(rows.findSeenInCycle(visitor).map { it.externalId }).containsExactly("a")
            assertThat(rows.findLastViewed(visitor)?.externalId).isEqualTo("a")
        }
    }

    @Test
    fun `two refreshes starting a new round at once do not erase each other's record`() {
        repeat(10) {
            jdbc.update("DELETE FROM feed_advertisements")
            val visitor = member()
            val ads = listOf("a", "b", "c").associateWith { advertisement(externalId = it) }
            // The round is complete and place c was shown last, so both requests would start a new round.
            listOf("a", "b", "c").forEach {
                jdbc.update(
                    """INSERT INTO feed_advertisement_views
                        (member_id, place_provider, place_external_id, in_cycle, view_order)
                        VALUES (?, 'kakao', ?, TRUE, nextval('feed_advertisement_view_order'))""",
                    visitor,
                    it
                )
            }

            val results = concurrently(List(2) { { advertisements.selectForFeed(visitor, 4, listOf(4), null) } })

            val picked = results.map { it.getOrThrow().picks.single().id }
            // One starts the new round. The other continues it and takes a place it has not shown yet.
            assertThat(picked).doesNotHaveDuplicates()
            val places = ads.filterValues { it in picked }.keys
            assertThat(rows.findSeenInCycle(visitor).map { it.externalId }).containsExactlyInAnyOrderElementsOf(places)
        }
    }

    @Test
    fun `batch rejects malformed positions and incomplete or inactive viewers even without slots`() {
        val visitor = member()
        listOf(listOf(0), listOf(7), listOf(6, 6), listOf(6, 3)).forEach { slots ->
            assertError(ErrorCode.INVALID_INPUT) { advertisements.selectForFeed(visitor, 6, slots, null) }
        }
        assertError(ErrorCode.INVALID_INPUT) { advertisements.selectForFeed(visitor, 101, emptyList(), null) }
        assertError(ErrorCode.INVALID_INPUT) { advertisements.selectForFeed(visitor, -1, emptyList(), null) }
        assertError(ErrorCode.INVALID_INPUT) { advertisements.selectForFeed(visitor, 6, listOf(6), 0) }
        assertError(ErrorCode.SIGNUP_INCOMPLETE) {
            advertisements.selectForFeed(member(false), 0, emptyList(), null)
        }
        jdbc.update("UPDATE members SET account_status = 'WITHDRAWN' WHERE id = ?", visitor)
        assertError(ErrorCode.UNAUTHORIZED) { advertisements.selectForFeed(visitor, 0, emptyList(), null) }
    }

    @Test
    fun `actual G pin is shared with another member and advertisements for same place then follows current bunch`() {
        val actor = member()
        val bunch = create(actor).id
        val colleague = member()
        join(colleague, issue(actor, bunch))
        val first = advertisement()
        val samePlace = advertisement()
        val different = advertisement(externalId = "different")
        val original = advertisements.pin(actor, first)
        val duplicate = advertisements.pin(colleague, samePlace)
        assertThat(duplicate).isEqualTo(original)
        assertThat(original.sourceAdvertisementId).isEqualTo(first)
        assertThat(original.pinnedByMemberId).isEqualTo(actor)
        val response = advertisements.selectForFeed(colleague, 18, listOf(6, 12, 18), null)
        // Two of the three advertisements introduce one place, which comes into a feed only once.
        assertThat(response.placements).hasSize(2)
        response.placements.forEach {
            val card = it.advertisement
            assertThat(card.canPin).isTrue()
            assertThat(card.pinned).isEqualTo(card.id != different)
            assertThat(card.pinId).isEqualTo(if (card.id == different) null else original.id)
        }
        advertisements.hide(actor, first)
        assertThat(advertisements.read(colleague, first).pinId).isEqualTo(original.id)
        pins.unpin(colleague, original.id)
        assertThat(advertisements.read(colleague, samePlace).pinned).isFalse()
        val repinned = advertisements.pin(colleague, samePlace)
        assertThat(repinned.id).isNotEqualTo(original.id)
        create(colleague)
        assertThat(advertisements.read(colleague, samePlace).pinned).isFalse()
        // The actor hid this place, so reads of it are checked with another member of the same bunch.
        assertError(ErrorCode.RESOURCE_NOT_FOUND) { advertisements.read(actor, samePlace) }
        val third = member()
        join(third, issue(actor, bunch))
        assertThat(advertisements.read(third, samePlace).pinId).isEqualTo(repinned.id)
    }

    @Test
    fun `bundle pin and advertisement pin reuse the real provider external ID identity without overwriting source`() {
        val actor = member()
        val bunch = create(actor).id
        val bundle = jdbc.queryForObject(
            """INSERT INTO bundles
                (bunch_id, created_by, status, title, visibility, created_at, updated_at, published_at)
                VALUES (?, ?, 'PUBLISHED', '번들', 'PUBLIC', now(), now(), now()) RETURNING id""",
            Long::class.java, bunch, actor
        )!!
        val location = jdbc.queryForObject(
            """INSERT INTO bundle_locations (bundle_id, provider, external_id, name, address, position)
                VALUES (?, 'kakao', 'studio', '번들 원래 장소명', '원래 주소', 0) RETURNING id""",
            Long::class.java, bundle
        )!!
        val original = pins.pinBundleLocation(actor, bundle, location)
        val ad = advertisement()
        assertThat(advertisements.read(actor, ad).pinId).isEqualTo(original.id)
        assertThat(advertisements.pin(actor, ad)).isEqualTo(original)
        assertThat(count("pinned_places")).isEqualTo(1)
    }

    @Test
    fun `pin rejects invisible and missing ads and zero membership but permits another unhidden member`() {
        val visitor = member()
        val active = advertisement()
        assertThat(advertisements.read(visitor, active).canPin).isFalse()
        assertError(ErrorCode.CURRENT_BUNCH_REQUIRED) { advertisements.pin(visitor, active) }
        val actor = member()
        create(actor)
        val inactive = advertisement(active = false)
        assertError(ErrorCode.RESOURCE_NOT_FOUND) { advertisements.pin(actor, inactive) }
        assertError(ErrorCode.RESOURCE_NOT_FOUND) { advertisements.read(actor, inactive) }
        assertError(ErrorCode.RESOURCE_NOT_FOUND) { advertisements.pin(actor, Long.MAX_VALUE) }
        assertError(ErrorCode.INVALID_INPUT) { advertisements.pin(actor, -1) }
        advertisements.hide(actor, active)
        assertError(ErrorCode.RESOURCE_NOT_FOUND) { advertisements.pin(actor, active) }
        assertError(ErrorCode.RESOURCE_NOT_FOUND) { advertisements.read(actor, active) }
        create(visitor)
        assertThat(advertisements.pin(visitor, active).sourceAdvertisementId).isEqualTo(active)
    }

    @Test
    fun `concurrent pins retain one original record and concurrent personal hide cannot deadlock`() {
        val actor = member()
        val bunch = create(actor).id
        val colleague = member()
        join(colleague, issue(actor, bunch))
        val ad = advertisement()
        val results = concurrently(List(6) { index ->
            { advertisements.pin(if (index % 2 == 0) actor else colleague, ad) }
        }).map { it.getOrThrow() }
        assertThat(results.map { it.id }.distinct()).hasSize(1)
        assertThat(count("pinned_places")).isEqualTo(1)
        val outcomes = concurrently(listOf(
            { runCatching { advertisements.pin(actor, ad) } },
            { runCatching { advertisements.hide(actor, ad) } }
        )).map { it.getOrThrow() }
        assertThat(outcomes[1].isSuccess).isTrue()
        outcomes[0].exceptionOrNull()?.let {
            assertThat(it).isInstanceOf(com.bunch.global.exception.BusinessException::class.java)
            assertThat((it as com.bunch.global.exception.BusinessException).errorCode)
                .isEqualTo(ErrorCode.RESOURCE_NOT_FOUND)
        }
        assertThat(rows.isHidden(actor, ad)).isTrue()
        assertError(ErrorCode.RESOURCE_NOT_FOUND) { advertisements.pin(actor, ad) }
    }

    @Test
    fun `deleting real advertisement preserves pin snapshots while cascading its personal hides`() {
        val actor = member()
        create(actor)
        val ad = advertisement()
        val pin = advertisements.pin(actor, ad)
        advertisements.hide(actor, ad)
        jdbc.update("DELETE FROM feed_advertisements WHERE id = ?", ad)
        assertThat(count("feed_advertisement_hides")).isZero()
        assertThat(count("pinned_places")).isEqualTo(1)
        assertThat(jdbc.queryForObject("SELECT name FROM pinned_places WHERE id = ?", String::class.java, pin.id))
            .isEqualTo("실제 공방")
        assertError(ErrorCode.RESOURCE_NOT_FOUND) { advertisements.pin(actor, ad) }
        pins.unpin(actor, pin.id)
        assertThat(count("pinned_places")).isZero()
    }

    @Test
    fun `HTTP pin reads stored place ignores forged body and returns current pin state`() {
        val actor = member()
        create(actor)
        val ad = advertisement()
        val path = "/api/v1/feed/advertisements/$ad"
        val bearer = bearer(actor)
        mvc.perform(put("$path/pin")).andExpect(status().isUnauthorized)
        mvc.perform(put("$path/pin").header("Authorization", bearer)
            .contentType(MediaType.APPLICATION_JSON)
            .content("""{"provider":"forged","externalId":"forged","name":"위조","address":"위조"}"""))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.provider").value("kakao"))
            .andExpect(jsonPath("$.data.externalId").value("studio"))
            .andExpect(jsonPath("$.data.name").value("실제 공방"))
            .andExpect(jsonPath("$.data.sourceAdvertisementId").value(ad))
        mvc.perform(get(path).header("Authorization", bearer))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.id").value(ad))
            .andExpect(jsonPath("$.data.place.address").value("서울 성동구"))
            .andExpect(jsonPath("$.data.tags[0]").value("예약 가능"))
            .andExpect(jsonPath("$.data.pinned").value(true))
            .andExpect(jsonPath("$.data.canPin").value(true))
        val visitor = bearer(member())
        mvc.perform(get(path).header("Authorization", visitor))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.canPin").value(false))
        mvc.perform(put("$path/pin").header("Authorization", visitor))
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.error.code").value("BUNCH_010"))
        advertisements.hide(actor, ad)
        mvc.perform(put("$path/pin").header("Authorization", bearer)).andExpect(status().isNotFound)
        mvc.perform(get(path).header("Authorization", bearer)).andExpect(status().isNotFound)
    }

    @Test
    fun `actual advertisement without address keeps region name and explicit null through reads and pinning`() {
        val actor = member()
        create(actor)
        val ad = advertisement()
        jdbc.update("UPDATE feed_advertisements SET place_name = '여의도', place_address = NULL WHERE id = ?", ad)
        val stored = rows.findById(ad).orElseThrow().place()
        assertThat(stored.name).isEqualTo("여의도")
        assertThat(stored.address).isNull()
        val card = advertisements.selectForFeed(actor, 6, listOf(6), null).placements.single().advertisement
        assertThat(card.place.name).isEqualTo("여의도")
        assertThat(card.place.address).isNull()

        val path = "/api/v1/feed/advertisements/$ad"
        val bearer = bearer(actor)
        val readResult = mvc.perform(get(path).header("Authorization", bearer))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.place.name").value("여의도"))
            .andReturn()
        val detail = mapper.readTree(readResult.response.contentAsString).path("data")
        assertThat(detail["photoUrls"].toList()).containsExactly(detail["photoUrl"])
        assertThat(detail["description"].isNull).isTrue()
        val placeJson = detail.path("place")
        assertThat(placeJson.has("address")).isTrue()
        assertThat(placeJson.path("address").isNull).isTrue()

        val pinResult = mvc.perform(put("$path/pin").header("Authorization", bearer))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.name").value("여의도"))
            .andExpect(jsonPath("$.data.sourceAdvertisementId").value(ad))
            .andReturn()
        val pinJson = mapper.readTree(pinResult.response.contentAsString).path("data")
        assertThat(pinJson.has("address")).isTrue()
        assertThat(pinJson.path("address").isNull).isTrue()
        val pinId = pinJson.path("id").asLong()
        assertThat(jdbc.queryForMap("SELECT name, address FROM pinned_places WHERE id = ?", pinId))
            .containsEntry("name", "여의도")
            .containsEntry("address", null)
        val pinnedCard = advertisements.read(actor, ad)
        assertThat(pinnedCard.place.name).isEqualTo("여의도")
        assertThat(pinnedCard.place.address).isNull()
        assertThat(pinnedCard.pinned).isTrue()
        assertThat(pinnedCard.pinId).isEqualTo(pinId)
    }

    @Test
    fun `a bunch likes an advertisement once and any of its members can take it back`() {
        val owner = member()
        val bunch = create(owner).id
        val colleague = member()
        join(colleague, issue(owner, bunch))
        val other = member()
        create(other)
        val ad = advertisement()
        val notificationsBefore = count("notifications")

        advertisements.like(owner, ad)
        val again = advertisements.like(colleague, ad)

        assertThat(again.likeCount).isEqualTo(1)
        assertThat(again.likedByCurrentBunch).isTrue()
        assertThat(advertisements.read(other, ad).likeCount).isEqualTo(1)
        assertThat(advertisements.read(other, ad).likedByCurrentBunch).isFalse()
        assertThat(advertisements.like(other, ad).likeCount).isEqualTo(2)

        val cancelled = advertisements.unlike(colleague, ad)

        assertThat(cancelled.likeCount).isEqualTo(1)
        assertThat(cancelled.likedByCurrentBunch).isFalse()
        assertThat(advertisements.unlike(colleague, ad).likeCount).isEqualTo(1)
        assertThat(count("feed_advertisement_likes")).isEqualTo(1)
        assertThat(count("notifications")).isEqualTo(notificationsBefore)
    }

    @Test
    fun `a like neither pins the place nor is changed by pinning it`() {
        val actor = member()
        create(actor)
        val ad = advertisement()

        advertisements.like(actor, ad)

        assertThat(count("pinned_places")).isEqualTo(0)
        assertThat(advertisements.read(actor, ad).pinned).isFalse()

        advertisements.pin(actor, ad)

        assertThat(advertisements.read(actor, ad).likedByCurrentBunch).isTrue()
        assertThat(advertisements.read(actor, ad).likeCount).isEqualTo(1)

        advertisements.unlike(actor, ad)

        assertThat(advertisements.read(actor, ad).pinned).isTrue()
        assertThat(count("pinned_places")).isEqualTo(1)
        assertThat(advertisements.read(actor, ad).likeCount).isEqualTo(0)
    }

    @Test
    fun `likes do not decide which advertisement is chosen`() {
        val liked = advertisement(externalId = "liked")
        val some = advertisement(externalId = "some")
        val none = advertisement(externalId = "none")
        List(3) { member().also { create(it) } }.forEach { advertisements.like(it, liked) }
        member().also { create(it) }.let { advertisements.like(it, some) }

        // Each viewer is new, so the first choice is open among all places whatever their likes are.
        // With 60 viewers a place that had no chance would be missed, while chance alone misses one in ten billion.
        val firstChoices = List(60) {
            advertisements.selectForFeed(member(), 4, listOf(4), null).placements.single().advertisement.id
        }

        assertThat(firstChoices.toSet()).containsExactlyInAnyOrder(liked, some, none)
    }

    @Test
    fun `likes follow the current bunch and are seen by a member without a bunch`() {
        val actor = member()
        create(actor)
        val ad = advertisement()
        advertisements.like(actor, ad)

        create(actor)
        val visitor = member()

        assertThat(advertisements.read(actor, ad).likedByCurrentBunch).isFalse()
        assertThat(advertisements.read(visitor, ad).likeCount).isEqualTo(1)
        assertThat(advertisements.read(visitor, ad).likedByCurrentBunch).isFalse()
        assertError(ErrorCode.CURRENT_BUNCH_REQUIRED) { advertisements.like(visitor, ad) }
        assertError(ErrorCode.CURRENT_BUNCH_REQUIRED) { advertisements.unlike(visitor, ad) }
    }

    @Test
    fun `a suspended current bunch cannot like, unlike or pin even when the interceptor was passed`() {
        val actor = member()
        val first = create(actor).id
        val second = create(actor).id
        val ad = advertisement()
        advertisements.like(actor, ad)
        suspend(second)
        try {
            // The service is called directly: the request already passed the interceptor with another current bunch.
            assertError(ErrorCode.BUNCH_SUSPENDED) { advertisements.like(actor, ad) }
            assertError(ErrorCode.BUNCH_SUSPENDED) { advertisements.unlike(actor, ad) }
            assertError(ErrorCode.BUNCH_SUSPENDED) { advertisements.pin(actor, ad) }
            assertThat(count("feed_advertisement_likes")).isEqualTo(1)
            assertThat(count("pinned_places")).isEqualTo(0)

            release(second)

            assertThat(advertisements.unlike(actor, ad).likeCount).isEqualTo(0)
            assertThat(advertisements.like(actor, ad).likeCount).isEqualTo(1)
        } finally {
            jdbc.update("DELETE FROM bunch_suspensions WHERE bunch_id IN (?, ?)", first, second)
        }
    }

    @Test
    fun `a suspended bunch that is not the current one does not stop a like`() {
        val actor = member()
        val first = create(actor).id
        create(actor)
        val ad = advertisement()
        suspend(first)
        try {
            assertThat(advertisements.like(actor, ad).likeCount).isEqualTo(1)
        } finally {
            jdbc.update("DELETE FROM bunch_suspensions WHERE bunch_id = ?", first)
        }
    }

    @Test
    fun `the feed card carries likes and hidden or ended advertisements cannot be liked`() {
        val actor = member()
        create(actor)
        val ad = advertisement()
        val ended = advertisement(active = false, externalId = "ended")
        advertisements.like(actor, ad)

        val card = advertisements.selectForFeed(actor, 4, listOf(4), null).placements.single().advertisement

        assertThat(card.likeCount).isEqualTo(1)
        assertThat(card.likedByCurrentBunch).isTrue()
        assertError(ErrorCode.RESOURCE_NOT_FOUND) { advertisements.like(actor, ended) }
        advertisements.hide(actor, ad)
        assertError(ErrorCode.RESOURCE_NOT_FOUND) { advertisements.like(actor, ad) }
        assertError(ErrorCode.RESOURCE_NOT_FOUND) { advertisements.unlike(actor, ad) }
    }

    @Test
    fun `concurrent likes of one bunch are kept once and served over HTTP`() {
        val actor = member()
        create(actor)
        val ad = advertisement()

        concurrently(List(6) { { advertisements.like(actor, ad) } }).forEach { it.getOrThrow() }

        assertThat(count("feed_advertisement_likes")).isEqualTo(1)
        val access = bearer(actor)
        mvc.perform(put("/api/v1/feed/advertisements/$ad/like").header("Authorization", access))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.likeCount").value(1))
            .andExpect(jsonPath("$.data.likedByCurrentBunch").value(true))
        mvc.perform(delete("/api/v1/feed/advertisements/$ad/like").header("Authorization", access))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.likeCount").value(0))
            .andExpect(jsonPath("$.data.likedByCurrentBunch").value(false))
    }

    private fun suspend(bunch: Long) {
        jdbc.update(
            "INSERT INTO bunch_suspensions (bunch_id, period, started_at, ends_at) " +
                "VALUES (?, 'PERMANENT', now(), NULL)",
            bunch
        )
    }

    private fun release(bunch: Long) {
        jdbc.update("UPDATE bunch_suspensions SET released_at = now() WHERE bunch_id = ?", bunch)
    }

    private fun hiddenPlaces(member: Long, advertisement: Long): List<String> = jdbc.queryForList(
        "SELECT place_external_id FROM feed_advertisement_hides WHERE member_id = ? AND advertisement_id = ? " +
            "ORDER BY place_external_id",
        String::class.java,
        member,
        advertisement
    )

    /** The operator edits the advertisement so that it introduces another place. */
    private fun movePlace(advertisement: Long, externalId: String) {
        jdbc.update("UPDATE feed_advertisements SET place_external_id = ? WHERE id = ?", externalId, advertisement)
    }

    private fun bearer(memberId: Long): String {
        val pair = tokens.generateToken(memberId, "ROLE_USER")
        val sessionId = tokens.getSessionId(pair.accessToken)
        sessions.save(sessionId, memberId, pair.refreshToken, tokens.getRefreshTokenValiditySeconds())
        ownSessions.add(sessionId to memberId)
        return "Bearer ${pair.accessToken}"
    }

    private fun advertisement(active: Boolean = true, externalId: String = "studio"): Long = jdbc.queryForObject(
        """INSERT INTO feed_advertisements
            (name, introduction, photo_url, tags, place_provider, place_external_id, place_name, place_address, active)
            VALUES ('공방', '소개', 'https://example.com/photo.jpg', '["예약 가능", "4인"]'::jsonb,
                'kakao', ?, '실제 공방', '서울 성동구', ?) RETURNING id""",
        Long::class.java,
        externalId,
        active
    )!!
}
