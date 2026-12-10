package com.github.teamjegl.content

import org.springframework.boot.SpringApplication
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.context.annotation.Bean
import org.springframework.scheduling.annotation.EnableScheduling
import java.time.Clock

@SpringBootApplication
@EnableScheduling
class ContentApplication {
    @Bean
    fun clock(): Clock = Clock.systemUTC()
}

@Suppress("SpreadOperator")
fun main(args: Array<String>) {
    SpringApplication(ContentApplication::class.java).run(*args)
}
