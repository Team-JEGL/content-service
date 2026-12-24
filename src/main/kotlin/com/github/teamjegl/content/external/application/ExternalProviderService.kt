package com.github.teamjegl.content.external.application

import com.github.teamjegl.content.catalog.application.Registration
import com.github.teamjegl.content.catalog.application.WriteContext
import com.github.teamjegl.content.catalog.domain.ContentDraft
import com.github.teamjegl.content.catalog.domain.ExternalId
import com.github.teamjegl.content.category.domain.CategoryKey
import com.github.teamjegl.content.external.domain.ExternalContentDetail
import com.github.teamjegl.content.external.domain.ExternalContentSummary
import com.github.teamjegl.content.external.domain.ExternalImportCommand
import com.github.teamjegl.content.external.domain.ExternalProviderKey
import com.github.teamjegl.content.external.domain.ExternalProviderPolicy
import com.github.teamjegl.content.external.domain.ExternalProviderUsageMode
import com.github.teamjegl.content.shared.domain.DependencyUnavailable
import com.github.teamjegl.content.shared.domain.InvalidInput
import com.github.teamjegl.content.shared.domain.Page
import com.github.teamjegl.content.shared.domain.PageRequest
import com.github.teamjegl.content.shared.domain.ResourceNotFound
import com.github.teamjegl.content.shared.domain.Unprocessable
import org.springframework.stereotype.Service
import java.util.UUID

interface ExternalProviderClient {
    val provider: ExternalProviderKey

    fun search(
        query: String,
        categoryKey: CategoryKey?,
        page: PageRequest,
    ): Page<ExternalContentSummary>

    fun fetchDetail(externalId: String): ExternalContentDetail
}

interface ExternalProviderSettings {
    val nonCommercialOnly: Boolean

    fun isEnabled(provider: ExternalProviderKey): Boolean
}

@Service
class ExternalProviderService(
    private val settings: ExternalProviderSettings,
    clients: List<ExternalProviderClient>,
    private val importPersistence: ExternalImportPersistence,
) {
    private val clientByProvider: Map<ExternalProviderKey, ExternalProviderClient> =
        clients.associateBy(ExternalProviderClient::provider)

    fun listPolicies(): List<ExternalProviderPolicy> =
        ExternalProviderKey.entries.map { provider ->
            ExternalProviderPolicy(
                provider = provider,
                enabled = settings.isEnabled(provider),
                nonCommercialOnly = settings.nonCommercialOnly,
            )
        }

    fun search(
        rawProvider: String,
        query: String,
        categoryKey: CategoryKey?,
        page: PageRequest,
    ): Page<ExternalContentSummary> {
        val provider = resolveProvider(rawProvider)
        if (provider.usageMode == ExternalProviderUsageMode.DETAIL_ONLY_NO_STORE) {
            throw Unprocessable(PROVIDER_DETAIL_ONLY)
        }
        requireEnabled(provider)
        if (categoryKey != null && !provider.supportsCategory(categoryKey)) {
            throw InvalidInput("#/query/categoryKey", "UNSUPPORTED")
        }
        return clientFor(provider).search(query, categoryKey, page)
    }

    fun getDetail(
        rawProvider: String,
        externalId: String,
    ): ExternalContentDetail {
        val provider = resolveProvider(rawProvider)
        requireEnabled(provider)
        if (!provider.validExternalId(externalId)) {
            throw InvalidInput("/externalId", "PATTERN")
        }
        val detail = clientFor(provider).fetchDetail(externalId)
        return if (provider.usageMode == ExternalProviderUsageMode.DETAIL_ONLY_NO_STORE) {
            detail.copy(persisted = false)
        } else {
            detail
        }
    }

    fun importContent(
        rawProvider: String,
        command: ExternalImportCommand,
        idempotencyKey: UUID,
        requestHash: String,
        context: WriteContext,
    ): Registration {
        val provider = resolveStorableProvider(rawProvider, command)
        val scopedHash = "${provider.key}:$requestHash"
        importPersistence.findReplay(idempotencyKey, scopedHash, context)?.let { return it }

        val detail = clientFor(provider).fetchDetail(command.externalId)
        val targetCategory = command.categoryKey ?: detail.categoryKey
        val draft =
            ContentDraft(
                categoryKey = targetCategory,
                title = detail.title,
                originalTitle = detail.originalTitle,
                description = detail.description,
                parentId = null,
                releaseDate = detail.releaseDate,
                attributes = detail.attributes,
                visibility = command.visibility,
                tags = detail.tags,
                externalIds = listOf(ExternalId(provider.key, detail.externalId)),
            )
        return importPersistence.registerApproved(draft, idempotencyKey, scopedHash, context)
    }

    private fun resolveStorableProvider(
        rawProvider: String,
        command: ExternalImportCommand,
    ): ExternalProviderKey {
        val provider = resolveProvider(rawProvider)
        if (provider.usageMode != ExternalProviderUsageMode.CATALOG_PERSIST) {
            throw Unprocessable(PROVIDER_NOT_STORABLE)
        }
        requireEnabled(provider)
        validateImportCommand(provider, command)
        return provider
    }

    private fun validateImportCommand(
        provider: ExternalProviderKey,
        command: ExternalImportCommand,
    ) {
        if (!provider.validExternalId(command.externalId)) {
            throw InvalidInput("/externalId", "PATTERN")
        }
        if (command.categoryKey != null && !provider.supportsCategory(command.categoryKey)) {
            throw InvalidInput("/categoryKey", "UNSUPPORTED")
        }
    }

    private fun resolveProvider(raw: String): ExternalProviderKey {
        if (ExternalProviderKey.isExcluded(raw)) throw Unprocessable(PROVIDER_EXCLUDED)
        return ExternalProviderKey.fromKey(raw) ?: throw ResourceNotFound()
    }

    private fun requireEnabled(provider: ExternalProviderKey) {
        if (!settings.nonCommercialOnly || !settings.isEnabled(provider)) {
            throw DependencyUnavailable(PROVIDER_DISABLED)
        }
    }

    private fun clientFor(provider: ExternalProviderKey): ExternalProviderClient =
        clientByProvider[provider] ?: throw DependencyUnavailable(PROVIDER_DISABLED)

    companion object {
        const val PROVIDER_EXCLUDED = "EXTERNAL_PROVIDER_EXCLUDED"
        const val PROVIDER_DETAIL_ONLY = "EXTERNAL_PROVIDER_DETAIL_ONLY"
        const val PROVIDER_NOT_STORABLE = "EXTERNAL_PROVIDER_NOT_STORABLE"
        const val PROVIDER_DISABLED = "EXTERNAL_PROVIDER_DISABLED"
        const val EXTERNAL_NOT_FOUND = "EXTERNAL_CONTENT_NOT_FOUND"
    }
}
