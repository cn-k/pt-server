package app.pt

import app.pt.config.DatabaseUrl
import kotlin.test.Test
import kotlin.test.assertEquals

class DatabaseUrlTest {
    @Test
    fun `railway adresini JDBC'ye cevirir`() {
        val cfg = DatabaseUrl.parse("postgresql://postgres:s%40fre@roundhouse.proxy.rlwy.net:41234/railway")
        assertEquals("jdbc:postgresql://roundhouse.proxy.rlwy.net:41234/railway", cfg.jdbcUrl)
        assertEquals("postgres", cfg.username)
        assertEquals("s@fre", cfg.password)
    }

    @Test
    fun `port yoksa 5432 kullanir ve sorgu parametrelerini korur`() {
        val cfg = DatabaseUrl.parse("postgres://u:p@localhost/db?sslmode=require")
        assertEquals("jdbc:postgresql://localhost:5432/db?sslmode=require", cfg.jdbcUrl)
    }

    @Test
    fun `jdbc adresini ayri kullanici adi ve sifreyle kabul eder`() {
        val cfg = DatabaseUrl.parse("jdbc:postgresql://localhost:5432/db", "user", "pass")
        assertEquals("jdbc:postgresql://localhost:5432/db", cfg.jdbcUrl)
        assertEquals("user", cfg.username)
        assertEquals("pass", cfg.password)
    }
}
