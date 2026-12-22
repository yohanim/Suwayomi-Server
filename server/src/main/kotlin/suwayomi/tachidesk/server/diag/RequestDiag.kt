/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

package suwayomi.tachidesk.server.diag

import graphql.ExecutionResult
import graphql.execution.instrumentation.InstrumentationContext
import graphql.execution.instrumentation.InstrumentationState
import graphql.execution.instrumentation.SimpleInstrumentationContext
import graphql.execution.instrumentation.SimplePerformantInstrumentation
import graphql.execution.instrumentation.parameters.InstrumentationExecutionParameters
import io.github.oshai.kotlinlogging.KotlinLogging
import io.javalin.http.Context
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.server.database.DBManager
import java.io.File
import java.lang.management.ManagementFactory
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Diagnostic logging for slow requests (local build only, not for upstream).
 *
 * Each GraphQL request that is slow, or that wakes the server after a long idle stretch, gets one
 * `diag slow-request` line with what the process did meanwhile: page faults (major faults = pages read
 * back from swap or disk), real disk reads vs. reads served by the OS cache, H2 page reads (H2 cache
 * misses), GC, CPU, swap use before and after, and the connection pool. A watchdog logs `diag jvm-stall`
 * when the whole JVM stops running (swap-in, GC pause, CPU starvation).
 *
 * Thresholds: -Dsuwayomi.diag.slowMs (default 1000), -Dsuwayomi.diag.idleWakeMs (default 600000),
 * -Dsuwayomi.diag.stallMs (default 1000).
 */
object RequestDiag {
    private val logger = KotlinLogging.logger("Diag")

    @Volatile
    internal var slowMs = System.getProperty("suwayomi.diag.slowMs")?.toLongOrNull() ?: 1000
    private val idleWakeMs = System.getProperty("suwayomi.diag.idleWakeMs")?.toLongOrNull() ?: 600_000
    private val stallMs = System.getProperty("suwayomi.diag.stallMs")?.toLongOrNull() ?: 1000

    private const val OP_ATTRIBUTE = "diag.op"
    private const val EXEC_START_ATTRIBUTE = "diag.execStart"

    private val inflight = AtomicInteger()

    @Volatile
    private var lastActivityNanos = System.nanoTime()

    @Volatile
    private var h2Store: org.h2.mvstore.MVStore? = null

    class Token internal constructor(
        val start: Snapshot,
        val inflightAtStart: Int,
        val idleBeforeMs: Long,
    )

    class Snapshot(
        val nanos: Long,
        val gcCount: Long,
        val gcMs: Long,
        val cpuNanos: Long,
        val minorFaults: Long,
        val majorFaults: Long,
        val readChars: Long,
        val diskReadBytes: Long,
        val swapKb: Long,
        val rssKb: Long,
        val systemSwapIns: Long,
        val h2Reads: Long,
        val h2ReadBytes: Long,
        val poolWaiting: Int,
    )

    fun start() {
        thread(name = "diag-h2-store", isDaemon = true) {
            h2Store = lookupH2Store()
            logger.info { "diag ready slowMs=$slowMs idleWakeMs=$idleWakeMs stallMs=$stallMs h2Cache=${h2CacheText()}" }
        }
        thread(name = "diag-stall-watchdog", isDaemon = true) { watchStalls() }
    }

    fun begin(): Token {
        val now = System.nanoTime()
        val inflightAtStart = inflight.getAndIncrement()
        val idleBeforeMs = if (inflightAtStart == 0) (now - lastActivityNanos) / 1_000_000 else 0
        return Token(snapshot(), inflightAtStart, idleBeforeMs)
    }

    fun end(
        token: Token,
        ctx: Context,
    ) {
        val inflightAtEnd = inflight.decrementAndGet()
        lastActivityNanos = System.nanoTime()
        val end = snapshot()
        val ms = (end.nanos - token.start.nanos) / 1_000_000
        if (ms < slowMs && token.idleBeforeMs < idleWakeMs) return

        val execStart = ctx.attribute<Long>(EXEC_START_ATTRIBUTE)
        val waitBeforeExecMs = execStart?.let { (it - token.start.nanos) / 1_000_000 }
        val op = ctx.attribute<String>(OP_ATTRIBUTE) ?: "?"
        val s = token.start
        val gcMs = end.gcMs - s.gcMs
        val cpuMs = (end.cpuNanos - s.cpuNanos) / 1_000_000
        val majorFaults = end.majorFaults - s.majorFaults
        val diskReadKb = (end.diskReadBytes - s.diskReadBytes) / 1024
        val h2Reads = end.h2Reads - s.h2Reads
        val runtime = Runtime.getRuntime()
        val heapUsedMb = (runtime.totalMemory() - runtime.freeMemory()) / MB
        val heapCommittedMb = runtime.totalMemory() / MB

        val hints =
            buildList {
                if (majorFaults >= 200) add("page-faults")
                if (s.swapKb >= 0 && end.swapKb >= 0 && s.swapKb - end.swapKb >= 4096) add("swap-in")
                if (h2Reads >= 2000) add(if (diskReadKb >= 2048) "h2-miss-disk" else "h2-miss-oscache")
                if (gcMs >= 100 && gcMs * 3 >= ms) add("gc")
                if (cpuMs >= 200 && cpuMs * 2 >= ms * Runtime.getRuntime().availableProcessors()) add("cpu-bound")
                if (s.poolWaiting > 0 || end.poolWaiting > 0) add("pool-wait")
                if (token.inflightAtStart > 0) add("concurrent")
                if (waitBeforeExecMs != null && waitBeforeExecMs * 2 >= ms) add("queued-before-exec")
            }.ifEmpty { listOf("none") }

        logger.info {
            "diag slow-request op=$op ms=$ms waitBeforeExecMs=${waitBeforeExecMs ?: "?"} " +
                "inflightStart=${token.inflightAtStart} inflightEnd=$inflightAtEnd idleBeforeS=${token.idleBeforeMs / 1000} " +
                "majflt=+$majorFaults minflt=+${end.minorFaults - s.minorFaults} " +
                "diskReadKB=+$diskReadKb readCharsKB=+${(end.readChars - s.readChars) / 1024} " +
                "h2Reads=+$h2Reads h2ReadKB=+${(end.h2ReadBytes - s.h2ReadBytes) / 1024} h2Cache=${h2CacheText()} " +
                "gc=+${end.gcCount - s.gcCount}/${gcMs}ms cpuMs=$cpuMs " +
                "swapKB=${s.swapKb}->${end.swapKb} sysSwapIns=+${end.systemSwapIns - s.systemSwapIns} " +
                "rssMB=${s.rssKb / 1024}->${end.rssKb / 1024} heapMB=$heapUsedMb/$heapCommittedMb " +
                "poolWaiting=${s.poolWaiting}->${end.poolWaiting} hints=${hints.joinToString(",")}"
        }
    }

    val instrumentation =
        object : SimplePerformantInstrumentation() {
            override fun beginExecution(
                parameters: InstrumentationExecutionParameters,
                state: InstrumentationState?,
            ): InstrumentationContext<ExecutionResult>? {
                val ctx = parameters.graphQLContext?.get<Any>(Context::class) as? Context
                if (ctx != null) {
                    ctx.attribute(OP_ATTRIBUTE, parameters.operation ?: operationName(parameters.query))
                    ctx.attribute(EXEC_START_ATTRIBUTE, System.nanoTime())
                }
                return SimpleInstrumentationContext.noOp()
            }
        }

    private val operationRegex = Regex("""\b(query|mutation|subscription)\s+(\w+)""")

    private fun operationName(query: String?): String = query?.let { operationRegex.find(it)?.groupValues?.get(2) } ?: "anonymous"

    fun h2Reads(): Long = h2Store?.fileStore?.readCount ?: -1

    fun h2CacheText(): String = h2Store?.let { "${it.cacheSizeUsed}/${it.cacheSize}MB" } ?: "?"

    fun snapshot(): Snapshot {
        var gcCount = 0L
        var gcMs = 0L
        for (gc in ManagementFactory.getGarbageCollectorMXBeans()) {
            gcCount += gc.collectionCount.coerceAtLeast(0)
            gcMs += gc.collectionTime.coerceAtLeast(0)
        }
        val os = ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean
        val stat = procStat()
        val io = procKeyValues("/proc/self/io", ':')
        val status = procKeyValues("/proc/self/status", ':')
        val vmstat = procKeyValues("/proc/vmstat", ' ')
        val fileStore = h2Store?.fileStore
        return Snapshot(
            nanos = System.nanoTime(),
            gcCount = gcCount,
            gcMs = gcMs,
            cpuNanos = os?.processCpuTime ?: -1,
            minorFaults = stat?.getOrNull(7) ?: -1,
            majorFaults = stat?.getOrNull(9) ?: -1,
            readChars = io["rchar"] ?: -1,
            diskReadBytes = io["read_bytes"] ?: -1,
            swapKb = status["VmSwap"] ?: -1,
            rssKb = status["VmRSS"] ?: -1,
            systemSwapIns = vmstat["pswpin"] ?: -1,
            h2Reads = fileStore?.readCount ?: -1,
            h2ReadBytes = fileStore?.readBytes ?: -1,
            poolWaiting = runCatching { DBManager.poolWaiting() }.getOrNull() ?: -1,
        )
    }

    /** Fields of /proc/self/stat after the command name; index 7 = minflt, 9 = majflt. */
    private fun procStat(): List<Long>? =
        runCatching {
            val text = File("/proc/self/stat").readText()
            text
                .substring(text.lastIndexOf(')') + 2)
                .split(' ')
                .map { it.toLongOrNull() ?: 0 }
        }.getOrNull()

    private fun procKeyValues(
        path: String,
        separator: Char,
    ): Map<String, Long> =
        runCatching {
            File(path)
                .readLines()
                .mapNotNull { line ->
                    val i = line.indexOf(separator)
                    if (i <= 0) return@mapNotNull null
                    val value =
                        line
                            .substring(i + 1)
                            .trim()
                            .substringBefore(' ')
                            .toLongOrNull() ?: return@mapNotNull null
                    line.substring(0, i).trim() to value
                }.toMap()
        }.getOrDefault(emptyMap())

    private fun lookupH2Store(): org.h2.mvstore.MVStore? =
        runCatching {
            transaction { mvStoreOf(connection.connection as java.sql.Connection) }
        }.onFailure { logger.info { "diag: no H2 store (${it.message})" } }.getOrNull()

    /** The H2 MVStore behind an embedded H2 connection; its file store counts the pages read from the file. */
    internal fun mvStoreOf(connection: java.sql.Connection): org.h2.mvstore.MVStore {
        val jdbc = connection.unwrap(org.h2.jdbc.JdbcConnection::class.java)
        return (jdbc.session as org.h2.engine.SessionLocal).database.store.mvStore
    }

    private fun watchStalls() {
        val tickMs = 250L
        var before = snapshot()
        while (true) {
            Thread.sleep(tickMs)
            val after = snapshot()
            val gapMs = (after.nanos - before.nanos) / 1_000_000
            if (gapMs - tickMs >= stallMs) {
                logger.info {
                    "diag jvm-stall gapMs=$gapMs majflt=+${after.majorFaults - before.majorFaults} " +
                        "gc=+${after.gcCount - before.gcCount}/${after.gcMs - before.gcMs}ms " +
                        "cpuMs=${(after.cpuNanos - before.cpuNanos) / 1_000_000} " +
                        "swapKB=${before.swapKb}->${after.swapKb} sysSwapIns=+${after.systemSwapIns - before.systemSwapIns} " +
                        "inflight=${inflight.get()}"
                }
            }
            before = after
        }
    }

    private const val MB = 1024 * 1024
}
