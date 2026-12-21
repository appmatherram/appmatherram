package com.example.security

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

const val FIRESTORE_FREE_DAILY_READ_LIMIT = 50_000L
const val FIRESTORE_FREE_DAILY_WRITE_LIMIT = 20_000L
const val FIRESTORE_FREE_DAILY_DELETE_LIMIT = 20_000L

const val FIRESTORE_SAFE_DAILY_READ_BUDGET = 35_000L
const val FIRESTORE_SAFE_DAILY_WRITE_BUDGET = 14_000L
const val FIRESTORE_SAFE_DAILY_DELETE_BUDGET = 14_000L

data class OperationTelemetryStats(
    val operation: String,
    val calls: Long = 0L,
    val readsEstimated: Long = 0L,
    val docsReceived: Long = 0L,
    val writesEstimated: Long = 0L,
    val deletesEstimated: Long = 0L,
)

data class FirestoreUsageSnapshot(
    val sessionStartedAtMs: Long = System.currentTimeMillis(),
    val readsRequested: Long = 0L,
    val docsReceived: Long = 0L,
    val writesRequested: Long = 0L,
    val deletesRequested: Long = 0L,
    val batchCommits: Long = 0L,
    val manifestChecks: Long = 0L,
    val chunksDownloaded: Long = 0L,
    val fullCatalogBootstraps: Long = 0L,
    val localSqliteSearches: Long = 0L,
    val localBarcodeScans: Long = 0L,
    val activeListenerCount: Int = 0,
    val activeListeners: List<String> = emptyList(),
    val retryCount: Long = 0L,
    val quotaErrorCount: Long = 0L,
    val operationBreakdown: List<OperationTelemetryStats> = emptyList(),
)

/**
 * Telemetría local de consumo Firestore (100% en memoria, cero escrituras en Firestore).
 * Permite medir lecturas estimadas, documentos recibidos, escrituras, eliminaciones,
 * listeners activos, escaneos locales y búsquedas en SQLite para diagnósticos del Admin
 * y pruebas de carga sintéticas.
 */
object FirestoreDiagnostics {

    private var sessionStartedAtMs: Long = System.currentTimeMillis()
    private val readsRequested = AtomicLong(0L)
    private val docsReceived = AtomicLong(0L)
    private val writesRequested = AtomicLong(0L)
    private val deletesRequested = AtomicLong(0L)
    private val batchCommits = AtomicLong(0L)
    private val manifestChecks = AtomicLong(0L)
    private val chunksDownloaded = AtomicLong(0L)
    private val fullCatalogBootstraps = AtomicLong(0L)
    private val localSqliteSearches = AtomicLong(0L)
    private val localBarcodeScans = AtomicLong(0L)
    private val retryCount = AtomicLong(0L)
    private val quotaErrorCount = AtomicLong(0L)

    private val listenerCounter = AtomicInteger(0)
    private val activeListenerMap = ConcurrentHashMap<String, Int>()
    private val opStats = ConcurrentHashMap<String, MutableOpStats>()

    private data class MutableOpStats(
        val calls: AtomicLong = AtomicLong(0L),
        val reads: AtomicLong = AtomicLong(0L),
        val docs: AtomicLong = AtomicLong(0L),
        val writes: AtomicLong = AtomicLong(0L),
        val deletes: AtomicLong = AtomicLong(0L),
    )

    private val _snapshot = MutableStateFlow(FirestoreUsageSnapshot())
    val snapshot: StateFlow<FirestoreUsageSnapshot> = _snapshot.asStateFlow()

    fun reset() {
        sessionStartedAtMs = System.currentTimeMillis()
        readsRequested.set(0L)
        docsReceived.set(0L)
        writesRequested.set(0L)
        deletesRequested.set(0L)
        batchCommits.set(0L)
        manifestChecks.set(0L)
        chunksDownloaded.set(0L)
        fullCatalogBootstraps.set(0L)
        localSqliteSearches.set(0L)
        localBarcodeScans.set(0L)
        retryCount.set(0L)
        quotaErrorCount.set(0L)
        activeListenerMap.clear()
        listenerCounter.set(0)
        opStats.clear()
        publish()
    }

    fun recordQueryRead(operation: String, docsCount: Int) {
        val billed = docsCount.coerceAtLeast(1).toLong()
        readsRequested.addAndGet(billed)
        docsReceived.addAndGet(docsCount.coerceAtLeast(0).toLong())
        val stats = opStats.getOrPut(operation) { MutableOpStats() }
        stats.calls.incrementAndGet()
        stats.reads.addAndGet(billed)
        stats.docs.addAndGet(docsCount.coerceAtLeast(0).toLong())
        publish()
    }

    fun recordSingleGet(operation: String, exists: Boolean) {
        readsRequested.incrementAndGet()
        if (exists) docsReceived.incrementAndGet()
        val stats = opStats.getOrPut(operation) { MutableOpStats() }
        stats.calls.incrementAndGet()
        stats.reads.incrementAndGet()
        if (exists) stats.docs.incrementAndGet()
        publish()
    }

    fun recordWrite(operation: String, count: Int = 1) {
        val c = count.coerceAtLeast(0).toLong()
        writesRequested.addAndGet(c)
        val stats = opStats.getOrPut(operation) { MutableOpStats() }
        stats.calls.incrementAndGet()
        stats.writes.addAndGet(c)
        publish()
    }

    fun recordDelete(operation: String, count: Int = 1) {
        val c = count.coerceAtLeast(0).toLong()
        deletesRequested.addAndGet(c)
        val stats = opStats.getOrPut(operation) { MutableOpStats() }
        stats.calls.incrementAndGet()
        stats.deletes.addAndGet(c)
        publish()
    }

    fun recordBatchCommit(operation: String, writeOps: Int, deleteOps: Int = 0) {
        batchCommits.incrementAndGet()
        writesRequested.addAndGet(writeOps.coerceAtLeast(0).toLong())
        deletesRequested.addAndGet(deleteOps.coerceAtLeast(0).toLong())
        val stats = opStats.getOrPut(operation) { MutableOpStats() }
        stats.calls.incrementAndGet()
        stats.writes.addAndGet(writeOps.coerceAtLeast(0).toLong())
        stats.deletes.addAndGet(deleteOps.coerceAtLeast(0).toLong())
        publish()
    }

    fun recordManifestCheck() {
        manifestChecks.incrementAndGet()
        publish()
    }

    fun recordChunksDownloaded(count: Int) {
        chunksDownloaded.addAndGet(count.coerceAtLeast(0).toLong())
        publish()
    }

    fun recordFullCatalogBootstrap() {
        fullCatalogBootstraps.incrementAndGet()
        publish()
    }

    fun recordLocalSqliteSearch() {
        localSqliteSearches.incrementAndGet()
        publish()
    }

    fun recordLocalBarcodeScan() {
        localBarcodeScans.incrementAndGet()
        publish()
    }

    fun recordRetry(operation: String) {
        retryCount.incrementAndGet()
        opStats.getOrPut("retry:$operation") { MutableOpStats() }.calls.incrementAndGet()
        publish()
    }

    fun recordQuotaError() {
        quotaErrorCount.incrementAndGet()
        publish()
    }

    fun registerListener(name: String): String {
        val token = "$name#${listenerCounter.incrementAndGet()}"
        activeListenerMap[token] = 1
        publish()
        return token
    }

    fun unregisterListener(token: String) {
        if (token.isNotBlank()) {
            activeListenerMap.remove(token)
            publish()
        }
    }

    fun recordListenerEmission(name: String, docsCount: Int) {
        val billed = docsCount.coerceAtLeast(0).toLong()
        if (billed > 0L) {
            readsRequested.addAndGet(billed)
            docsReceived.addAndGet(billed)
        }
        val stats = opStats.getOrPut("listener:$name") { MutableOpStats() }
        stats.calls.incrementAndGet()
        stats.reads.addAndGet(billed)
        stats.docs.addAndGet(billed)
        publish()
    }

    fun currentSnapshot(): FirestoreUsageSnapshot = buildSnapshot()

    private fun buildSnapshot(): FirestoreUsageSnapshot = FirestoreUsageSnapshot(
        sessionStartedAtMs = sessionStartedAtMs,
        readsRequested = readsRequested.get(),
        docsReceived = docsReceived.get(),
        writesRequested = writesRequested.get(),
        deletesRequested = deletesRequested.get(),
        batchCommits = batchCommits.get(),
        manifestChecks = manifestChecks.get(),
        chunksDownloaded = chunksDownloaded.get(),
        fullCatalogBootstraps = fullCatalogBootstraps.get(),
        localSqliteSearches = localSqliteSearches.get(),
        localBarcodeScans = localBarcodeScans.get(),
        activeListenerCount = activeListenerMap.size,
        activeListeners = activeListenerMap.keys.sorted(),
        retryCount = retryCount.get(),
        quotaErrorCount = quotaErrorCount.get(),
        operationBreakdown = opStats.entries
            .map { (k, v) ->
                OperationTelemetryStats(
                    operation = k,
                    calls = v.calls.get(),
                    readsEstimated = v.reads.get(),
                    docsReceived = v.docs.get(),
                    writesEstimated = v.writes.get(),
                    deletesEstimated = v.deletes.get(),
                )
            }
            .sortedByDescending { it.readsEstimated + it.writesEstimated + it.deletesEstimated },
    )

    private fun publish() {
        _snapshot.value = buildSnapshot()
    }
}
