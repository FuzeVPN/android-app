package com.fuzevpn.android

import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test

class SessionLifecycleConcurrencyTest {
    @Test fun authenticationPreparationDoesNotDeadlockSystemStartTicketRead() {
        assertPreparationAllowsCallback(activate = true) { gate, ticket -> assertEquals(ticket, gate.ticket()) }
    }

    @Test fun deviceMutationPreparationDoesNotDeadlockRecoveryAdmissionRead() {
        assertPreparationAllowsCallback(activate = false) { gate, ticket -> assertTrue(gate.isCurrent(ticket)) }
    }

    @Test fun logoutDuringPreparationRejectsTheWriteAndDoesNotReactivateTheSession() {
        val gate = SessionLifecycle()
        val ticket = gate.ticket()
        val preparing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val wrote = AtomicBoolean(false)
        val executor = Executors.newSingleThreadExecutor { Thread(it).apply { isDaemon = true } }
        try {
            val write = executor.submit {
                gate.activate(ticket, prepare = { preparing.countDown(); await(release) }) { wrote.set(true) }
            }
            await(preparing)
            gate.beginEnd()
            release.countDown()
            val error = assertThrows(ExecutionException::class.java) { write.get(2, TimeUnit.SECONDS) }
            assertEquals("session_operation_cancelled", (error.cause as VpnNativeException).code)
            assertFalse(wrote.get())
            assertFalse(gate.isCurrent(ticket))
            assertTrue(gate.termination!!.inProgress)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun staleMutationDoesNotCancelNewSessionWorkDuringPreparation() {
        val gate = SessionLifecycle()
        val old = gate.ticket()
        gate.beginEnd()
        gate.finish(SessionTermination(tunnelStopped = true, sessionCleared = true))
        gate.activate(gate.ticket()) { }
        var prepared = false
        assertThrows(VpnNativeException::class.java) {
            gate.mutate(old, prepare = { prepared = true }) { fail("stale write") }
        }
        assertFalse(prepared)
    }

    // Android's main thread reads a ticket at every command and receives the sign-out itself.
    @Test fun aSlowStorageWriteDelaysNeitherATicketNorAnEnd() {
        for (write in listOf<(SessionLifecycle, Long, () -> Unit) -> Unit>(
            { gate, ticket, store -> gate.mutate(ticket) { store() } },
            { gate, ticket, store -> gate.current(ticket) { store() } },
        )) {
            val gate = SessionLifecycle()
            val ticket = gate.ticket()
            val writing = CountDownLatch(1)
            val release = CountDownLatch(1)
            val steps = java.util.Collections.synchronizedList(mutableListOf<String>())
            val executor = Executors.newFixedThreadPool(3) { Thread(it).apply { isDaemon = true } }
            try {
                val stored = executor.submit { write(gate, ticket) { writing.countDown(); await(release); steps += "written" } }
                await(writing)
                executor.submit {
                    assertEquals(ticket, gate.ticket())
                    assertTrue(gate.isCurrent(ticket))
                    gate.check(ticket)
                    gate.publish(ticket) { steps += "published" }
                    gate.beginEnd()
                    assertTrue(gate.termination!!.inProgress)
                }.get(1, TimeUnit.SECONDS)
                assertThrows(VpnNativeException::class.java) { gate.publish(ticket) { fail("published after the end") } }
                gate.publishIfCurrent(ticket) { fail("published after the end") }
                val purge = executor.submit { gate.purge { steps += "purged" } }
                assertThrows(java.util.concurrent.TimeoutException::class.java) { purge.get(200, TimeUnit.MILLISECONDS) }
                release.countDown()
                stored.get(2, TimeUnit.SECONDS)
                purge.get(2, TimeUnit.SECONDS)
                // What was admitted before the end is stored before its purge, which therefore erases it.
                assertEquals(listOf("published", "written", "purged"), steps.toList())
                assertThrows(VpnNativeException::class.java) { gate.mutate(ticket) { fail("written after the end") } }
            } finally {
                release.countDown()
                executor.shutdownNow()
            }
        }
    }

    @Test fun aSessionStoredWhileItEndsIsNotOpenedAgain() {
        val gate = SessionLifecycle()
        gate.beginEnd()
        gate.finish(SessionTermination(tunnelStopped = true, sessionCleared = true))
        val ticket = gate.ticket()
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor { Thread(it).apply { isDaemon = true } }
        try {
            val signIn = executor.submit { gate.activate(ticket) { writing.countDown(); await(release) } }
            await(writing)
            gate.beginEnd()
            release.countDown()
            val error = assertThrows(ExecutionException::class.java) { signIn.get(2, TimeUnit.SECONDS) }
            assertEquals("session_operation_cancelled", (error.cause as VpnNativeException).code)
            assertFalse(gate.isCurrent(gate.ticket()))
            assertTrue(gate.termination!!.inProgress)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    private fun assertPreparationAllowsCallback(
        activate: Boolean,
        readSession: (SessionLifecycle, Long) -> Unit,
    ) {
        val gate = SessionLifecycle()
        val ticket = gate.ticket()
        val bridgeLock = Any()
        val preparing = CountDownLatch(1)
        val callbackLocked = CountDownLatch(1)
        val wrote = AtomicBoolean(false)
        val executor = Executors.newFixedThreadPool(2) { Thread(it).apply { isDaemon = true } }
        try {
            val write = executor.submit {
                val prepare = {
                    preparing.countDown()
                    await(callbackLocked)
                    synchronized(bridgeLock) { Unit }
                }
                if (activate) gate.activate(ticket, prepare) { wrote.set(true) }
                else gate.mutate(ticket, prepare) { wrote.set(true) }
            }
            val callback = executor.submit {
                await(preparing)
                synchronized(bridgeLock) {
                    callbackLocked.countDown()
                    readSession(gate, ticket)
                }
            }
            callback.get(2, TimeUnit.SECONDS)
            write.get(2, TimeUnit.SECONDS)
            assertTrue(wrote.get())
            assertTrue(gate.isCurrent(ticket))
        } finally {
            callbackLocked.countDown()
            executor.shutdownNow()
        }
    }

    private fun await(latch: CountDownLatch) {
        assertTrue("concurrency barrier timed out", latch.await(2, TimeUnit.SECONDS))
    }
}
