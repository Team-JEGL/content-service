package com.github.teamjegl.content.preference.adapter

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.github.teamjegl.content.preference.application.ReviewRelationship
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpServer
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.mock.env.MockEnvironment
import tools.jackson.databind.json.JsonMapper
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.system.measureTimeMillis

class SocialReviewRelationshipsTest {
    private val registry = SimpleMeterRegistry()
    private val timeouts get() = registry.get("content.social.lookup.permit.timeouts").counter().count()
    private val viewer = UUID.fromString("01a22161-fe80-7000-8000-00000000a001")
    private val first = UUID.fromString("01a22161-fe80-7000-8000-00000000a002")
    private val second = UUID.fromString("01a22161-fe80-7000-8000-00000000a003")
    private val authors = listOf(first, second)
    private val follow = """{"authorId":"$first","following":true,"blocked":false}"""
    private val block = """{"authorId":"$second","following":false,"blocked":true}"""
    private val valid = """{"items":[$follow,$block]}"""
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val origin = "http://127.0.0.1:${server.address.port}"
    private val tokenUrl = "$origin/token"
    private val jwk = key.toJSONString()
    private val forms = ConcurrentLinkedQueue<String>()
    private val requests = ConcurrentLinkedQueue<String>()
    private val headers = ConcurrentLinkedQueue<String>()
    private var token = """{"access_token":"test","token_type":"Bearer","expires_in":300}"""
    private var response = valid
    private var status = 200
    private var delay = 0L

    init {
        server.createContext("/") { exchange ->
            exchange.use {
                val auth = it.requestURI.path == "/token"
                val body = it.requestBody.bufferedReader().readText()
                if (auth) {
                    forms.add(body)
                } else {
                    headers.add(it.requestHeaders.getFirst("Authorization"))
                    requests.add("${it.requestMethod} ${it.requestURI} $body")
                }
                val bytes = (if (auth) token else response).toByteArray()
                it.responseHeaders.add("Content-Type", "application/json")
                it.sendResponseHeaders(if (auth) 200 else status, bytes.size.toLong())
                Thread.sleep(delay)
                it.responseBody.write(bytes)
            }
        }
        server.start()
    }

    @AfterEach
    fun stop() = server.stop(0)

    private fun adapter(
        budget: Long = 3000,
        maxConcurrent: Int = 32,
        clock: Clock = Clock.systemUTC(),
    ) = SocialReviewRelationships(
        SocialConfiguration(MockEnvironment(), maxConcurrent, origin, tokenUrl, "svc-content", jwk),
        budget,
        clock,
        registry,
    )

    @Test
    fun refreshesAtSixtySecondsBeforeExpiry() {
        val clock = TestClock()
        val client = adapter(clock = clock)
        assertEquals(2, client.lookup(viewer, authors).size)
        token = token.replace("test", "renewed")
        clock.now = Instant.EPOCH.plusSeconds(239)
        assertEquals(2, client.lookup(viewer, authors).size)
        clock.now = Instant.EPOCH.plusSeconds(240)
        assertEquals(2, client.lookup(viewer, authors).size)
        assertEquals(listOf("Bearer test", "Bearer test", "Bearer renewed"), headers.toList())
        assertEquals(2, forms.size)
    }

    @Test
    fun timedOutWorkerHoldsPermitUntilExit() {
        val started = CompletableFuture<Thread>()
        val release = CompletableFuture<Unit>()
        val clock =
            TestClock {
                if (started.complete(Thread.currentThread())) release.join()
            }
        val client = adapter(maxConcurrent = 1, clock = clock)
        try {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500)
            assertTrue(client.lookup(viewer, authors, deadline).isEmpty())
            assertTrue(started.get(1, TimeUnit.SECONDS).isAlive)
            assertEquals(0.0, timeouts)
            repeat(3) {
                val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100)
                assertTrue(client.lookup(viewer, authors, end).isEmpty())
                assertEquals(it + 1.0, timeouts)
            }
            assertTrue(forms.isEmpty())
        } finally {
            release.complete(Unit)
        }
        started.get(1, TimeUnit.SECONDS).join(2000)
        assertEquals(2, client.lookup(viewer, authors).size)
    }

    @Test
    fun burstWaitsForPermitAndInterruptedWaiterFailsClosed() {
        val entered = CompletableFuture<Unit>()
        val release = CompletableFuture<Unit>()
        val clock = TestClock { if (entered.complete(Unit)) release.join() }
        val client = adapter(maxConcurrent = 1, clock = clock)
        Executors.newVirtualThreadPerTaskExecutor().use { pool ->
            val holder = pool.submit<Int> { client.lookup(viewer, authors).size }
            val waiter = CompletableFuture<Thread>()
            try {
                entered.get(1, TimeUnit.SECONDS)
                val interrupted =
                    pool.submit<Boolean> {
                        waiter.complete(Thread.currentThread())
                        client.lookup(viewer, authors).isEmpty() && Thread.currentThread().isInterrupted
                    }
                waiter.get(1, TimeUnit.SECONDS).interrupt()
                assertTrue(interrupted.get(1, TimeUnit.SECONDS))
                val next = pool.submit<Int> { client.lookup(viewer, authors).size }
                Thread.sleep(100)
                assertTrue(!next.isDone)
                release.complete(Unit)
                assertEquals(2, holder.get(2, TimeUnit.SECONDS))
                assertEquals(2, next.get(2, TimeUnit.SECONDS))
                assertEquals(0.0, timeouts)
                assertEquals(2, requests.size)
            } finally {
                release.complete(Unit)
            }
        }
    }

    @Test
    fun interruptedCallerLeavesPermitWithRunningWorker() {
        val worker = CompletableFuture<Thread>()
        val release = CompletableFuture<Unit>()
        val clock = TestClock { if (worker.complete(Thread.currentThread())) release.join() }
        val client = adapter(maxConcurrent = 1, clock = clock)
        val result = CompletableFuture<Boolean>()
        val caller =
            Thread.startVirtualThread {
                result.complete(client.lookup(viewer, authors).isEmpty() && Thread.currentThread().isInterrupted)
            }
        try {
            worker.get(1, TimeUnit.SECONDS)
            caller.interrupt()
            assertTrue(result.get(1, TimeUnit.SECONDS))
            val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100)
            assertTrue(client.lookup(viewer, authors, end).isEmpty())
            assertEquals(1.0, timeouts)
        } finally {
            release.complete(Unit)
        }
        worker.get(1, TimeUnit.SECONDS).join(2000)
        assertEquals(2, client.lookup(viewer, authors).size)
    }

    @Test
    fun expiredDeadlineSkipsAuthenticationAndDoesNotCountContention() {
        val client = adapter(maxConcurrent = 1)
        assertTrue(client.lookup(viewer, authors, System.nanoTime()).isEmpty())
        assertTrue(forms.isEmpty())
        assertEquals(0.0, timeouts)
        assertEquals(2, client.lookup(viewer, authors).size)
    }

    @Test
    fun failuresLogOnlyStageAndSafeReason() {
        val logger = LoggerFactory.getLogger(SocialReviewRelationships::class.java) as Logger
        val events = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(events)
        try {
            val client = adapter()
            val good = token
            token = "sensitive-body"
            assertTrue(client.lookup(viewer, authors).isEmpty())
            token = good
            status = 401
            response = "sensitive-body"
            assertTrue(client.lookup(viewer, authors).isEmpty())
            assertEquals(2, events.list.size)
            assertTrue(events.list.all { it.throwableProxy == null })
            val tokenFailure = Regex("Social lookup failed stage=token with [A-Za-z]+Exception")
            assertTrue(
                events.list
                    .first()
                    .formattedMessage
                    .matches(tokenFailure),
            )
            assertTrue(events.list.last().formattedMessage == "Social lookup failed stage=lookup with HTTP 401")
        } finally {
            logger.detachAppender(events)
            events.stop()
        }
    }

    private class TestClock(
        private val beforeRead: () -> Unit = {},
    ) : Clock() {
        var now: Instant = Instant.EPOCH

        override fun instant(): Instant {
            beforeRead()
            return now
        }

        override fun getZone() = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId): Clock = fixed(now, zone)
    }

    @Test
    fun signsClientAssertionAndCachesOnlyToken() {
        val client = adapter()
        val result = client.lookup(viewer, authors)
        assertEquals(mapOf(first to ReviewRelationship(true, false), second to ReviewRelationship(false, true)), result)
        response = valid.replace("true", "false")
        assertEquals(ReviewRelationship(false, false), client.lookup(viewer, authors)[first])
        assertEquals(listOf("Bearer test", "Bearer test"), headers.toList())
        val prefix = "POST /api/v1/internal/relationships/lookup "
        val mapper = JsonMapper()
        assertEquals(
            mapper.readTree("""{"viewerId":"$viewer","authorIds":["$first","$second"]}"""),
            mapper.readTree(requests.first().removePrefix(prefix)),
        )
        val form =
            forms.single().split("&").associate {
                it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), Charsets.UTF_8)
            }
        assertEquals("client_credentials", form["grant_type"])
        assertEquals("social.relationship.internal:read", form["scope"])
        assertEquals("svc-content", form["client_id"])
        val jwt = SignedJWT.parse(form.getValue("client_assertion"))
        assertTrue(jwt.verify(RSASSAVerifier(key.toPublicJWK())))
        assertEquals(listOf("$origin/token"), jwt.jwtClaimsSet.audience)
        assertEquals("svc-content", jwt.jwtClaimsSet.subject)
    }

    @Test
    fun failsWholeBatchOnInvalidItems() {
        val client = adapter()
        for (bad in listOf(
            "invalid",
            """{"items":[$follow]}""",
            """{"items":[$follow,$block,$block]}""",
            """{"items":[$follow,$follow]}""",
            """{"items":[$block,$follow]}""",
            valid.replace("true", "\"true\""),
            valid.replace("true", "null"),
            valid.replace("true", "true,\"following\":false"),
            valid.replace("true", "true,\"extra\":false"),
            valid.replace(",\"blocked\":true", ""),
            valid + "{}",
        )) {
            response = bad
            assertTrue(client.lookup(viewer, authors).isEmpty())
        }
    }

    @Test
    fun rejectsInvalidInputBeforeAuthentication() {
        val client = adapter()
        for (ids in listOf(emptyList(), listOf(first, first), List(101) { first }, listOf(UUID.randomUUID()))) {
            assertTrue(client.lookup(viewer, ids).isEmpty())
        }
        assertTrue(forms.isEmpty())
    }

    @Test
    fun invalidTokenNeverReachesSocial() {
        val client = adapter()
        val good = token
        val wrongType = good.replace("Bearer", "Basic")
        val invalid = listOf("{}", good.replace("300", "0"), wrongType, good.replace("test", "a b"))
        for (bad in invalid) {
            token = bad
            assertTrue(client.lookup(viewer, authors).isEmpty())
        }
        assertTrue(requests.isEmpty())
        assertEquals(4, forms.size)
    }

    @Test
    fun concurrentLookupsShareOneToken() {
        val client = adapter()
        Executors.newVirtualThreadPerTaskExecutor().use { pool ->
            val calls = List(4) { pool.submit<Boolean> { client.lookup(viewer, authors).size == 2 } }
            calls.forEach { assertTrue(it.get(5, TimeUnit.SECONDS)) }
        }
        assertEquals(1, forms.size)
        assertEquals(4, requests.size)
    }

    @Test
    fun unauthorizedEvictsWithoutRetry() {
        val client = adapter()
        status = 401
        assertTrue(client.lookup(viewer, authors).isEmpty())
        assertEquals(1, requests.size)
        status = 500
        assertTrue(client.lookup(viewer, authors).isEmpty())
        assertEquals(2, forms.size)
    }

    @Test
    fun bodyReadsShareOneBudget() {
        val client = adapter(500)
        delay = 350
        val elapsed = measureTimeMillis { assertTrue(client.lookup(viewer, authors).isEmpty()) }
        assertTrue(elapsed < 650, "elapsed $elapsed ms")
        assertEquals(1, forms.size)
    }

    private companion object {
        val key = RSAKeyGenerator(2048).keyID("unit").generate()
    }
}
