package com.tradeos.ai.testutil

import com.tradeos.ai.data.db.SqlCursorRow
import com.tradeos.ai.data.db.SqlDriver
import com.tradeos.ai.data.db.TradeOsSchemaSql
import java.sql.Connection
import java.sql.DriverManager

/**
 * Pure-JVM SQLite-JDBC driver executing the exact canonical `TradeOsSchemaSql` DDL & SQL queries
 * with foreign keys and CHECK constraints enforced during automated JUnit tests.
 */
class JvmSqliteTestDriver(jdbcUrl: String = "jdbc:sqlite::memory:") : SqlDriver, AutoCloseable {

    private val conn: Connection = DriverManager.getConnection(jdbcUrl).apply {
        createStatement().use { st ->
            st.execute("PRAGMA foreign_keys = ON;")
            for (ddl in TradeOsSchemaSql.STATEMENTS) {
                st.execute(ddl)
            }
        }
    }

    @Synchronized
    override fun execute(sql: String, bindArgs: Array<Any?>) {
        conn.prepareStatement(sql).use { ps ->
            bindArgs.forEachIndexed { idx, v ->
                ps.setObject(idx + 1, v)
            }
            ps.executeUpdate()
        }
    }

    @Synchronized
    override fun <T> query(sql: String, bindArgs: Array<String>, mapper: (SqlCursorRow) -> T): List<T> {
        val out = mutableListOf<T>()
        conn.prepareStatement(sql).use { ps ->
            bindArgs.forEachIndexed { idx, v ->
                ps.setString(idx + 1, v)
            }
            ps.executeQuery().use { rs ->
                val adapter = object : SqlCursorRow {
                    override fun getString(col: String): String? = rs.getString(col)
                    override fun getLong(col: String): Long = rs.getLong(col)
                    override fun getLongOrNull(col: String): Long? {
                        val v = rs.getLong(col)
                        return if (rs.wasNull()) null else v
                    }
                    override fun getInt(col: String): Int = rs.getInt(col)
                    override fun getIntOrNull(col: String): Int? {
                        val v = rs.getInt(col)
                        return if (rs.wasNull()) null else v
                    }
                    override fun getDouble(col: String): Double = rs.getDouble(col)
                    override fun getDoubleOrNull(col: String): Double? {
                        val v = rs.getDouble(col)
                        return if (rs.wasNull()) null else v
                    }
                }
                while (rs.next()) {
                    out.add(mapper(adapter))
                }
            }
        }
        return out
    }

    @Synchronized
    override fun <T> inTransaction(block: () -> T): T {
        val prevAuto = conn.autoCommit
        conn.autoCommit = false
        return try {
            val r = block()
            conn.commit()
            r
        } catch (t: Throwable) {
            conn.rollback()
            throw t
        } finally {
            conn.autoCommit = prevAuto
        }
    }

    override fun close() {
        conn.close()
    }
}
