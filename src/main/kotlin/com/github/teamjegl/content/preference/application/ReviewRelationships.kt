package com.github.teamjegl.content.preference.application

import java.util.UUID

data class ReviewRelationship(
    val following: Boolean,
    val blocked: Boolean,
)

interface ReviewRelationships {
    /** One batch of 1–100 distinct authors. A failed batch returns an empty map. */
    fun lookup(
        viewerId: UUID,
        authorIds: List<UUID>,
        deadlineNanos: Long? = null,
    ): Map<UUID, ReviewRelationship>
}
