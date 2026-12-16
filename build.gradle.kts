plugins {
    kotlin("jvm") version "2.4.21"
    application
    id("org.jooq.jooq-codegen-gradle") version "3.21.10"
}

group = "app.pt"
version = "0.1.0"

repositories {
    mavenCentral()
}

val jooqVersion = "3.21.10"

dependencies {
    implementation("io.javalin:javalin:7.3.0")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.23.1")
    implementation("com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.23.1")
    implementation("ch.qos.logback:logback-classic:1.6.8")

    implementation("io.insert-koin:koin-core:4.2.2")

    implementation("org.jooq:jooq:$jooqVersion")
    implementation("com.zaxxer:HikariCP:7.1.0")
    implementation("org.postgresql:postgresql:42.7.15")
    implementation("org.flywaydb:flyway-core:13.14.0")
    implementation("org.flywaydb:flyway-database-postgresql:13.14.0")

    implementation("com.google.firebase:firebase-admin:9.12.0")
    implementation("io.github.cdimascio:dotenv-kotlin:6.5.1")

    jooqCodegen("org.jooq:jooq-meta-extensions:$jooqVersion")

    testImplementation(kotlin("test"))
    testImplementation(platform("org.junit:junit-bom:6.1.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    // TEST_DATABASE_URL verilmezse testler kendi geçici PostgreSQL 17'sini açar (Docker gerekir).
    testImplementation("org.testcontainers:testcontainers-postgresql:2.0.5")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    jvmToolchain(21)
}

application {
    mainClass.set("app.pt.MainKt")
}

// jOOQ sınıfları veritabanına bağlanmadan, doğrudan Flyway migrasyon dosyalarından üretilir.
jooq {
    configuration {
        generator {
            database {
                name = "org.jooq.meta.extensions.ddl.DDLDatabase"
                properties {
                    property {
                        key = "scripts"
                        value = "src/main/resources/db/migration/*.sql"
                    }
                    property {
                        key = "sort"
                        value = "flyway"
                    }
                    property {
                        key = "defaultNameCase"
                        value = "lower"
                    }
                }
            }
            target {
                packageName = "app.pt.db.generated"
                directory = "build/generated-sources/jooq"
            }
        }
    }
}

sourceSets {
    main {
        java.srcDir("build/generated-sources/jooq")
    }
}

tasks.named("compileKotlin") {
    dependsOn(tasks.named("jooqCodegen"))
}
tasks.named("compileJava") {
    dependsOn(tasks.named("jooqCodegen"))
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
