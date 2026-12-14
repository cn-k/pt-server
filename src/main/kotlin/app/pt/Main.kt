package app.pt

import app.pt.config.AppConfig
import app.pt.db.Database
import org.koin.core.context.startKoin
import org.slf4j.LoggerFactory

fun main() {
    val log = LoggerFactory.getLogger("app.pt.Main")
    val config = AppConfig.fromEnv()
    val database = Database(config.db)
    database.migrate()

    val koin = startKoin { modules(appModule(config, database)) }.koin
    val app = koin.get<ApiServer>().create()
    val jobs = koin.get<Jobs>()

    Runtime.getRuntime().addShutdownHook(
        Thread {
            jobs.close()
            app.stop()
            database.close()
        },
    )

    app.start(config.port)
    jobs.start()
    log.info("pt-server {} portunda çalışıyor (ortam: {}, kimlik: {})", config.port, config.environment, config.authMode)
}
