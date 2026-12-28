package com.bunch.social

import com.bunch.bunch.BunchIntegrationSupport
import com.bunch.bunch.api.dto.BunchDeletionRequest
import com.bunch.bunch.application.BunchDeletionService
import com.bunch.bunch.application.BunchHomeService
import com.bunch.bunch.application.BunchPublicService
import com.bunch.bunch.domain.Visibility
import com.bunch.global.exception.ErrorCode
import com.bunch.notification.application.NotificationService
import com.bunch.notification.domain.NotificationRepository
import com.bunch.notification.domain.NotificationTargetKind
import com.bunch.social.api.dto.BunchReportRequest
import com.bunch.social.application.BunchSocialService
import com.bunch.social.domain.BunchReportReason
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import java.util.UUID

/** A deleted bunch is told apart from a blocked one (5.10.1, 5.10.6), and any member may block (5.10.5). */
@SpringBootTest
@ActiveProfiles("test")
class BunchBlockAndDeletedTargetIntegrationTest : BunchIntegrationSupport() {
    @Autowired
    private lateinit var social: BunchSocialService

    @Autowired
    private lateinit var home: BunchHomeService

    @Autowired
    private lateinit var profile: BunchPublicService

    @Autowired
    private lateinit var deletions: BunchDeletionService

    @Autowired
    private lateinit var notifications: NotificationRepository

    @Autowired
    private lateinit var notificationService: NotificationService

    // A suspension record stays when its bunch is deleted, so the shared cleanup does not remove it.
    @AfterEach
    fun removeSuspensions() {
        jdbc.update("DELETE FROM bunch_suspensions")
    }

    @Test
    fun `the block button is for every member and the unblock button for managers`() {
        val owner = member()
        val viewer = publicBunch(owner)
        val mate = member()
        join(mate, issue(owner, viewer))
        val target = publicBunch(member())

        val forMember = home.home(mate, target).permissions
        val forOwner = home.home(owner, target).permissions
        val forVisitor = home.home(member(), target).permissions

        assertThat(forMember.canBlock).isTrue()
        assertThat(forMember.canUnblock).isFalse()
        assertThat(forOwner.canBlock).isTrue()
        assertThat(forOwner.canUnblock).isTrue()
        assertThat(forVisitor.canBlock).isFalse()
        assertThat(forVisitor.canUnblock).isFalse()
    }

    @Test
    fun `a blocked bunch answers both sides alike and not as deleted`() {
        val owner = member()
        val viewer = publicBunch(owner)
        val targetOwner = member()
        val target = publicBunch(targetOwner)

        social.block(owner, viewer, target)

        assertError(ErrorCode.BUNCH_PROFILE_UNAVAILABLE) { home.home(owner, target) }
        assertError(ErrorCode.BUNCH_PROFILE_UNAVAILABLE) { profile.bundles(owner, target, 0, 20) }
        assertError(ErrorCode.BUNCH_PROFILE_UNAVAILABLE) { home.home(targetOwner, viewer) }
    }

    @Test
    fun `a deleted bunch is answered as deleted on the profile and on what is done to it`() {
        val owner = member()
        val viewer = publicBunch(owner)
        val targetOwner = member()
        val target = publicBunch(targetOwner)

        delete(targetOwner, target)

        assertError(ErrorCode.BUNCH_DELETED) { home.home(owner, target) }
        assertError(ErrorCode.BUNCH_DELETED) { profile.bundles(owner, target, 0, 20) }
        assertError(ErrorCode.BUNCH_DELETED) { social.relations(owner, target, false, 0, 20) }
        assertError(ErrorCode.BUNCH_DELETED) { social.follow(owner, viewer, target) }
        assertError(ErrorCode.BUNCH_DELETED) { social.block(owner, viewer, target) }
        assertError(ErrorCode.BUNCH_DELETED) {
            social.report(owner, viewer, BunchReportRequest(target, BunchReportReason.SPAM))
        }
    }

    @Test
    fun `opening a notification about a deleted bunch says it is unavailable`() {
        val owner = member()
        val viewer = publicBunch(owner)
        val targetOwner = member()
        val target = publicBunch(targetOwner)
        social.follow(targetOwner, target, viewer)
        val notification = notifications.findAll().single {
            it.bunchId == viewer && it.target.kind == NotificationTargetKind.OTHER_BUNCH_PROFILE
        }

        delete(targetOwner, target)
        val opened = notificationService.open(owner, viewer, notification.id)

        assertThat(opened.available).isFalse()
        assertThat(opened.target).isNull()
    }

    private fun publicBunch(member: Long): Long = create(member).id.also {
        jdbc.update("UPDATE bunches SET visibility = ? WHERE id = ?", Visibility.PUBLIC.name, it)
    }

    private fun delete(
        owner: Long,
        bunch: Long
    ) {
        val membership = jdbc.queryForObject(
            "SELECT id FROM bunch_memberships WHERE bunch_id = ? AND member_id = ?",
            Long::class.java,
            bunch,
            owner
        )!!
        val version = jdbc.queryForObject(
            "SELECT membership_version FROM bunches WHERE id = ?",
            Long::class.java,
            bunch
        )!!
        deletions.delete(
            owner,
            bunch,
            UUID.randomUUID(),
            BunchDeletionRequest(membership, version, BunchDeletionService.DELETE_CONFIRMATION)
        )
    }
}
