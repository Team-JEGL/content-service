package com.github.teamjegl.content.shared.web

import com.github.teamjegl.content.shared.domain.ContentConflict
import com.github.teamjegl.content.shared.domain.ContentFailure
import com.github.teamjegl.content.shared.domain.ContentForbidden
import com.github.teamjegl.content.shared.domain.DependencyUnavailable
import com.github.teamjegl.content.shared.domain.FieldViolation
import com.github.teamjegl.content.shared.domain.InvalidInput
import com.github.teamjegl.content.shared.domain.PreconditionFailed
import com.github.teamjegl.content.shared.domain.RateLimited
import com.github.teamjegl.content.shared.domain.ResourceNotFound
import com.github.teamjegl.content.shared.domain.Unprocessable
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.slf4j.LoggerFactory
import org.slf4j.event.Level
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.converter.HttpMessageNotReadableException
import org.springframework.web.ErrorResponse
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice
import tools.jackson.databind.ObjectMapper
import java.util.Locale
import java.util.UUID

/** Writes RFC 9457 problems with the platform extensions (code, traceId, errors). */
@RestControllerAdvice
class Problems(
    private val mapper: ObjectMapper,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    @ExceptionHandler(Exception::class)
    fun handle(
        failure: Exception,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        when (failure) {
            is ContentFailure -> {
                retryAfter(failure)?.let { response.setHeader("Retry-After", it.toString()) }
                val errors = (failure as? InvalidInput)?.violations.orEmpty()
                write(request, response, status(failure), failure.code, errors)
            }

            is HttpMessageNotReadableException -> {
                write(request, response, 400, "VALIDATION_FAILED")
            }

            is ErrorResponse -> {
                failure.headers.forEach { name, values -> values.forEach { response.addHeader(name, it) } }
                val status = failure.statusCode.value()
                write(request, response, status, requestCodes[status] ?: "REQUEST_REJECTED")
            }

            else -> {
                logger.error("Unhandled request failure", failure)
                write(request, response, 500, "INTERNAL_ERROR")
            }
        }
    }

    private fun status(failure: ContentFailure) =
        when (failure) {
            is InvalidInput -> 400
            is ResourceNotFound -> 404
            is ContentForbidden -> 403
            is ContentConflict -> 409
            is PreconditionFailed -> 412
            is Unprocessable -> 422
            is RateLimited -> HttpStatus.TOO_MANY_REQUESTS.value()
            is DependencyUnavailable -> HttpStatus.SERVICE_UNAVAILABLE.value()
        }

    private fun retryAfter(failure: ContentFailure): Long? =
        when (failure) {
            is RateLimited -> failure.retryAfterSeconds
            is DependencyUnavailable -> failure.retryAfterSeconds
            else -> null
        }

    fun write(
        request: HttpServletRequest,
        response: HttpServletResponse,
        status: Int,
        code: String,
        errors: List<FieldViolation> = emptyList(),
    ) {
        val traceId =
            request
                .getHeader("traceparent")
                ?.takeIf { it.matches(traceparent) }
                ?.substring(3, 35)
                ?.takeUnless { it.all { digit -> digit == '0' } }
                ?: UUID.randomUUID().toString().replace("-", "")
        val slug = code.lowercase(Locale.ROOT).replace('_', '-')
        logger
            .atLevel(if (status >= 500) Level.ERROR else Level.DEBUG)
            .log("Content response status={} code={} traceId={}", status, code, traceId)
        val body =
            linkedMapOf<String, Any>(
                "type" to "urn:team-jegl:problem:$slug",
                "title" to (HttpStatus.resolve(status)?.reasonPhrase ?: "Request failed"),
                "status" to status,
                "instance" to request.requestURI,
                "code" to code,
                "traceId" to traceId,
            )
        if (errors.isNotEmpty()) body["errors"] = errors.map { mapOf("pointer" to it.pointer, "code" to it.code) }
        response.status = status
        response.contentType = MediaType.APPLICATION_PROBLEM_JSON_VALUE
        mapper.writeValue(response.outputStream, body)
    }

    private companion object {
        val traceparent = Regex("00-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}")
        val requestCodes =
            mapOf(
                400 to "VALIDATION_FAILED",
                404 to "RESOURCE_NOT_FOUND",
                405 to "METHOD_NOT_ALLOWED",
                406 to "NOT_ACCEPTABLE",
                415 to "UNSUPPORTED_MEDIA_TYPE",
            )
    }
}
