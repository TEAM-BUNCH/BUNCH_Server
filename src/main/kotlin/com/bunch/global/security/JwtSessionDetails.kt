package com.bunch.global.security

import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import org.springframework.security.core.Authentication

data class JwtSessionDetails(val sessionId: String)

fun Authentication.sessionIdOrNull(): String? = (details as? JwtSessionDetails)?.sessionId

fun Authentication.requireSessionId(): String = sessionIdOrNull() ?: throw BusinessException(ErrorCode.UNAUTHORIZED)
