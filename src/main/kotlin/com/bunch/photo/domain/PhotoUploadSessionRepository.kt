package com.bunch.photo.domain

import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import java.time.Instant
import java.util.UUID

interface PhotoUploadSessionRepository : JpaRepository<PhotoUploadSession, UUID> {
    fun findByIdAndBunchIdAndMemberId(id: UUID, bunchId: Long, memberId: Long): PhotoUploadSession?

    fun findAllByIdInAndBunchIdAndMemberId(
        ids: Collection<UUID>,
        bunchId: Long,
        memberId: Long
    ): List<PhotoUploadSession>

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(
        """UPDATE PhotoUploadSession s
        SET s.status = com.bunch.photo.domain.PhotoUploadSessionStatus.PROCESSING,
            s.updatedAt = :now
        WHERE s.id = :id AND s.status = com.bunch.photo.domain.PhotoUploadSessionStatus.PRESIGNED"""
    )
    fun transitionToProcessing(
        @Param("id") id: UUID,
        @Param("now") now: Instant
    ): Int
}
