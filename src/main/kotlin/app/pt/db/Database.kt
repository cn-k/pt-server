package app.pt.db

import app.pt.config.DbConfig
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.flywaydb.core.Flyway
import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL

class Database(config: DbConfig, maxPoolSize: Int = 5) : AutoCloseable {
    val dataSource = HikariDataSource(
        HikariConfig().apply {
            jdbcUrl = config.jdbcUrl
            config.username?.let { username = it }
            config.password?.let { password = it }
            maximumPoolSize = maxPoolSize
            poolName = "pt-db"
        },
    )

    val dsl: DSLContext = DSL.using(dataSource, SQLDialect.POSTGRES)

    /** Bekleyen migrasyonları uygular. cleanFirst sadece testlerde kullanılır: tüm tabloları siler. */
    fun migrate(cleanFirst: Boolean = false) {
        val flyway = Flyway.configure()
            .dataSource(dataSource)
            .cleanDisabled(!cleanFirst)
            .load()
        if (cleanFirst) flyway.clean()
        flyway.migrate()
    }

    override fun close() = dataSource.close()
}
