package com.bunch.bundle.domain

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import java.util.UUID

interface BundlePublishPreparationRepository : JpaRepository<BundlePublishPreparation, Long> {
    fun findByBundleIdAndMemberIdAndRequestKey(
        bundleId: Long,
        memberId: Long,
        requestKey: UUID
    ): BundlePublishPreparation?

    fun existsByBundleIdAndMemberId(bundleId: Long, memberId: Long): Boolean

    @Modifying
    @Query("update BundlePublishPreparation p set p.snapshot = null where p.bundleId = :bundleId")
    fun clearSnapshots(bundleId: Long)

    @Modifying
    @Query(
        value = """
            UPDATE bundle_publish_preparations
            SET snapshot = NULL
            WHERE bundle_id = :bundleId AND snapshot @> jsonb_build_object(
                'participants', jsonb_build_array(jsonb_build_object('memberId', CAST(:memberId AS bigint)))
            )
        """,
        nativeQuery = true
    )
    fun invalidateParticipantSnapshots(bundleId: Long, memberId: Long)
}
