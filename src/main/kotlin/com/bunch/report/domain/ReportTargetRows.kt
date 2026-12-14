package com.bunch.report.domain

import java.time.Instant

/** A reported bundle as it is now. The images are the keys of the stored files. */
data class BundleTargetRow(
    val bunchId: Long,
    val title: String,
    val publishedAt: Instant?,
    val bunchName: String,
    val bunchImageKey: String?,
    val photoCount: Int,
    val hidden: Boolean
)

/** A comment or reply as it is now. */
data class CommentRow(
    val id: Long,
    val bundleId: Long,
    val parentId: Long?,
    val authorMemberId: Long,
    val authorNickname: String?,
    val authorImageKey: String?,
    val authorWithdrawn: Boolean,
    val bunchName: String,
    val content: String,
    val createdAt: Instant,
    val deleted: Boolean,
    val hidden: Boolean
)

/** What is shown of a writer whose comment is gone: their current image, as none is kept. */
data class WriterRow(
    val imageKey: String?,
    val withdrawn: Boolean
)

/** The bundle a comment is under, as the line above it shows it. */
data class BundleLineRow(
    val title: String,
    val publishedAt: Instant?,
    val bunchName: String
)

/** A reported bunch as it is now. */
data class BunchTargetRow(
    val name: String,
    val imageKey: String?,
    val visibility: String,
    val introduction: String,
    val createdAt: Instant,
    val memberCount: Int,
    val bundleCount: Int,
    val followerCount: Int,
    val blockedByCount: Int,
    val mainAdminNickname: String?
)

/** A member of a stored report, by the part they have in it. */
data class SnapshotMember(
    val role: String,
    val memberId: Long,
    val nickname: String?
)

/** What was stored when a report was accepted. [content] is the JSON text of the stored values. */
data class StoredSnapshot(
    val targetBunchId: Long?,
    val targetBunchName: String?,
    val content: String,
    val members: List<SnapshotMember>
)

/** A bundle, comment or reply that an administrator hid or deleted, as the count of a bunch or a writer has it. */
data class CountedContentRow(
    val targetId: Long,
    val action: ModerationActionType,
    val memo: String?,
    val processedAt: Instant
)
