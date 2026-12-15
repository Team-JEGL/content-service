package com.github.teamjegl.content.preference.adapter

import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Lazy
import org.springframework.core.env.Environment
import org.springframework.stereotype.Component

@Component
@Lazy(false)
class SocialConfigurationValidation(
    environment: Environment,
    @Value("\${content.social.max-concurrent:32}") maxConcurrent: Int,
    @Value("\${content.social.base-url:}") baseUrl: String,
    @Value("\${content.social.token-url:}") tokenUrl: String,
    @Value("\${content.social.client-id:svc-content}") clientId: String,
    @Value("\${content.social.client-secret:}") clientSecret: String,
) {
    init {
        require(maxConcurrent > 0) { "content.social.max-concurrent must be positive" }
        if (environment.matchesProfiles("prod", "production")) {
            require(baseUrl.isNotBlank()) { "content.social.base-url is required" }
            require(tokenUrl.isNotBlank()) { "content.social.token-url is required" }
            require(clientId.isNotBlank()) { "content.social.client-id is required" }
            require(clientSecret.isNotBlank()) { "content.social.client-secret is required" }
        }
    }
}
