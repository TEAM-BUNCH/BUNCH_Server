package com.bunch.photo.domain

import org.springframework.data.domain.Pageable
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

    @Query(
        """SELECT s
        FROM PhotoUploadSession s
        WHERE s.status = com.bunch.photo.domain.PhotoUploadSessionStatus.PRESIGNED
          AND s.createdAt <= :createdBefore
        ORDER BY s.expiresAt ASC, s.id ASC"""
    )
    fun findPresignedForSweep(
        @Param("createdBefore") createdBefore: Instant,
        pageable: Pageable
    ): List<PhotoUploadSession>

    @Query(
        """SELECT s
        FROM PhotoUploadSession s
        WHERE s.status = com.bunch.photo.domain.PhotoUploadSessionStatus.PRESIGNED
          AND s.createdAt <= :createdBefore
          AND (
              s.expiresAt > :afterExpiresAt
              OR (s.expiresAt = :afterExpiresAt AND s.id > :afterId)
          )
        ORDER BY s.expiresAt ASC, s.id ASC"""
    )
    fun findPresignedForSweepAfter(
        @Param("createdBefore") createdBefore: Instant,
        @Param("afterExpiresAt") afterExpiresAt: Instant,
        @Param("afterId") afterId: UUID,
        pageable: Pageable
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

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(
        """UPDATE PhotoUploadSession s
        SET s.status = com.bunch.photo.domain.PhotoUploadSessionStatus.FAILED,
            s.errorCode = :errorCode,
            s.updatedAt = :now
        WHERE s.id = :id AND s.status = com.bunch.photo.domain.PhotoUploadSessionStatus.PRESIGNED"""
    )
    fun transitionPresignedToFailed(
        @Param("id") id: UUID,
        @Param("errorCode") errorCode: String,
        @Param("now") now: Instant
    ): Int
}
