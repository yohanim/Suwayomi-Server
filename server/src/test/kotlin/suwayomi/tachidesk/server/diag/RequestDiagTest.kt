/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

package suwayomi.tachidesk.server.diag

import graphql.GraphQL
import graphql.schema.idl.RuntimeWiring
import graphql.schema.idl.SchemaGenerator
import graphql.schema.idl.SchemaParser
import io.javalin.http.Context
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.jetbrains.exposed.v1.core.statements.GlobalStatementInterceptor
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import suwayomi.tachidesk.manga.model.table.MangaTable
import suwayomi.tachidesk.test.ApplicationTest
import java.sql.DriverManager
import java.util.ServiceLoader
import kotlin.io.path.absolutePathString
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RequestDiagTest : ApplicationTest() {
    @Test
    fun `the slow SQL interceptor is registered with Exposed`() {
        val interceptors = ServiceLoader.load(GlobalStatementInterceptor::class.java).toList()

        assertTrue(interceptors.any { it is SlowSqlInterceptor }, "found $interceptors")
    }

    @Test
    fun `the instrumentation stores the operation name on the request`() {
        val schema =
            SchemaGenerator().makeExecutableSchema(
                SchemaParser().parse("type Query { ping: String }"),
                RuntimeWiring.newRuntimeWiring().build(),
            )
        val graphQL = GraphQL.newGraphQL(schema).instrumentation(RequestDiag.instrumentation).build()
        val ctx = mockk<Context>(relaxed = true)

        graphQL.execute { it.query("query LibraryPing { ping }").graphQLContext(mapOf(Context::class to ctx)) }

        verify { ctx.attribute("diag.op", "LibraryPing") }
    }

    @Test
    fun `a slow request is measured and leaves the in-flight count balanced`() {
        val ctx = mockk<Context>(relaxed = true)
        every { ctx.attribute<String>("diag.op") } returns "GetCategoryMangas"
        every { ctx.attribute<Long>("diag.execStart") } returns null
        val previous = RequestDiag.slowMs
        RequestDiag.slowMs = 0
        try {
            val token = RequestDiag.begin()
            transaction { MangaTable.selectAll().count() }
            RequestDiag.end(token, ctx)

            assertEquals(0, RequestDiag.begin().also { RequestDiag.end(it, ctx) }.inflightAtStart)
        } finally {
            RequestDiag.slowMs = previous
        }
    }

    @Test
    fun `the snapshot reads the JVM counters`() {
        val snapshot = RequestDiag.snapshot()

        assertTrue(snapshot.gcCount >= 0)
        assertTrue(snapshot.cpuNanos > 0)
    }

    @Test
    fun `the H2 store of a file database exposes page reads and the cache size`() {
        // the shared test database lives in memory without a file store, so use a file one like the server
        val dir = createTempDirectory("diag-h2")
        DriverManager.getConnection("jdbc:h2:${dir.absolutePathString()}/database;CACHE_SIZE=65536").use { conn ->
            conn.createStatement().use { it.execute("CREATE TABLE T(ID INT PRIMARY KEY); INSERT INTO T VALUES (1)") }

            val store = RequestDiag.mvStoreOf(conn)

            assertEquals(64, store.cacheSize)
            assertTrue(store.fileStore.readCount >= 0)
        }
    }

    @Test
    fun `explain returns the H2 plan of an expanded select`() {
        val plan = SlowSqlInterceptor.explainPlan("SELECT * FROM MANGA WHERE ID = 1")

        assertTrue(plan != null && plan.contains("MANGA", ignoreCase = true), "plan: $plan")
    }

    @Test
    fun `a slow select is logged without breaking the transaction`() {
        val previous = SlowSqlInterceptor.slowSqlMs
        SlowSqlInterceptor.slowSqlMs = 0
        try {
            val count = transaction { MangaTable.selectAll().count() }

            assertTrue(count >= 0)
        } finally {
            SlowSqlInterceptor.slowSqlMs = previous
        }
    }
}
