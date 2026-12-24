package com.github.teamjegl.content.webfiction.adapter

import com.github.teamjegl.content.webfiction.application.WebFictionAiPrecheckHook
import com.github.teamjegl.content.webfiction.application.WebFictionPrecheckOutcome
import com.github.teamjegl.content.webfiction.application.WebFictionPrecheckRequest
import com.github.teamjegl.content.webfiction.application.WebFictionSettings
import com.github.teamjegl.content.webfiction.domain.AiPrecheckStatus
import com.github.teamjegl.content.webfiction.domain.ScrapingGuard
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@ConfigurationProperties("content.webfiction")
data class WebFictionProperties(
    val categories: List<String> = listOf("webtoon", "webnovel"),
    val scrapingGuard: ScrapingGuardProperties = ScrapingGuardProperties(),
    val aiPrecheck: AiPrecheckProperties = AiPrecheckProperties(),
) : WebFictionSettings {
    init {
        require(categories.isNotEmpty() && categories.all { it.isNotBlank() }) {
            "content.webfiction.categories must not be empty"
        }
        require(scrapingGuard.enabled) {
            "Anti-scraping guard must stay enabled (Duet-D17)"
        }
        require(scrapingGuard.blockedHosts.any { it.isNotBlank() }) {
            "content.webfiction.scraping-guard.blocked-hosts must not be empty"
        }
        require(aiPrecheck.timeoutMs > 0) {
            "content.webfiction.ai-precheck.timeout-ms must be positive"
        }
    }

    override val targetCategories: Set<String>
        get() = categories.map(String::trim).filter(String::isNotEmpty).toSet()

    override val aiPrecheckEnabled: Boolean
        get() = aiPrecheck.enabled

    override val aiPrecheckTimeoutMs: Long
        get() = aiPrecheck.timeoutMs

    data class ScrapingGuardProperties(
        val enabled: Boolean = true,
        val blockedHosts: List<String> = DEFAULT_BLOCKED_HOSTS,
        val blockedProviderTokens: List<String> = DEFAULT_BLOCKED_TOKENS,
    )

    data class AiPrecheckProperties(
        val enabled: Boolean = false,
        val timeoutMs: Long = DEFAULT_AI_TIMEOUT_MS,
    )

    companion object {
        private const val DEFAULT_AI_TIMEOUT_MS = 2000L
        val DEFAULT_BLOCKED_HOSTS =
            listOf(
                "comic.naver.com",
                "series.naver.com",
                "novel.naver.com",
                "webtoon.kakao.com",
                "page.kakao.com",
                "kakaopage.com",
                "ridibooks.com",
                "munpia.com",
                "joara.com",
                "novelpia.com",
                "lezhin.com",
                "bomtoon.com",
                "toomics.com",
                "mrblue.com",
                "webtoons.com",
            )
        val DEFAULT_BLOCKED_TOKENS =
            listOf(
                "scrape",
                "scraper",
                "crawl",
                "crawler",
                "naver-webtoon",
                "kakao-webtoon",
                "kakaopage",
                "ridibooks",
                "munpia",
                "joara",
                "novelpia",
                "lezhin",
                "bomtoon",
            )
    }
}

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(WebFictionProperties::class)
class WebFictionConfiguration {
    @Bean
    fun scrapingGuard(properties: WebFictionProperties): ScrapingGuard =
        ScrapingGuard(
            blockedHosts = properties.scrapingGuard.blockedHosts.toSet(),
            blockedProviderTokens = properties.scrapingGuard.blockedProviderTokens.toSet(),
        )

    @Bean
    @ConditionalOnMissingBean(WebFictionAiPrecheckHook::class)
    fun disabledWebFictionAiPrecheckHook(): WebFictionAiPrecheckHook = DisabledWebFictionAiPrecheckHook()
}

class DisabledWebFictionAiPrecheckHook : WebFictionAiPrecheckHook {
    override val active: Boolean = false

    override fun precheck(request: WebFictionPrecheckRequest): WebFictionPrecheckOutcome =
        WebFictionPrecheckOutcome(AiPrecheckStatus.DISABLED)
}
