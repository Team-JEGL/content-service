package com.github.teamjegl.content.preference.adapter

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.core.env.MapPropertySource

class SocialConfigurationTest {
    private val runner =
        ApplicationContextRunner()
            .withUserConfiguration(SocialConfiguration::class.java)

    private val configured =
        runner.withPropertyValues(
            "content.social.base-url=https://social.invalid",
            "content.social.token-url=https://auth.invalid",
            "content.social.client-id=example",
            "content.social.client-secret=private-sentinel",
        )

    @ParameterizedTest
    @ValueSource(strings = ["default", "local", "test"])
    fun startsWithoutSocialCredentials(profile: String) {
        runner
            .withPropertyValues("spring.profiles.active=$profile")
            .run { assertThat(it).hasNotFailed() }
    }

    @ParameterizedTest
    @ValueSource(ints = [0, -1])
    fun rejectsNonPositiveConcurrency(limit: Int) {
        runner.withPropertyValues("content.social.max-concurrent=$limit").run {
            assertThat(it).hasFailed()
            assertThat(it.startupFailure).hasRootCauseMessage("content.social.max-concurrent must be positive")
        }
    }

    @Test
    fun productionRequiresSocialConfiguration() {
        runner.withPropertyValues("spring.profiles.active=production").run {
            assertThat(it).hasFailed()
            assertThat(it.startupFailure).hasRootCauseMessage("content.social.base-url is required")
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["base-url", "token-url", "client-id", "client-secret"])
    fun rejectsBlankProductionSettingWithoutRevealingValues(name: String) {
        configured
            .withInitializer {
                it.environment.setActiveProfiles("local", "prod")
                it.environment.propertySources.addFirst(
                    MapPropertySource("blank", mapOf("content.social.$name" to "   ")),
                )
            }.run {
                assertThat(it).hasFailed()
                assertThat(it.startupFailure).hasRootCauseMessage("content.social.$name is required")
                assertThat(it.startupFailure!!.stackTraceToString()).doesNotContain("private-sentinel")
            }
    }

    @Test
    fun startsWithProductionSettingsAndOnePermit() {
        configured
            .withPropertyValues("spring.profiles.active=prod", "content.social.max-concurrent=1")
            .run { assertThat(it).hasNotFailed() }
    }
}
