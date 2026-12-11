package com.github.teamjegl.content.tag.adapter

import com.github.teamjegl.content.catalog.domain.PrincipalRef
import com.github.teamjegl.content.catalog.domain.PrincipalType
import com.github.teamjegl.content.catalog.domain.Viewer
import com.github.teamjegl.content.shared.web.REVIEW_MANAGE
import com.github.teamjegl.content.shared.web.hasMfa
import org.springframework.http.MediaType
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
internal class TagController(
    private val store: JdbcTagStore,
) {
    @GetMapping("/api/v1/tags", produces = [MediaType.APPLICATION_JSON_VALUE])
    fun searchTags(
        @RequestParam(required = false) prefix: String?,
        @RequestParam(required = false) limit: String?,
        authentication: JwtAuthenticationToken,
    ): TagList {
        val query = TagQuery.parse(prefix, limit)
        val principal = PrincipalRef(PrincipalType.USER, UUID.fromString(authentication.token.subject))
        val reviewer =
            authentication.authorities.any { it.authority == "SCOPE_$REVIEW_MANAGE" } &&
                hasMfa(authentication.token)
        return TagList(store.search(query, Viewer(principal, reviewer)))
    }
}

internal data class TagList(
    val items: List<TagUsage>,
)

internal data class TagUsage(
    val tag: String,
    val usageCount: Long,
)
