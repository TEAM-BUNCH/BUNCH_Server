package com.bunch.social.domain

/** A member of the current bunch who also belongs to the candidate (feed 6.4.3 reason 3). */
interface MemberRelationLink {
    val candidateId: Long
    val nickname: String
}
