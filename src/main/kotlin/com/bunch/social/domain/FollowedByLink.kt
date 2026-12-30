package com.bunch.social.domain

/** A bunch the current bunch follows that follows the candidate (feed 6.4.3 reason 1·2). */
interface FollowedByLink {
    val candidateId: Long
    val middleBunchName: String
}
