package com.github.teamjegl.content.shared.web

import com.github.teamjegl.content.shared.domain.isUuid7
import com.nimbusds.jwt.SignedJWT
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpMethod
import org.springframework.security.authorization.AuthorizationDecision
import org.springframework.security.authorization.AuthorizationManager
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtIssuerValidator
import org.springframework.security.oauth2.jwt.JwtTypeValidator
import org.springframework.security.oauth2.jwt.JwtValidators
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.access.intercept.RequestAuthorizationContext
import java.time.Instant

const val CATALOG_READ = "content.catalog:read"
const val CATALOG_WRITE = "content.catalog:write"
const val CATEGORY_MANAGE = "content.category:manage"
const val REVIEW_MANAGE = "content.review:manage"

/**
 * Reads `amr` as a JSON string array only. Spring's `getClaimAsStringList` would turn a scalar `"mfa"` into a
 * one-element list; such tokens are already rejected by the decoder's claim validation, and this check stays strict.
 */
fun hasMfa(jwt: Jwt): Boolean = (jwt.claims["amr"] as? List<*>)?.contains("mfa") == true

@ConfigurationProperties("content.security")
data class ContentSecurityProperties(
    val issuer: String,
    val jwkSetUri: String = "",
)

/**
 * Resource server rules. Reads need a user token with `content.catalog:read`; registering and editing content needs
 * a user token with `content.catalog:write`. Category management is an
 * administrator action: a user token with `content.category:manage` and MFA (`amr` contains `mfa`), the same
 * rule challenge-service applies to `challenge:manage`. The role mapping for admin scopes is D-B16 (open).
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ContentSecurityProperties::class)
class ContentSecurity(
    private val settings: ContentSecurityProperties,
) {
    @Bean
    fun jwtDecoder(): NimbusJwtDecoder {
        val builder =
            if (settings.jwkSetUri.isBlank()) {
                NimbusJwtDecoder.withIssuerLocation(settings.issuer)
            } else {
                NimbusJwtDecoder.withJwkSetUri(settings.jwkSetUri)
            }
        val decoder = builder.jwsAlgorithm(SignatureAlgorithm.RS256).build()
        val tokenType = JwtTypeValidator("at+jwt", "application/at+jwt", "JWT").apply { setAllowEmpty(true) }
        val standard = JwtValidators.createDefaultWithValidators(JwtIssuerValidator(settings.issuer), tokenType)
        decoder.setJwtValidator { jwt ->
            val result = standard.validate(jwt)
            if (result.hasErrors()) result else validateClaims(jwt)
        }
        return decoder
    }

    @Bean
    fun security(
        http: HttpSecurity,
        problems: Problems,
    ): SecurityFilterChain {
        http
            .csrf { it.disable() }
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .authorizeHttpRequests {
                val read = access(CATALOG_READ, admin = false)
                val write = access(CATALOG_WRITE, admin = false)
                val manage = access(CATEGORY_MANAGE, admin = true)
                val review = access(REVIEW_MANAGE, admin = true)
                it.requestMatchers(HttpMethod.GET, "/api/v1/categories").access(read)
                it
                    .requestMatchers(
                        HttpMethod.GET,
                        "/api/v1/contents",
                        "/api/v1/contents/*",
                        "/api/v1/contents/*/children",
                        "/api/v1/tags",
                        "/api/v1/external-content-ids",
                        "/api/v1/external-providers",
                        "/api/v1/external-providers/*/search",
                        "/api/v1/external-providers/*/items/*",
                        "/api/v1/contents/*/like",
                        "/api/v1/contents/*/reviews",
                        "/api/v1/contents/*/reviews/*",
                    ).access(read)
                it.requestMatchers(HttpMethod.POST, "/api/v1/contents").access(write)
                it.requestMatchers(HttpMethod.PATCH, "/api/v1/contents/*").access(write)
                it.requestMatchers(HttpMethod.POST, "/api/v1/external-providers/*/imports").access(write)
                // E4-01 likes and reviews reuse the catalog scopes until a preference scope is decided.
                it.requestMatchers(HttpMethod.PUT, "/api/v1/contents/*/like").access(write)
                it.requestMatchers(HttpMethod.DELETE, "/api/v1/contents/*/like").access(write)
                it.requestMatchers(HttpMethod.POST, "/api/v1/contents/*/reviews").access(write)
                it.requestMatchers(HttpMethod.PATCH, "/api/v1/contents/*/reviews/*").access(write)
                it.requestMatchers(HttpMethod.DELETE, "/api/v1/contents/*/reviews/*").access(write)
                it.requestMatchers(HttpMethod.POST, "/api/v1/categories").access(manage)
                it.requestMatchers(HttpMethod.PATCH, "/api/v1/categories/*").access(manage)
                it.requestMatchers(HttpMethod.GET, "/api/v1/content-reviews").access(review)
                it.requestMatchers(HttpMethod.POST, "/api/v1/contents/*/review-decisions").access(review)
                it.anyRequest().denyAll()
            }.oauth2ResourceServer {
                it.jwt { }
                it.authenticationEntryPoint { request, response, _ ->
                    val challenge =
                        if (request.getHeader("Authorization") == null) "Bearer" else "Bearer error=\"invalid_token\""
                    response.setHeader("WWW-Authenticate", challenge)
                    problems.write(request, response, 401, "AUTH_UNAUTHENTICATED")
                }
                it.accessDeniedHandler { request, response, _ ->
                    val code = request.getAttribute(FAILURE) as? String ?: "AUTH_FORBIDDEN"
                    val scope = request.getAttribute(REQUIRED_SCOPE) as? String
                    if (code == "AUTH_INSUFFICIENT_SCOPE" && scope != null) {
                        response.setHeader("WWW-Authenticate", "Bearer error=\"insufficient_scope\", scope=\"$scope\"")
                    }
                    problems.write(request, response, 403, code)
                }
            }
        return http.build()
    }

    private fun access(
        scope: String,
        admin: Boolean,
    ): AuthorizationManager<RequestAuthorizationContext> =
        AuthorizationManager { authentication, context ->
            val token = authentication.get() as? JwtAuthenticationToken
            val failure =
                when {
                    token == null -> "AUTH_FORBIDDEN"
                    token.authorities.none { it.authority == "SCOPE_$scope" } -> "AUTH_INSUFFICIENT_SCOPE"
                    !userToken(token.token) -> "AUTH_FORBIDDEN"
                    admin && !hasMfa(token.token) -> "AUTH_MFA_REQUIRED"
                    else -> null
                }
            if (failure != null) {
                context.request.setAttribute(FAILURE, failure)
                context.request.setAttribute(REQUIRED_SCOPE, scope)
            }
            AuthorizationDecision(failure == null)
        }

    private fun userToken(jwt: Jwt): Boolean =
        isUuid7(jwt.subject) && jwt.subject != jwt.getClaimAsString("client_id") &&
            userClaims.all(jwt.claims::containsKey)

    private fun validateClaims(jwt: Jwt): OAuth2TokenValidatorResult {
        val raw = SignedJWT.parse(jwt.tokenValue).payload.toJSONObject()
        val valid =
            (jwt.headers["kid"] as? String)?.isNotBlank() == true &&
                jwt.audience.orEmpty().contains(AUDIENCE) &&
                validLifetime(jwt) &&
                raw.nonemptyString("sub", MAX_CLAIM) && raw.nonemptyString("client_id", MAX_CLAIM) &&
                raw.nonemptyString("jti", MAX_CLAIM) && raw["scope"] is String &&
                wellFormedUserClaims(raw)
        return if (valid) {
            OAuth2TokenValidatorResult.success()
        } else {
            OAuth2TokenValidatorResult.failure(OAuth2Error("invalid_token"))
        }
    }

    /**
     * User claims are optional (service tokens have none), but when present they must have the shape of
     * AUTH_INTERFACE: `roles` and `amr` are arrays of non-empty strings, `sid` a non-empty string and
     * `auth_time` a positive integer (NumericDate). Any other shape rejects the whole token as invalid.
     */
    private fun wellFormedUserClaims(raw: Map<String, Any?>): Boolean =
        raw.optional("roles", ::stringArray) &&
            raw.optional("amr", ::stringArray) &&
            raw.optional("sid", ::sessionId) &&
            raw.optional("auth_time", ::numericDate)

    private fun Map<String, Any?>.optional(
        name: String,
        valid: (Any?) -> Boolean,
    ) = !containsKey(name) || valid(get(name))

    private fun stringArray(value: Any?) = value is List<*> && value.all { it is String && it.isNotBlank() }

    private fun sessionId(value: Any?) = value is String && value.isNotBlank() && value.length <= MAX_CLAIM

    private fun numericDate(value: Any?) = (value is Long || value is Int) && (value as Number).toLong() > 0

    private fun validLifetime(jwt: Jwt): Boolean {
        val issued = jwt.issuedAt
        val expires = jwt.expiresAt
        return issued != null && expires != null &&
            issued <= Instant.now().plusSeconds(CLOCK_SKEW_SECONDS) && expires > issued &&
            expires <= issued.plusSeconds(MAX_LIFETIME_SECONDS)
    }

    private fun Map<String, Any?>.nonemptyString(
        name: String,
        max: Int,
    ) = (get(name) as? String)?.let { it.isNotBlank() && it.length <= max } == true

    private companion object {
        const val AUDIENCE = "content-service"
        const val FAILURE = "content.auth.failure"
        const val REQUIRED_SCOPE = "content.auth.requiredScope"
        const val MAX_CLAIM = 255
        const val CLOCK_SKEW_SECONDS = 60L
        const val MAX_LIFETIME_SECONDS = 900L
        val userClaims = setOf("roles", "auth_time", "amr", "sid")
    }
}
