package com.bunch.bundle.domain

import com.fasterxml.jackson.databind.JsonNode
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import org.hibernate.annotations.JdbcTypeCode
import org.hibernate.type.SqlTypes
import java.util.UUID

@Entity
@Table(name = "bundle_publish_preparations")
class BundlePublishPreparation(
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    val id: Long = 0,

    @Column(name = "bundle_id", nullable = false)
    val bundleId: Long,

    @Column(name = "member_id", nullable = false)
    val memberId: Long,

    @Column(name = "request_key", nullable = false)
    val requestKey: UUID,

    @Column(nullable = false, length = 64)
    val fingerprint: String,

    // Keep the key after invalidation so a retry cannot silently capture a different draft.
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb")
    val snapshot: JsonNode?
)
