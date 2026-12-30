package com.bunch.member.application

import com.bunch.global.image.ImageUrls
import com.bunch.bunch.application.BunchService
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.redis.RefreshTokenRepository
import com.bunch.member.domain.AccountStatus
import com.bunch.member.domain.MemberRepository
import com.bunch.member.domain.SignupStatus
import com.bunch.member.api.dto.MemberResponse
import com.bunch.member.api.dto.MemberSuspensionResponse
import org.springframework.dao.DataAccessException
import org.springframework.stereotype.Service

@Service
class MemberService(
    private val imageUrls: ImageUrls,
    private val members: MemberRepository,
    private val sessions: RefreshTokenRepository,
    private val bunches: BunchService,
    private val suspensions: MemberSuspensionGuard
) {
    fun get(memberId: Long, sessionId: String): MemberResponse {
        val member = members.findById(memberId).orElse(null)
        if (member == null || member.accountStatus != AccountStatus.ACTIVE) {
            sessions.delete(sessionId, memberId)
            throw BusinessException(ErrorCode.UNAUTHORIZED)
        }
        return MemberResponse(
            member.id,
            member.nickname,
            imageUrls.profile(member.imageKey),
            if (member.signupStatus == SignupStatus.COMPLETED) bunches.defaultBunch(member.id) else null
        )
    }

    fun getSuspension(memberId: Long, sessionId: String): MemberSuspensionResponse? {
        val member = members.findById(memberId).orElse(null)
        if (member == null || member.accountStatus != AccountStatus.ACTIVE) {
            sessions.delete(sessionId, memberId)
            throw BusinessException(ErrorCode.UNAUTHORIZED)
        }
        val active = try {
            suspensions.activeInfo(member.id)
        } catch (_: DataAccessException) {
            throw BusinessException(ErrorCode.AUTH_SESSION_UNAVAILABLE)
        }
        return active?.let(MemberSuspensionResponse::from)
    }
}
