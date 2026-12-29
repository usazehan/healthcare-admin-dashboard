package com.healthcare.appointment

import com.healthcare.appointment.http.HealthController
import java.sql.SQLException
import javax.sql.DataSource
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders

class HealthControllerTest {
    @Test
    fun databaseFailureReturnsOnlyDown() {
        val dataSource = Mockito.mock(DataSource::class.java)
        Mockito.`when`(dataSource.connection)
            .thenThrow(SQLException("jdbc:postgresql://synthetic.invalid/test password=private-marker"))

        MockMvcBuilders.standaloneSetup(HealthController(dataSource)).build()
            .perform(get("/health"))
            .andExpect(status().isServiceUnavailable)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(content().string("""{"status":"DOWN"}"""))
        Mockito.verify(dataSource).connection
    }
}
