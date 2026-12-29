package com.healthcare.appointment.http

import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import java.sql.SQLException
import javax.sql.DataSource

@RestController
class HealthController(private val dataSource: DataSource) {
    data class Health(val status: String)

    @GetMapping("/health")
    fun health(): ResponseEntity<Health> {
        val ready = try {
            dataSource.connection.use { it.isValid(2) }
        } catch (_: SQLException) {
            false
        }
        return if (ready) {
            ResponseEntity.ok(Health("UP"))
        } else {
            ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Health("DOWN"))
        }
    }
}
