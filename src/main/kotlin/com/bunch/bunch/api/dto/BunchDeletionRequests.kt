package com.bunch.bunch.api.dto

data class BunchDeletionRequest(
    val actorMembershipId: Long,
    val expectedMembershipVersion: Long,
    val confirmation: String
)
