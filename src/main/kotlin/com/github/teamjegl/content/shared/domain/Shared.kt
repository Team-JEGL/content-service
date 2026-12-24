package com.github.teamjegl.content.shared.domain

import java.util.UUID
import java.util.concurrent.ThreadLocalRandom

/** One rejected request field. [pointer] is an RFC 6901 pointer or `#/query/<name>`. */
data class FieldViolation(
    val pointer: String,
    val code: String,
)

/** A business failure that maps onto an RFC 9457 problem with the given [code]. */
sealed class ContentFailure(
    val code: String,
) : RuntimeException(code)

class InvalidInput(
    val violations: List<FieldViolation>,
) : ContentFailure("VALIDATION_FAILED") {
    constructor(pointer: String, code: String) : this(listOf(FieldViolation(pointer, code)))
}

class ResourceNotFound(
    code: String = "RESOURCE_NOT_FOUND",
) : ContentFailure(code)

/** The caller may see the resource but is not allowed to change it (403). */
class ContentForbidden : ContentFailure("AUTH_FORBIDDEN")

/** `If-Match` does not match the current version (412). */
class PreconditionFailed : ContentFailure("PRECONDITION_FAILED")

/** The request is well formed but cannot be processed as sent (422), for example a reused Idempotency-Key. */
class Unprocessable(
    code: String,
) : ContentFailure(code)

class ContentConflict(
    code: String,
) : ContentFailure(code)

class RateLimited(
    val retryAfterSeconds: Long,
    code: String = "RATE_LIMITED",
) : ContentFailure(code) {
    init {
        require(retryAfterSeconds >= 0)
    }
}

class DependencyUnavailable(
    code: String = "DEPENDENCY_UNAVAILABLE",
    val retryAfterSeconds: Long? = null,
) : ContentFailure(code) {
    init {
        require(retryAfterSeconds == null || retryAfterSeconds >= 0)
    }
}

data class PageRequest(
    val number: Int,
    val size: Int,
) {
    init {
        require(number >= 0 && size in 1..MAX_PAGE_SIZE)
    }

    val offset: Long get() = number.toLong() * size

    companion object {
        const val MAX_PAGE_SIZE = 100
        const val DEFAULT_PAGE_SIZE = 20
    }
}

data class Page<T>(
    val items: List<T>,
    val request: PageRequest,
    val totalElements: Long,
) {
    val totalPages: Long get() = (totalElements + request.size - 1) / request.size
}

private val uuid7 = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")

fun isUuid7(value: String?): Boolean = value != null && uuid7.matches(value)

/** RFC 9562 UUID v7: 48-bit Unix milliseconds, version 7, random bits, IETF variant. */
fun newId(): UUID {
    val random = ThreadLocalRandom.current()
    val high = (System.currentTimeMillis() shl 16) or 0x7000L or random.nextLong(0x1000)
    val low = random.nextLong().ushr(2) or Long.MIN_VALUE
    return UUID(high, low)
}
