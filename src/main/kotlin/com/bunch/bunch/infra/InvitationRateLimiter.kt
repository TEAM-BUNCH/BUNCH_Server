package com.bunch.bunch.infra

import com.bunch.global.common.Sha256
import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.bunch.global.redis.RedisFixedWindowRateLimiter
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component

@Component
class InvitationRateLimiter(
    private val limiter: RedisFixedWindowRateLimiter,
    @Value("\${bunch.rate-limit.member-invalid-attempts:10}") private val memberLimit: Int,
    @Value("\${bunch.rate-limit.member-window-seconds:600}") private val memberWindowSeconds: Long,
    @Value("\${bunch.rate-limit.public-attempts:60}") private val publicLimit: Int,
    @Value("\${bunch.rate-limit.public-window-seconds:60}") private val publicWindowSeconds: Long
) {
    init {
        require(
            memberLimit > 0 &&
                memberWindowSeconds > 0 &&
                publicLimit > 0 &&
                publicWindowSeconds > 0
        )
    }

    fun publicRequest(remoteAddress: String) {
        val addressHash = Sha256.hex(remoteAddress)
        limiter.consume("bunch:invitation:public:$addressHash", publicLimit, publicWindowSeconds)
    }

    fun invalidInvitation(memberId: Long): Nothing {
        limiter.consume("bunch:invitation:invalid:$memberId", memberLimit, memberWindowSeconds)
        throw BusinessException(ErrorCode.INVALID_INVITATION)
    }
}
