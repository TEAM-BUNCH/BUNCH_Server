package com.bunch.global.common

import java.security.MessageDigest
import java.util.HexFormat

/** Shared SHA-256 hex digest helpers for request idempotency fingerprints and content hashes. */
object Sha256 {
    private val hexFormat: HexFormat = HexFormat.of()

    fun toHex(digestBytes: ByteArray): String = hexFormat.formatHex(digestBytes)

    fun hex(bytes: ByteArray): String = toHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    fun hex(text: String): String = hex(text.toByteArray(Charsets.UTF_8))

    fun lengthPrefixed(vararg values: Any): String = hex(
        values.joinToString("") { value ->
            val text = value.toString()
            "${text.length}:$text"
        }
    )

    fun joined(delimiter: String, values: Iterable<Any?>): String =
        hex(values.joinToString(delimiter) { it?.toString() ?: "null" })
}
