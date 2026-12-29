package com.healthcare.appointment

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class DisposablePostgresCleanupTest {
    private val id = "a".repeat(64)
    private val run = "test-run"

    @Test
    fun preservesOriginalFailureWhenCleanupFails() {
        val original = AssertionError("application failure")
        val cleanup = IllegalStateException("cleanup failure")
        val failure = assertThrows(AssertionError::class.java) {
            withPostgresContainer(run, { id }, { throw cleanup }) { throw original }
        }
        assertSame(original, failure)
        assertSame(cleanup, failure.suppressed.single())
    }

    @Test
    fun reportsStandaloneCleanupFailure() {
        val cleanup = IllegalStateException("cleanup failure")
        val failure = assertThrows(IllegalStateException::class.java) {
            withPostgresContainer(run, { id }, { throw cleanup }) {}
        }
        assertSame(cleanup, failure)
    }

    @Test
    fun recoversCreatedAndExitedContainersAfterFailedLaunch() {
        for (state in listOf("created", "exited", "running")) {
            var row = "$id $state $run"
            val actions = mutableListOf<List<String>>()
            fun docker(args: List<String>): String {
                if (args.first() == "ps") {
                    check("--all" in args && "--no-trunc" in args && "label=had01.run=$run" in args)
                    return row
                }
                actions.add(args)
                row = ""
                return ""
            }
            val timeout = IllegalStateException("launch timeout")
            val failure = assertThrows(IllegalStateException::class.java) {
                withPostgresContainer(run, { throw timeout }, ::docker) { error("Unexpected test startup") }
            }
            assertSame(timeout, failure)
            assertEquals(0, failure.suppressed.size)
            val expected = if (state == "running") listOf("stop", "-t", "5", id) else listOf("rm", id)
            assertEquals(expected, actions.single())
        }
    }

    @Test
    fun rejectsUnverifiedCleanupTargets() {
        val otherId = "b".repeat(64)
        for (row in listOf("$otherId exited $run", "$id running other", "$id created $run\n$otherId created $run")) {
            val commands = mutableListOf<String>()
            assertThrows(IllegalStateException::class.java) {
                withPostgresContainer(run, { id }, { commands.add(it.first()); row }) {}
            }
            assertEquals(listOf("ps"), commands)
        }
    }
}
