package com.bunch.bunch

import com.bunch.bunch.domain.Visibility
import com.bunch.bunch.api.dto.BunchSuspensionNotice
import com.bunch.bunch.application.BunchHomeService
import com.bunch.bundle.domain.Bundle
import com.bunch.bundle.domain.BundleRepository
import com.bunch.bundle.domain.BundleStatus
import com.bunch.bundle.api.dto.BundleActor
import com.bunch.bundle.api.dto.CreateBundleRequest
import com.bunch.bundle.api.dto.PublishBundleRequest
import com.bunch.bundle.application.BundleService
import com.bunch.social.application.FeedAccessService
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.catchThrowable
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.domain.PageRequest
import org.springframework.test.context.ActiveProfiles
import java.sql.Timestamp
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** What a suspended bunch means to the app (admin specification 9.3.12 logic 3). */
@SpringBootTest
@ActiveProfiles("test")
class BunchSuspensionAppIntegrationTest : BunchIntegrationSupport() {
    @Autowired
    private lateinit var access: FeedAccessService

    @Autowired
    private lateinit var bundleService: BundleService

    @Autowired
    private lateinit var bundles: BundleRepository

    @Autowired
    private lateinit var home: BunchHomeService

    @AfterEach
    fun removeSuspensions() {
        jdbc.update("DELETE FROM bunch_suspensions")
    }

    @Test
    fun `the bundles of a suspended bunch are seen by its members only until it ends or is released`() {
        val scene = scene()
        assertThat(seenBy(scene.outsider, scene)).isTrue()

        val suspension = suspend(scene.bunch, endsAt = daysFromNow(7))

        assertThat(seenBy(scene.outsider, scene)).isFalse()
        assertThat(feedOf(scene.outsider, scene)).isFalse()
        assertThat(listedFor(scene.outsider, scene)).isEmpty()
        // The members of the bunch still see its bundles.
        assertThat(seenBy(scene.owner, scene)).isTrue()
        assertThat(listedFor(scene.owner, scene)).containsExactly(scene.bundle)

        jdbc.update("UPDATE bunch_suspensions SET released_at = now() WHERE id = ?", suspension)
        assertThat(seenBy(scene.outsider, scene)).isTrue()

        suspend(scene.bunch, endsAt = Instant.now().minus(1, ChronoUnit.MINUTES))
        assertThat(seenBy(scene.outsider, scene)).isTrue()

        suspend(scene.bunch, endsAt = null)
        assertThat(seenBy(scene.outsider, scene)).isFalse()
    }

    @Test
    fun `a suspended bunch makes and publishes no bundle and the answer tells the end`() {
        val scene = scene()
        val draft = bundles.saveAndFlush(
            Bundle(
                bunchId = scene.bunch,
                createdBy = scene.owner,
                status = BundleStatus.DRAFT,
                title = "초안",
                visibility = Visibility.PUBLIC,
                createdAt = Instant.now()
            )
        ).id
        jdbc.update(
            "INSERT INTO bundle_participants (bundle_id, member_id, joined_at) VALUES (?, ?, now())",
            draft,
            scene.owner
        )
        val endsAt = daysFromNow(7)
        suspend(scene.bunch, endsAt)

        val made = catchThrowable {
            bundleService.create(
                actor(scene.owner),
                scene.bunch,
                UUID.randomUUID(),
                CreateBundleRequest(listOf(1L), null, listOf(scene.mate))
            )
        }
        val published = catchThrowable {
            bundleService.publish(actor(scene.owner), scene.bunch, draft, UUID.randomUUID(), PublishBundleRequest())
        }

        listOf(made, published).forEach {
            assertThat(it).isInstanceOf(BusinessException::class.java)
            assertThat((it as BusinessException).errorCode).isEqualTo(ErrorCode.BUNCH_SUSPENDED)
            val notice = it.detail as BunchSuspensionNotice
            assertThat(notice.permanent).isFalse()
            assertThat(notice.endsAt).isEqualTo(endsAt)
        }
        assertThat(count("bundles WHERE bunch_id = ${scene.bunch} AND status = 'DRAFT'")).isEqualTo(1)
    }

    @Test
    fun `only the members of a suspended bunch are told of it when they come in`() {
        val scene = scene()
        assertThat(home.home(scene.owner, scene.bunch).suspension).isNull()

        val suspension = suspend(scene.bunch, endsAt = null)

        val notice = home.home(scene.owner, scene.bunch).suspension!!
        assertThat(notice.permanent).isTrue()
        assertThat(notice.endsAt).isNull()
        assertThat(home.home(scene.outsider, scene.bunch).suspension).isNull()

        jdbc.update("UPDATE bunch_suspensions SET released_at = now() WHERE id = ?", suspension)
        assertThat(home.home(scene.owner, scene.bunch).suspension).isNull()
    }

    private fun scene(): Scene {
        val owner = member()
        val bunch = publicBunch(owner)
        val mate = member()
        join(mate, issue(owner, bunch))
        val now = Instant.now()
        val bundle = bundles.saveAndFlush(
            Bundle(
                bunchId = bunch,
                createdBy = owner,
                status = BundleStatus.PUBLISHED,
                title = "공개 번들",
                visibility = Visibility.PUBLIC,
                createdAt = now,
                publishedAt = now
            )
        ).id
        val outsider = member()
        publicBunch(outsider)

        return Scene(owner, mate, bunch, bundle, outsider)
    }

    private fun publicBunch(member: Long): Long = create(member).id.also {
        jdbc.update("UPDATE bunches SET visibility = 'PUBLIC' WHERE id = ?", it)
    }

    private fun suspend(
        bunch: Long,
        endsAt: Instant?
    ): Long {
        // Only one suspension of a bunch is open at a time.
        jdbc.update(
            "UPDATE bunch_suspensions SET released_at = now() WHERE bunch_id = ? AND released_at IS NULL",
            bunch
        )
        return jdbc.queryForObject(
            "INSERT INTO bunch_suspensions (bunch_id, period, started_at, ends_at) VALUES (?, ?, now(), ?) " +
                "RETURNING id",
            Long::class.java,
            bunch,
            if (endsAt == null) "PERMANENT" else "DAYS_7",
            endsAt?.let(Timestamp::from)
        )!!
    }

    // The database keeps microseconds.
    private fun daysFromNow(days: Long): Instant =
        Instant.now().plus(days, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MICROS)

    private fun seenBy(
        member: Long,
        scene: Scene
    ): Boolean = scene.bundle in access.visibleBundleIds(member, listOf(scene.bundle), forFeed = false)

    private fun feedOf(
        member: Long,
        scene: Scene
    ): Boolean = scene.bundle in access.visibleBundleIds(member, listOf(scene.bundle), forFeed = true)

    private fun listedFor(
        member: Long,
        scene: Scene
    ): List<Long> = access.publishedBundles(member, scene.bunch, PageRequest.of(0, 10)).content.map { it.id }

    private fun actor(memberId: Long) = BundleActor(memberId, "session-$memberId")

    private data class Scene(
        val owner: Long,
        val mate: Long,
        val bunch: Long,
        val bundle: Long,
        val outsider: Long
    )
}
