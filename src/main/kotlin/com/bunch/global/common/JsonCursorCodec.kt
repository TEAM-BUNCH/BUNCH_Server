package com.bunch.global.common

import com.bunch.global.exception.BusinessException
import com.bunch.global.exception.ErrorCode
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.stereotype.Component
import java.util.Base64

/** Base64URL JSON cursor serializer/deserializer with uniform bounds and error mapping. */
@Component
class JsonCursorCodec(
    private val mapper: ObjectMapper
) {
    fun encode(cursor: Any): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(mapper.writeValueAsBytes(cursor))

    fun <T> decode(
        token: String,
        maxLength: Int,
        type: Class<T>,
        allowBlank: Boolean = false
    ): T = try {
        if ((!allowBlank && token.isBlank()) || token.length > maxLength) {
            throw BusinessException(ErrorCode.INVALID_INPUT)
        }
        mapper.readValue(Base64.getUrlDecoder().decode(token), type)
    } catch (ex: BusinessException) {
        throw ex
    } catch (_: Exception) {
        throw BusinessException(ErrorCode.INVALID_INPUT)
    }
}
