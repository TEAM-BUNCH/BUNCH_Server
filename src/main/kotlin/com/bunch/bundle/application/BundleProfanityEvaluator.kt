package com.bunch.bundle.application

import com.bunch.bunch.domain.BunchMembershipRepository
import com.bunch.bundle.api.dto.BundleCommentProfanity
import com.bunch.bundle.api.dto.BundleProfanityState
import com.bunch.bundle.domain.Bundle
import com.bunch.bundle.domain.BundleCommentRepository
import com.bunch.bundle.domain.BundleParticipantRepository
import com.bunch.bundle.domain.BundlePhotoRepository
import com.bunch.bundle.domain.BundleStatus
import com.bunch.bundle.domain.BundleText
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.profanity.ProfanityDictionary
import com.bunch.global.profanity.ProfanityFilter
import org.springframework.stereotype.Component

/** Evaluates and persists draft profanity state and publish blockers for a bundle. */
@Component
class BundleProfanityEvaluator(
    private val participants: BundleParticipantRepository,
    private val memberships: BunchMembershipRepository,
    private val comments: BundleCommentRepository,
    private val photos: BundlePhotoRepository,
    private val profanity: ProfanityFilter
) {
    fun publishBlockers(
        bundle: Bundle,
        profanityState: BundleProfanityState = draftProfanity(bundle, profanity.current())
    ): List<String> {
        val result = mutableListOf<String>()
        if (bundle.title.isBlank()) result.add("TITLE_REQUIRED")
        if (BundleText.titleTooLong(bundle.title)) {
            result.add("TITLE_TOO_LONG")
        }
        val people = participants.findAllByBundleIdOrderByJoinedAtAscIdAsc(bundle.id).map { it.memberId }
        val active = memberships.findAllByBunchIdAndStatus(bundle.bunchId).map { it.member.id }.toSet()
        if (people.size < 2) result.add("PARTICIPANTS_REQUIRED")
        if (people.any { it !in active }) result.add("PARTICIPANT_INACTIVE")
        val written = comments.findAllByBundleIdOrderByIdAsc(bundle.id)
            .filter { it.content.isNotBlank() }
            .map { it.memberId }.toSet()
        if (people.any { it !in written }) result.add("COMMENTS_REQUIRED")
        val rows = photos.findAllByBundleIdOrderByPositionAscIdAsc(bundle.id)
        if (rows.size !in 1..20) result.add("PHOTOS_REQUIRED")
        if (profanityState.titleHasProhibitedWord) result.add("TITLE_PROHIBITED_WORD")
        if (profanityState.comments.any { it.hasProhibitedWord }) result.add("COMMENTS_PROHIBITED_WORD")
        return result
    }

    fun draftProfanity(bundle: Bundle, dictionary: ProfanityDictionary): BundleProfanityState {
        val rows = comments.findAllByBundleIdOrderByIdAsc(bundle.id).associateBy { it.memberId }
        val people = participants.findAllByBundleIdOrderByJoinedAtAscIdAsc(bundle.id)
        return BundleProfanityState(
            dictionary.version,
            dictionary.contains(bundle.title),
            people.map { BundleCommentProfanity(it.memberId, dictionary.contains(rows[it.memberId]?.content.orEmpty())) }
        )
    }

    fun eventProfanity(bundle: Bundle): BundleProfanityState? =
        if (bundle.status == BundleStatus.DRAFT) draftProfanity(bundle, profanity.current()) else null

    fun persistProfanity(bundle: Bundle, state: BundleProfanityState) {
        bundle.profanityDictionaryVersion = state.dictionaryVersion
        bundle.titleHasProhibitedWord = state.titleHasProhibitedWord
        val flags = state.comments.associate { it.memberId to it.hasProhibitedWord }
        comments.findAllByBundleIdOrderByIdAsc(bundle.id).forEach { row ->
            flags[row.memberId]?.let { row.hasProhibitedWord = it }
        }
    }

    fun refreshProfanity(bundle: Bundle, dictionary: ProfanityDictionary): BundleProfanityState =
        draftProfanity(bundle, dictionary).also { persistProfanity(bundle, it) }

    fun rejectProhibitedPublish(state: BundleProfanityState) {
        val fields = mutableListOf<String>()
        if (state.titleHasProhibitedWord) fields.add("title")
        val rejectedMembers = state.comments.filter { it.hasProhibitedWord }.map { it.memberId }
        if (rejectedMembers.isNotEmpty()) fields.add("comments")
        if (fields.isNotEmpty()) {
            val detail = mutableMapOf<String, Any>("fields" to fields.toList())
            if (rejectedMembers.isNotEmpty()) detail["commentMemberIds"] = rejectedMembers
            throw BusinessException(ErrorCode.PROHIBITED_WORD, detail)
        }
    }
}
