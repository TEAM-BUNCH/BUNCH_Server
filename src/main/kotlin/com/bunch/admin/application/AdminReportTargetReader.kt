package com.bunch.admin.application

import com.bunch.admin.api.dto.AdminBunchTarget
import com.bunch.admin.api.dto.AdminBundleLine
import com.bunch.admin.api.dto.AdminBundleTarget
import com.bunch.admin.api.dto.AdminComment
import com.bunch.admin.api.dto.AdminCommentTarget
import com.bunch.admin.api.dto.AdminSuspension
import com.bunch.global.image.ImageUrls
import com.bunch.report.domain.BunchSuspensionRepository
import com.bunch.report.domain.MemberSuspensionRepository
import com.bunch.report.domain.ReportTargetRepository
import com.bunch.report.domain.ReportTargetType
import com.bunch.report.domain.CommentRow
import com.bunch.report.domain.ReportSummary
import com.bunch.report.domain.ReportTargetKey
import com.bunch.report.domain.SnapshotMember
import com.bunch.report.domain.StoredSnapshot
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime

/**
 * The target of a report as the detail shows it: what there is now, and what was stored with the latest report when it
 * is gone. A target that is gone has no images, as they are not kept, but a writer has their current one.
 */
@Component
class AdminReportTargetReader(
    private val targets: ReportTargetRepository,
    private val suspensions: BunchSuspensionRepository,
    private val memberSuspensions: MemberSuspensionRepository,
    private val imageUrls: ImageUrls,
    private val mapper: ObjectMapper,
    private val clock: Clock
) {
    fun bundle(
        key: ReportTargetKey,
        summary: ReportSummary
    ): AdminBundleTarget {
        val now = targets.findBundle(key.targetId)
        if (now != null) {
            return AdminBundleTarget(
                bunchId = now.bunchId,
                title = now.title,
                bunchName = now.bunchName,
                bunchImageUrl = imageUrls.profile(now.bunchImageKey),
                publishedAt = now.publishedAt,
                participantNicknames = targets.findParticipantNicknames(key.targetId),
                photoCount = now.photoCount,
                thumbnailUrls = targets.findPhotoKeys(key.targetId, THUMBNAILS).map(imageUrls::thumbnail),
                hidden = now.hidden,
                suspension = suspension(now.bunchId)
            )
        }
        val stored = stored(summary)
        val content = content(stored)

        return AdminBundleTarget(
            bunchId = stored?.targetBunchId,
            title = content.text("title"),
            bunchName = stored?.targetBunchName,
            bunchImageUrl = null,
            publishedAt = content.time("publishedAt"),
            participantNicknames = stored.nicknames("PARTICIPANT"),
            photoCount = content.number("photoCount"),
            thumbnailUrls = emptyList(),
            hidden = false,
            suspension = null
        )
    }

    fun bunch(
        key: ReportTargetKey,
        summary: ReportSummary
    ): AdminBunchTarget {
        val now = targets.findBunch(key.targetId)
        if (now != null) {
            return AdminBunchTarget(
                name = now.name,
                imageUrl = imageUrls.profile(now.imageKey),
                visibility = now.visibility,
                introduction = now.introduction,
                createdAt = now.createdAt,
                memberCount = now.memberCount,
                bundleCount = now.bundleCount,
                followerCount = now.followerCount,
                blockedByCount = now.blockedByCount,
                mainAdminNickname = now.mainAdminNickname,
                suspension = suspension(key.targetId)
            )
        }
        val stored = stored(summary)
        val content = content(stored)

        return AdminBunchTarget(
            name = stored?.targetBunchName,
            imageUrl = null,
            visibility = content.text("visibility"),
            introduction = content.text("introduction"),
            createdAt = content.time("createdAt"),
            memberCount = content.number("memberCount"),
            bundleCount = content.number("bundleCount"),
            followerCount = content.number("followerCount"),
            blockedByCount = content.number("blockedByCount"),
            mainAdminNickname = stored.nicknames("MAIN_ADMIN").firstOrNull(),
            suspension = null
        )
    }

    /** The original comment and, for a reply, the reply under it. The other replies are only counted (9.3.8). */
    fun comment(
        key: ReportTargetKey,
        summary: ReportSummary
    ): AdminCommentTarget {
        val now = targets.findComment(key.targetId) ?: return storedComment(summary)
        val parent = now.parentId?.let(targets::findComment)
        val line = targets.findBundleLine(now.bundleId)
        // A comment its writer deleted is shown as it was when reported, from the latest snapshot (9.3.3).
        val stored = stored(summary)
        val content = content(stored)
        val parentNode = content.path("parent")
        val comments = listOfNotNull(
            parent?.let {
                val kept = StoredComment(
                    parentNode.text("text"),
                    stored.nicknames("PARENT_AUTHOR").firstOrNull(),
                    parentNode.text("bunchName")
                )
                view(it, ReportTargetType.COMMENT, kept, reported = false)
            },
            view(
                now,
                summary.type,
                StoredComment(content.text("text"), stored.nicknames("AUTHOR").firstOrNull(), stored?.targetBunchName),
                reported = true
            )
        )

        return AdminCommentTarget(
            bundle = AdminBundleLine(line?.title, line?.bunchName, line?.publishedAt),
            comments = comments,
            otherReplyCount = targets.countOtherReplies(now.parentId ?: now.id, now.id),
            authorSuspension = writerSuspension(now.authorMemberId)
        )
    }

    private fun view(
        row: CommentRow,
        type: ReportTargetType,
        kept: StoredComment,
        reported: Boolean
    ) = AdminComment(
        type = type,
        authorMemberId = row.authorMemberId,
        authorNickname = if (row.deleted) kept.authorNickname else row.authorNickname,
        authorImageUrl = imageUrls.profile(row.authorImageKey),
        authorWithdrawn = row.authorWithdrawn,
        bunchName = if (row.deleted) kept.bunchName else row.bunchName,
        createdAt = row.createdAt,
        content = if (row.deleted) kept.text else row.content,
        reported = reported,
        deleted = row.deleted,
        hidden = row.hidden
    )

    // The comment is gone with its bundle: everything comes from the stored snapshot.
    private fun storedComment(summary: ReportSummary): AdminCommentTarget {
        val stored = stored(summary)
        val content = content(stored)
        val bundle = content.path("bundle")
        val parent = content.path("parent")
        val original = if (parent.isObject) {
            storedView(
                parent,
                ReportTargetType.COMMENT,
                stored.member("PARENT_AUTHOR"),
                parent.text("bunchName"),
                reported = false
            )
        } else {
            null
        }
        val reported = storedView(
            content,
            summary.type,
            stored.member("AUTHOR"),
            stored?.targetBunchName,
            reported = true
        )

        return AdminCommentTarget(
            bundle = AdminBundleLine(bundle.text("title"), bundle.text("bunchName"), bundle.time("publishedAt")),
            comments = listOfNotNull(original, reported),
            otherReplyCount = content.number("otherReplyCount"),
            authorSuspension = writerSuspension(stored.member("AUTHOR")?.memberId)
        )
    }

    private fun storedView(
        node: JsonNode,
        type: ReportTargetType,
        author: SnapshotMember?,
        bunchName: String?,
        reported: Boolean
    ): AdminComment {
        // Their images are not kept, so the current one of the writer is shown (planning answer of 2026-12-02).
        val writer = author?.let { targets.findWriter(it.memberId) }

        return AdminComment(
            type = type,
            authorMemberId = author?.memberId,
            authorNickname = author?.nickname,
            authorImageUrl = imageUrls.profile(writer?.imageKey),
            authorWithdrawn = writer?.withdrawn ?: false,
            bunchName = bunchName,
            createdAt = node.time("createdAt"),
            content = node.text("text"),
            reported = reported,
            deleted = true,
            hidden = false
        )
    }

    private fun writerSuspension(memberId: Long?): AdminSuspension? = memberId?.let {
        memberSuspensions.findActive(it, clock.instant())?.let { found ->
            AdminSuspension(found.period, found.startedAt, found.endsAt)
        }
    }

    private fun suspension(bunchId: Long): AdminSuspension? =
        suspensions.findActive(bunchId, clock.instant())?.let { AdminSuspension(it.period, it.startedAt, it.endsAt) }

    private fun stored(summary: ReportSummary): StoredSnapshot? = targets.findSnapshot(summary.reportNo)

    private fun content(stored: StoredSnapshot?): JsonNode = mapper.readTree(stored?.content ?: "{}")

    private fun StoredSnapshot?.nicknames(role: String): List<String?> =
        this?.members.orEmpty().filter { it.role == role }.map { it.nickname }

    private fun StoredSnapshot?.member(role: String): SnapshotMember? =
        this?.members.orEmpty().firstOrNull { it.role == role }

    private fun JsonNode.text(field: String): String? = path(field).takeIf { it.isTextual }?.asText()

    private fun JsonNode.number(field: String): Int? = path(field).takeIf { it.isNumber }?.asInt()

    private fun JsonNode.time(field: String): Instant? = text(field)?.let { OffsetDateTime.parse(it).toInstant() }

    /** What the snapshot keeps of a comment. */
    private data class StoredComment(
        val text: String?,
        val authorNickname: String?,
        val bunchName: String?
    )

    private companion object {
        const val THUMBNAILS = 4
    }
}
