package com.bunch.global.redis

import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.core.script.DefaultRedisScript
import org.springframework.stereotype.Component

/** Fixed-window counter operations backed by Redis Lua scripts. */
@Component
class RedisFixedWindowRateLimiter(
    private val redis: StringRedisTemplate
) {
    fun consume(
        key: String,
        limit: Int,
        windowSeconds: Long
    ) {
        if (redis.execute(CONSUME, listOf(key), limit.toString(), windowSeconds.toString()) != 1L) {
            throw BusinessException(ErrorCode.RATE_LIMITED)
        }
    }

    fun giveBack(key: String) {
        redis.execute(GIVE_BACK, listOf(key))
    }

    fun delete(keys: Collection<String>) {
        redis.delete(keys)
    }

    private companion object {
        val CONSUME = DefaultRedisScript(
            """local count = tonumber(redis.call('GET', KEYS[1]) or '0')
               if count >= tonumber(ARGV[1]) then return 0 end
               count = redis.call('INCR', KEYS[1])
               if count == 1 then redis.call('EXPIRE', KEYS[1], ARGV[2]) end
               return 1""".trimIndent(),
            Long::class.java
        )
        val GIVE_BACK = DefaultRedisScript(
            """if tonumber(redis.call('GET', KEYS[1]) or '0') > 0 then return redis.call('DECR', KEYS[1]) end
               return 0""".trimIndent(),
            Long::class.java
        )
    }
}
