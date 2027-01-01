package com.bunch.bundle.api.dto

import java.time.Instant

data class CommentKnockRequest(val memberIds: List<Long?>)
data class CommentKnockMembers(val members: List<CommentKnockMember>)
data class CommentKnockMember(
    val memberId: Long,
    val nickname: String?,
    val imageUrl: String?,
    val nextAvailableAt: Instant?
)

enum class CommentKnockStatus { SENT, ALREADY_COMMENTED, NOT_PARTICIPANT, COOLDOWN }

data class CommentKnockResponse(val results: List<CommentKnockResult>)
data class CommentKnockResult(
    val memberId: Long,
    val status: CommentKnockStatus,
    val nextAvailableAt: Instant? = null
)
