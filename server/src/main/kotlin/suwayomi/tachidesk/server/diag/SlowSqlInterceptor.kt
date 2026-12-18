/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

package suwayomi.tachidesk.server.diag

import io.github.oshai.kotlinlogging.KotlinLogging
import org.jetbrains.exposed.v1.core.Transaction
import org.jetbrains.exposed.v1.core.statements.GlobalStatementInterceptor
import org.jetbrains.exposed.v1.core.statements.StatementContext
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.core.statements.api.PreparedStatementApi
import org.jetbrains.exposed.v1.core.statements.expandArgs
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Logs every SQL statement slower than -Dsuwayomi.diag.slowSqlMs (default 200) with the H2 page reads it
 * caused, and the EXPLAIN plan of its first slow occurrence per SQL shape (then again at most every 6 h).
 * The plan runs afterwards on its own thread and connection, so the request does not wait for it.
 * Registered through META-INF/services; local diagnostic build only.
 */
class SlowSqlInterceptor : GlobalStatementInterceptor {
    override fun beforeExecution(
        transaction: Transaction,
        context: StatementContext,
    ) {
        if (explaining.get()) return
        started.set(Start(System.nanoTime(), RequestDiag.h2Reads()))
    }

    override fun afterExecution(
        transaction: Transaction,
        contexts: List<StatementContext>,
        executedStatement: PreparedStatementApi,
    ) {
        if (explaining.get()) return
        val start = started.get() ?: return
        started.remove()
        val ms = (System.nanoTime() - start.nanos) / 1_000_000
        if (ms < slowSqlMs) return

        val context = contexts.firstOrNull() ?: return
        val shape = runCatching { context.sql(transaction) }.getOrNull() ?: return
        val sql = runCatching { context.expandArgs(transaction) }.getOrDefault(shape)
        val h2Reads = RequestDiag.h2Reads().let { if (it >= 0 && start.h2Reads >= 0) it - start.h2Reads else -1 }
        logger.info {
            "diag slow-sql ms=$ms h2Reads=+$h2Reads h2Cache=${RequestDiag.h2CacheText()} " +
                "thread=${Thread.currentThread().name} sql=${sql.take(MAX_SQL)}"
        }

        val isSelect = context.statement.type == StatementType.SELECT
        val now = System.currentTimeMillis()
        val last = lastExplained[shape]
        if (isSelect && (last == null || now - last >= EXPLAIN_EVERY_MS) && lastExplained.size < MAX_SHAPES) {
            lastExplained[shape] = now
            explainer.execute { explain(sql, ms) }
        }
    }

    private fun explain(
        sql: String,
        ms: Long,
    ) {
        try {
            val plan = explainPlan(sql)
            logger.info { "diag slow-sql-plan ms=$ms sql=${sql.take(MAX_SQL)}\n${plan?.take(MAX_PLAN)}" }
        } catch (e: Exception) {
            logger.info { "diag slow-sql-plan failed: ${e.message}" }
        }
    }

    private class Start(
        val nanos: Long,
        val h2Reads: Long,
    )

    companion object {
        private val logger = KotlinLogging.logger("Diag")

        @Volatile
        internal var slowSqlMs = System.getProperty("suwayomi.diag.slowSqlMs")?.toLongOrNull() ?: 200
        private const val MAX_SQL = 3000
        private const val MAX_PLAN = 6000
        private const val MAX_SHAPES = 500
        private val EXPLAIN_EVERY_MS = TimeUnit.HOURS.toMillis(6)

        private val started = ThreadLocal<Start>()
        private val explaining = ThreadLocal.withInitial { false }
        private val lastExplained = ConcurrentHashMap<String, Long>()
        private val explainer =
            Executors.newSingleThreadExecutor { Thread(it, "diag-explain").apply { isDaemon = true } }

        /** The database's EXPLAIN output for [sql], run without triggering this interceptor. */
        internal fun explainPlan(sql: String): String? {
            explaining.set(true)
            try {
                return transaction {
                    exec("EXPLAIN $sql", explicitStatementType = StatementType.SELECT) { rs ->
                        buildString { while (rs.next()) appendLine(rs.getString(1)) }
                    }
                }
            } finally {
                explaining.set(false)
            }
        }
    }
}
