package com.example.data.local

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.database.sqlite.SQLiteStatement
import com.example.domain.catalog.CatalogChunkEngine
import com.example.domain.catalog.CodeInterpreter
import com.example.domain.catalog.ProductMatcher
import com.example.domain.model.BarcodeMapping
import com.example.domain.model.MasterProduct
import com.example.domain.model.SupplierParsingRule
import com.example.domain.model.SupplierProductMapping
import com.example.data.sync.CachedDriveFile
import com.example.data.sync.LocalStorageStats
import com.example.data.sync.PendingSyncOp
import com.example.data.sync.SyncOpStatus
import com.example.data.sync.SyncOpType
import com.google.firebase.Timestamp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import java.io.File
import java.util.Date
import java.util.Locale

private const val CACHE_DB_NAME = "matherram_catalog_cache.db"
const val CATALOG_CACHE_DB_VERSION = 7

data class LocalManifestState(
    val manifestVersion: Long = 0L,
    val manifestHash: String = "",
    val lastCheckMs: Long = 0L,
    val lastSyncMs: Long = 0L,
    val totalProducts: Int = 0,
    val supplierDataVersion: Long = 0L,
    val barcodeMappingsVersion: Long = 0L,
)

/**
 * Caché relacional SQLite local para optimizar lecturas de Firestore:
 * - Almacena productos maestros, índice invertido de códigos (`product_code_index`),
 *   búsqueda de texto completo (`products_fts` FTS4), metadatos de `catalogChunks`,
 *   equivalencias proveedor-producto, reglas por RFC y códigos de barras.
 * - Realiza migración de esquema NO destructiva en `onUpgrade` (conserva productos en caché).
 * - Resuelve búsquedas y escaneos en milisegundos con 0 lecturas de Firestore.
 */
class CatalogLocalCache(
    context: Context,
    dbName: String = CACHE_DB_NAME,
) : SQLiteOpenHelper(context.applicationContext, dbName, null, CATALOG_CACHE_DB_VERSION) {

    init {
        // Debe configurarse en el helper ANTES de abrir la BD para evitar que SQLite ejecute
        // PRAGMA journal_mode=TRUNCATE al inicializar y choque con lectores/escritores activos.
        setWriteAheadLoggingEnabled(true)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        runCatching {
            db.rawQuery("PRAGMA busy_timeout = 5000", null).use { it.moveToFirst() }
        }
    }

    private val appContext: Context = context.applicationContext

    @Volatile
    private var activeOwnerUidScope: String? = null

    @Volatile
    private var activeOrgIdScope: String = com.example.domain.model.MATHERRAM_ORG_ID

    private val _totalPendingSyncOps = MutableStateFlow(0)
    val totalPendingSyncOps: StateFlow<Int> = _totalPendingSyncOps.asStateFlow()

    private val _pendingDeletionOps = MutableStateFlow<List<PendingSyncOp>>(emptyList())
    val pendingDeletionOps: StateFlow<List<PendingSyncOp>> = _pendingDeletionOps.asStateFlow()

    private val _conflictSyncOps = MutableStateFlow<List<PendingSyncOp>>(emptyList())
    val conflictSyncOps: StateFlow<List<PendingSyncOp>> = _conflictSyncOps.asStateFlow()

    private val _legacyUnownedSyncOps = MutableStateFlow<List<PendingSyncOp>>(emptyList())
    val legacyUnownedSyncOps: StateFlow<List<PendingSyncOp>> = _legacyUnownedSyncOps.asStateFlow()

    fun setActiveUserScope(
        ownerUid: String?,
        organizationId: String = com.example.domain.model.MATHERRAM_ORG_ID,
    ) {
        activeOwnerUidScope = ownerUid?.trim()?.takeIf { it.isNotBlank() }
        activeOrgIdScope = organizationId.trim().ifBlank { com.example.domain.model.MATHERRAM_ORG_ID }
        refreshPendingSyncFlows()
    }

    override fun onCreate(db: SQLiteDatabase) {
        createCoreTables(db)
        createV2IndexesAndTables(db)
        createV3SyncAndDriveTables(db)
        createV4TasksAnnouncementsTables(db)
        ensureV6PendingSyncColumns(db)
        ensureV7ProductSyncVersionColumn(db)
    }

    private fun createCoreTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS products (
                internal_product_id TEXT PRIMARY KEY,
                product_name TEXT NOT NULL,
                original_code1 TEXT NOT NULL,
                original_code2 TEXT NOT NULL,
                normalized_code1 TEXT NOT NULL,
                normalized_code2 TEXT NOT NULL,
                identified_provider_code TEXT,
                identified_barcode TEXT,
                identified_barcode_format TEXT,
                code_classification_note TEXT,
                additional_equivalences_json TEXT NOT NULL,
                normalized_all_codes_json TEXT NOT NULL,
                search_tokens_json TEXT NOT NULL,
                unit_of_measure TEXT NOT NULL,
                presentation TEXT,
                supplier_name TEXT,
                active INTEGER NOT NULL,
                has_corrupted_code INTEGER NOT NULL,
                corruption_note TEXT,
                import_batch_id TEXT,
                modification_count INTEGER NOT NULL,
                organization_id TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                chunk_id TEXT NOT NULL DEFAULT '',
                bucket_key TEXT NOT NULL DEFAULT '',
                content_hash TEXT NOT NULL DEFAULT '',
                sync_version INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_products_active ON products(active, product_name)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_products_codes ON products(normalized_code1, normalized_code2)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS supplier_mappings (
                id TEXT PRIMARY KEY,
                supplier_key TEXT NOT NULL,
                supplier_rfc TEXT,
                supplier_name TEXT NOT NULL,
                provider_code TEXT NOT NULL,
                normalized_provider_code TEXT NOT NULL,
                internal_product_id TEXT NOT NULL,
                master_product_name TEXT NOT NULL,
                confirmed_by_uid TEXT NOT NULL,
                confirmed_by_name TEXT NOT NULL,
                active INTEGER NOT NULL,
                organization_id TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_smap_lookup ON supplier_mappings(normalized_provider_code, active)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS supplier_parsing_rules (
                id TEXT PRIMARY KEY,
                supplier_rfc TEXT NOT NULL,
                supplier_name TEXT NOT NULL,
                template_id TEXT NOT NULL,
                format_version INTEGER NOT NULL,
                code_placement TEXT NOT NULL,
                separator TEXT,
                code_regex TEXT,
                code_col_idx INTEGER,
                qty_col_idx INTEGER,
                unit_col_idx INTEGER,
                desc_col_idx INTEGER,
                header_markers_json TEXT NOT NULL,
                date_format_hint TEXT,
                folio_marker TEXT,
                ignored_keywords_json TEXT NOT NULL,
                layout_signature TEXT,
                active INTEGER NOT NULL,
                prefers_xml INTEGER NOT NULL,
                updated_by_uid TEXT NOT NULL,
                updated_by_name TEXT NOT NULL,
                organization_id TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_srule_rfc ON supplier_parsing_rules(supplier_rfc, active)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS barcode_mappings (
                id TEXT PRIMARY KEY,
                barcode TEXT NOT NULL,
                barcode_format TEXT,
                internal_code TEXT NOT NULL,
                internal_product_id TEXT,
                product_description TEXT NOT NULL,
                supplier_name TEXT,
                supplier_rfc TEXT,
                unit_of_measure TEXT,
                presentation TEXT,
                verified_by_uid TEXT NOT NULL,
                verified_by_name TEXT NOT NULL,
                organization_id TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_bmap_code ON barcode_mappings(barcode)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS sync_meta (
                collection_name TEXT PRIMARY KEY,
                last_updated_ms INTEGER NOT NULL
            )
            """.trimIndent(),
        )
    }

    private fun createV2IndexesAndTables(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_products_chunk ON products(chunk_id)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_products_bucket ON products(bucket_key)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS product_code_index (
                normalized_code TEXT NOT NULL,
                internal_product_id TEXT NOT NULL,
                PRIMARY KEY (normalized_code, internal_product_id)
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_pci_code ON product_code_index(normalized_code)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_pci_product ON product_code_index(internal_product_id)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS catalog_chunks_meta (
                chunk_id TEXT PRIMARY KEY,
                bucket_key TEXT NOT NULL,
                version INTEGER NOT NULL,
                content_hash TEXT NOT NULL,
                item_count INTEGER NOT NULL,
                byte_size INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL
            )
            """.trimIndent(),
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS catalog_sync_state (
                state_key TEXT PRIMARY KEY,
                value_text TEXT NOT NULL DEFAULT '',
                value_long INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )

        db.execSQL(
            """
            CREATE VIRTUAL TABLE IF NOT EXISTS products_fts USING fts4(
                internal_product_id,
                product_name,
                codes_text,
                tokens_text,
                notindexed=internal_product_id
            )
            """.trimIndent(),
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Migración NO destructiva: preserva 100% de los datos locales existentes.
        if (oldVersion < 2) {
            val existingCols = mutableSetOf<String>()
            db.rawQuery("PRAGMA table_info(products)", null).use { c ->
                val nameIdx = c.getColumnIndex("name")
                while (c.moveToNext()) {
                    if (nameIdx >= 0) existingCols.add(c.getString(nameIdx))
                }
            }
            if ("chunk_id" !in existingCols) {
                db.execSQL("ALTER TABLE products ADD COLUMN chunk_id TEXT NOT NULL DEFAULT ''")
            }
            if ("bucket_key" !in existingCols) {
                db.execSQL("ALTER TABLE products ADD COLUMN bucket_key TEXT NOT NULL DEFAULT ''")
            }
            if ("content_hash" !in existingCols) {
                db.execSQL("ALTER TABLE products ADD COLUMN content_hash TEXT NOT NULL DEFAULT ''")
            }
            createCoreTables(db)
            createV2IndexesAndTables(db)
            backfillV2IndexesFromExistingProducts(db)
        }
        if (oldVersion < 3) {
            createV3SyncAndDriveTables(db)
        }
        if (oldVersion < 4) {
            createV4TasksAnnouncementsTables(db)
        }
        if (oldVersion < 5) {
            ensureInboxBadgesPendingConfirmColumn(db)
        }
        if (oldVersion < 6) {
            ensureV6PendingSyncColumns(db)
        }
        if (oldVersion < 7) {
            ensureV7ProductSyncVersionColumn(db)
        }
    }

    private fun ensureV7ProductSyncVersionColumn(db: SQLiteDatabase) {
        val existingCols = mutableSetOf<String>()
        db.rawQuery("PRAGMA table_info(products)", null).use { c ->
            val nameIdx = c.getColumnIndex("name")
            while (c.moveToNext()) {
                if (nameIdx >= 0) existingCols.add(c.getString(nameIdx))
            }
        }
        if ("sync_version" !in existingCols) {
            db.execSQL("ALTER TABLE products ADD COLUMN sync_version INTEGER NOT NULL DEFAULT 0")
        }
    }

    private fun ensureV6PendingSyncColumns(db: SQLiteDatabase) {
        val existingCols = mutableSetOf<String>()
        db.rawQuery("PRAGMA table_info(pending_sync_ops)", null).use { c ->
            val nameIdx = c.getColumnIndex("name")
            while (c.moveToNext()) {
                if (nameIdx >= 0) existingCols.add(c.getString(nameIdx))
            }
        }
        if ("owner_uid" !in existingCols) {
            db.execSQL("ALTER TABLE pending_sync_ops ADD COLUMN owner_uid TEXT NOT NULL DEFAULT ''")
        }
        if ("organization_id" !in existingCols) {
            db.execSQL("ALTER TABLE pending_sync_ops ADD COLUMN organization_id TEXT NOT NULL DEFAULT '${com.example.domain.model.MATHERRAM_ORG_ID}'")
        }
        if ("depends_on_op_id" !in existingCols) {
            db.execSQL("ALTER TABLE pending_sync_ops ADD COLUMN depends_on_op_id TEXT")
        }
        if ("error_category" !in existingCols) {
            db.execSQL("ALTER TABLE pending_sync_ops ADD COLUMN error_category TEXT")
        }
        if ("failure_reason_code" !in existingCols) {
            db.execSQL("ALTER TABLE pending_sync_ops ADD COLUMN failure_reason_code TEXT")
        }
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_pending_sync_owner ON pending_sync_ops(owner_uid, organization_id, created_at_ms)")
    }

    private fun createV3SyncAndDriveTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS pending_sync_ops (
                operation_id TEXT PRIMARY KEY,
                invoice_id TEXT NOT NULL,
                item_id TEXT NOT NULL,
                op_type TEXT NOT NULL,
                payload_json TEXT NOT NULL,
                status TEXT NOT NULL DEFAULT 'PENDING',
                retry_count INTEGER NOT NULL DEFAULT 0,
                last_error TEXT,
                next_retry_at_ms INTEGER NOT NULL DEFAULT 0,
                created_at_ms INTEGER NOT NULL,
                owner_uid TEXT NOT NULL DEFAULT '',
                organization_id TEXT NOT NULL DEFAULT '${com.example.domain.model.MATHERRAM_ORG_ID}',
                depends_on_op_id TEXT,
                error_category TEXT,
                failure_reason_code TEXT
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_pending_sync_inv ON pending_sync_ops(invoice_id, status)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_pending_sync_retry ON pending_sync_ops(status, next_retry_at_ms)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_pending_sync_owner ON pending_sync_ops(owner_uid, organization_id, created_at_ms)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS drive_file_cache (
                file_key TEXT PRIMARY KEY,
                drive_file_id TEXT NOT NULL DEFAULT '',
                sha256 TEXT NOT NULL DEFAULT '',
                local_path TEXT NOT NULL,
                mime_type TEXT NOT NULL,
                byte_size INTEGER NOT NULL DEFAULT 0,
                last_accessed_ms INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_drive_cache_sha ON drive_file_cache(sha256)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_drive_cache_lru ON drive_file_cache(last_accessed_ms)")
    }

    private fun createV4TasksAnnouncementsTables(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS tasks_cache (
                task_id TEXT PRIMARY KEY,
                organization_id TEXT NOT NULL,
                status TEXT NOT NULL,
                due_at_iso TEXT,
                updated_at_iso TEXT NOT NULL,
                raw_json TEXT NOT NULL,
                cached_at_ms INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_tasks_cache_org ON tasks_cache(organization_id, status, updated_at_iso)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS announcements_cache (
                announcement_id TEXT PRIMARY KEY,
                organization_id TEXT NOT NULL,
                priority TEXT NOT NULL,
                created_at_iso TEXT NOT NULL,
                raw_json TEXT NOT NULL,
                cached_at_ms INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_ann_cache_org ON announcements_cache(organization_id, priority, created_at_iso)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS inbox_badges_cache (
                user_id TEXT PRIMARY KEY,
                pending_tasks INTEGER NOT NULL DEFAULT 0,
                review_tasks INTEGER NOT NULL DEFAULT 0,
                unread_announcements INTEGER NOT NULL DEFAULT 0,
                pending_confirm_announcements INTEGER NOT NULL DEFAULT 0,
                updated_at_ms INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent(),
        )
    }

    private fun ensureInboxBadgesPendingConfirmColumn(db: SQLiteDatabase) {
        val existingCols = mutableSetOf<String>()
        db.rawQuery("PRAGMA table_info(inbox_badges_cache)", null).use { c ->
            val nameIdx = c.getColumnIndex("name")
            while (c.moveToNext()) {
                if (nameIdx >= 0) existingCols.add(c.getString(nameIdx))
            }
        }
        if ("pending_confirm_announcements" !in existingCols) {
            db.execSQL("ALTER TABLE inbox_badges_cache ADD COLUMN pending_confirm_announcements INTEGER NOT NULL DEFAULT 0")
        }
    }

    private fun backfillV2IndexesFromExistingProducts(db: SQLiteDatabase) {
        val existing = mutableListOf<MasterProduct>()
        db.rawQuery("SELECT * FROM products", null).use { c ->
            while (c.moveToNext()) {
                existing.add(c.toMasterProduct())
            }
        }
        if (existing.isEmpty()) return
        val insertCodeStmt = db.compileStatement(
            "INSERT OR IGNORE INTO product_code_index(normalized_code, internal_product_id) VALUES (?, ?)",
        )
        val insertFtsStmt = db.compileStatement(
            "INSERT INTO products_fts(internal_product_id, product_name, codes_text, tokens_text) VALUES (?, ?, ?, ?)",
        )
        val updateHashStmt = db.compileStatement(
            "UPDATE products SET bucket_key = ?, content_hash = ? WHERE internal_product_id = ?",
        )
        existing.forEach { prod ->
            val id = prod.internalProductId
            val bucket = CatalogChunkEngine.bucketForProductId(id)
            val hash = CatalogChunkEngine.computeProductContentHash(prod)
            updateHashStmt.clearBindings()
            updateHashStmt.bindString(1, bucket)
            updateHashStmt.bindString(2, hash)
            updateHashStmt.bindString(3, id)
            updateHashStmt.executeUpdateDelete()

            collectAllNormalizedCodesForProduct(prod).forEach { code ->
                insertCodeStmt.clearBindings()
                insertCodeStmt.bindString(1, code)
                insertCodeStmt.bindString(2, id)
                insertCodeStmt.executeInsert()
            }

            insertFtsStmt.clearBindings()
            insertFtsStmt.bindString(1, id)
            insertFtsStmt.bindString(2, prod.productName)
            insertFtsStmt.bindString(3, buildFtsCodesText(prod))
            insertFtsStmt.bindString(4, prod.searchTokens.joinToString(" "))
            insertFtsStmt.executeInsert()
        }
    }

    fun getLastSyncMs(collectionName: String): Long {
        readableDatabase.rawQuery(
            "SELECT last_updated_ms FROM sync_meta WHERE collection_name = ?",
            arrayOf(collectionName),
        ).use { c ->
            return if (c.moveToFirst()) c.getLong(0) else 0L
        }
    }

    fun setLastSyncMs(collectionName: String, epochMs: Long) {
        val cv = ContentValues().apply {
            put("collection_name", collectionName)
            put("last_updated_ms", epochMs)
        }
        writableDatabase.insertWithOnConflict("sync_meta", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getManifestSyncState(): LocalManifestState {
        val map = mutableMapOf<String, Pair<String, Long>>()
        readableDatabase.rawQuery("SELECT state_key, value_text, value_long FROM catalog_sync_state", null).use { c ->
            while (c.moveToNext()) {
                map[c.getString(0)] = c.getString(1) to c.getLong(2)
            }
        }
        return LocalManifestState(
            manifestVersion = map[STATE_MANIFEST_VERSION]?.second ?: 0L,
            manifestHash = map[STATE_MANIFEST_HASH]?.first.orEmpty(),
            lastCheckMs = map[STATE_LAST_MANIFEST_CHECK_MS]?.second ?: 0L,
            lastSyncMs = map[STATE_LAST_MANIFEST_SYNC_MS]?.second ?: 0L,
            totalProducts = (map[STATE_MANIFEST_TOTAL_PRODUCTS]?.second ?: 0L).toInt(),
            supplierDataVersion = map[STATE_SUPPLIER_DATA_VERSION]?.second ?: 0L,
            barcodeMappingsVersion = map[STATE_BARCODE_MAPPINGS_VERSION]?.second ?: 0L,
        )
    }

    fun setLastManifestCheckMs(epochMs: Long) {
        putSyncState(writableDatabase, STATE_LAST_MANIFEST_CHECK_MS, "", epochMs)
    }

    fun saveSyncCheckpoint(key: String, payloadJson: String) {
        putSyncState(writableDatabase, "ckpt_$key", payloadJson, System.currentTimeMillis())
    }

    fun loadSyncCheckpoint(key: String): String? {
        readableDatabase.rawQuery(
            "SELECT value_text FROM catalog_sync_state WHERE state_key = ?",
            arrayOf("ckpt_$key"),
        ).use { c ->
            return if (c.moveToFirst()) c.getString(0).takeIf { it.isNotBlank() } else null
        }
    }

    fun clearSyncCheckpoint(key: String) {
        writableDatabase.delete("catalog_sync_state", "state_key = ?", arrayOf("ckpt_$key"))
    }

    fun getInstalledChunkHashes(): Map<String, String> {
        val map = linkedMapOf<String, String>()
        readableDatabase.rawQuery("SELECT chunk_id, content_hash FROM catalog_chunks_meta", null).use { c ->
            while (c.moveToNext()) {
                map[c.getString(0)] = c.getString(1)
            }
        }
        return map
    }

    fun getInstalledChunksCount(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM catalog_chunks_meta", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun getProductCount(onlyActive: Boolean = false): Int {
        val sql = if (onlyActive) "SELECT COUNT(*) FROM products WHERE active = 1" else "SELECT COUNT(*) FROM products"
        readableDatabase.rawQuery(sql, null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun getProductsInBuckets(baseBucketKeys: Set<String>): List<MasterProduct> {
        if (baseBucketKeys.isEmpty()) return emptyList()
        val list = mutableListOf<MasterProduct>()
        baseBucketKeys.chunked(200).forEach { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            val sql = "SELECT * FROM products WHERE bucket_key IN ($placeholders)"
            readableDatabase.rawQuery(sql, chunk.toTypedArray()).use { c ->
                while (c.moveToNext()) {
                    list.add(c.toMasterProduct())
                }
            }
        }
        return list
    }

    fun getAllProductsForCatalogRebuild(): List<MasterProduct> {
        val list = mutableListOf<MasterProduct>()
        readableDatabase.rawQuery("SELECT * FROM products ORDER BY internal_product_id ASC", null).use { c ->
            while (c.moveToNext()) {
                list.add(c.toMasterProduct())
            }
        }
        return list
    }

    fun getStoredProductHashes(): Map<String, String> {
        val map = HashMap<String, String>()
        readableDatabase.rawQuery("SELECT internal_product_id, content_hash FROM products", null).use { c ->
            while (c.moveToNext()) {
                map[c.getString(0)] = c.getString(1)
            }
        }
        return map
    }

    /**
     * Aplica un chunk descargado y verificado de manera atómica dentro de una sola transacción SQLite.
     * No actualiza `manifest_version` todavía (se hace en [finalizeChunkedManifestSync]) para garantizar
     * reanudación limpia sin reprocesar chunks ya descargados si la red cae a la mitad.
     */
    fun upsertVerifiedChunk(
        entry: CatalogChunkEngine.ManifestChunkEntry,
        productsWithHashes: List<Pair<MasterProduct, String>>,
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val baseBucket = CatalogChunkEngine.baseBucketKey(entry.bucketKey)
            val statements = prepareProductWriteStatements(db)
            productsWithHashes.forEach { (prod, hash) ->
                val bucket = CatalogChunkEngine.bucketForProductId(prod.internalProductId.ifBlank { prod.id })
                writeProductWithStatements(
                    db = db,
                    stmt = statements,
                    product = prod,
                    chunkId = entry.chunkId,
                    bucketKey = bucket.ifBlank { baseBucket },
                    contentHash = hash,
                )
            }
            val metaCv = ContentValues().apply {
                put("chunk_id", entry.chunkId)
                put("bucket_key", entry.bucketKey)
                put("version", entry.version)
                put("content_hash", entry.contentHash)
                put("item_count", entry.itemCount)
                put("byte_size", entry.byteSize)
                put("updated_at_ms", System.currentTimeMillis())
            }
            db.insertWithOnConflict("catalog_chunks_meta", null, metaCv, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Finaliza la sincronización del manifiesto en una transacción SQLite:
     * elimina chunks obsoletos y sus productos huérfanos, y solo entonces avanza
     * `manifest_version` y `manifest_hash`.
     */
    fun finalizeChunkedManifestSync(
        manifestVersion: Long,
        manifestHash: String,
        totalProducts: Int,
        supplierDataVersion: Long,
        barcodeMappingsVersion: Long,
        obsoleteChunkIds: List<String>,
        activeChunkIds: Set<String>,
        syncedAtMs: Long = System.currentTimeMillis(),
    ) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            obsoleteChunkIds.filter { it !in activeChunkIds }.forEach { oldChunkId ->
                db.execSQL(
                    "DELETE FROM product_code_index WHERE internal_product_id IN (SELECT internal_product_id FROM products WHERE chunk_id = ?)",
                    arrayOf(oldChunkId),
                )
                db.execSQL(
                    "DELETE FROM products_fts WHERE internal_product_id IN (SELECT internal_product_id FROM products WHERE chunk_id = ?)",
                    arrayOf(oldChunkId),
                )
                db.delete("products", "chunk_id = ?", arrayOf(oldChunkId))
                db.delete("catalog_chunks_meta", "chunk_id = ?", arrayOf(oldChunkId))
            }
            putSyncState(db, STATE_MANIFEST_VERSION, "", manifestVersion)
            putSyncState(db, STATE_MANIFEST_HASH, manifestHash, manifestVersion)
            putSyncState(db, STATE_MANIFEST_TOTAL_PRODUCTS, "", totalProducts.toLong())
            putSyncState(db, STATE_SUPPLIER_DATA_VERSION, "", supplierDataVersion)
            putSyncState(db, STATE_BARCODE_MAPPINGS_VERSION, "", barcodeMappingsVersion)
            putSyncState(db, STATE_LAST_MANIFEST_SYNC_MS, "", syncedAtMs)
            putSyncState(db, STATE_LAST_MANIFEST_CHECK_MS, "", syncedAtMs)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun upsertProducts(
        products: List<MasterProduct>,
        chunkId: String = "",
    ) {
        if (products.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val statements = prepareProductWriteStatements(db)
            products.forEach { p ->
                val prodId = p.internalProductId.ifBlank { p.id }
                if (prodId.isBlank()) return@forEach
                val bucket = CatalogChunkEngine.bucketForProductId(prodId)
                val hash = CatalogChunkEngine.computeProductContentHash(p)
                writeProductWithStatements(
                    db = db,
                    stmt = statements,
                    product = p,
                    chunkId = chunkId,
                    bucketKey = bucket,
                    contentHash = hash,
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private class ProductWriteStatements(
        val deleteCodeIdx: SQLiteStatement,
        val insertCodeIdx: SQLiteStatement,
        val deleteFts: SQLiteStatement,
        val insertFts: SQLiteStatement,
    )

    private fun prepareProductWriteStatements(db: SQLiteDatabase): ProductWriteStatements =
        ProductWriteStatements(
            deleteCodeIdx = db.compileStatement("DELETE FROM product_code_index WHERE internal_product_id = ?"),
            insertCodeIdx = db.compileStatement(
                "INSERT OR IGNORE INTO product_code_index(normalized_code, internal_product_id) VALUES (?, ?)",
            ),
            deleteFts = db.compileStatement("DELETE FROM products_fts WHERE internal_product_id = ?"),
            insertFts = db.compileStatement(
                "INSERT INTO products_fts(internal_product_id, product_name, codes_text, tokens_text) VALUES (?, ?, ?, ?)",
            ),
        )

    private fun writeProductWithStatements(
        db: SQLiteDatabase,
        stmt: ProductWriteStatements,
        product: MasterProduct,
        chunkId: String,
        bucketKey: String,
        contentHash: String,
    ) {
        val prodId = product.internalProductId.ifBlank { product.id }
        if (prodId.isBlank()) return

        // Monotonic sync_version guard: never let a stale/older response overwrite newer SQLite data.
        var existingSyncVersion = 0L
        db.rawQuery(
            "SELECT sync_version FROM products WHERE internal_product_id = ? LIMIT 1",
            arrayOf(prodId),
        ).use { c ->
            if (c.moveToFirst()) {
                existingSyncVersion = c.getLong(0)
            }
        }
        if (existingSyncVersion > 0L && product.syncVersion < existingSyncVersion) {
            return
        }
        val effectiveSyncVersion = maxOf(product.syncVersion, existingSyncVersion)

        val cv = ContentValues().apply {
            put("internal_product_id", prodId)
            put("product_name", product.productName)
            put("original_code1", product.originalCode1)
            put("original_code2", product.originalCode2)
            put("normalized_code1", product.normalizedCode1)
            put("normalized_code2", product.normalizedCode2)
            put("identified_provider_code", product.identifiedProviderCode)
            put("identified_barcode", product.identifiedBarcode)
            put("identified_barcode_format", product.identifiedBarcodeFormat)
            put("code_classification_note", product.codeClassificationNote)
            put("additional_equivalences_json", JSONArray(product.additionalEquivalences).toString())
            put("normalized_all_codes_json", JSONArray(product.normalizedAllCodes).toString())
            put("search_tokens_json", JSONArray(product.searchTokens).toString())
            put("unit_of_measure", product.unitOfMeasure)
            put("presentation", product.presentation)
            put("supplier_name", product.supplierName)
            put("active", if (product.active) 1 else 0)
            put("has_corrupted_code", if (product.hasCorruptedCode) 1 else 0)
            put("corruption_note", product.corruptionNote)
            put("import_batch_id", product.importBatchId)
            put("modification_count", product.modificationCount)
            put("sync_version", effectiveSyncVersion)
            put("organization_id", product.organizationId)
            put("updated_at_ms", product.updatedAt?.toDate()?.time ?: System.currentTimeMillis())
            put("chunk_id", chunkId)
            put("bucket_key", bucketKey)
            put("content_hash", contentHash)
        }
        db.insertWithOnConflict("products", null, cv, SQLiteDatabase.CONFLICT_REPLACE)

        stmt.deleteCodeIdx.clearBindings()
        stmt.deleteCodeIdx.bindString(1, prodId)
        stmt.deleteCodeIdx.executeUpdateDelete()

        collectAllNormalizedCodesForProduct(product).forEach { code ->
            stmt.insertCodeIdx.clearBindings()
            stmt.insertCodeIdx.bindString(1, code)
            stmt.insertCodeIdx.bindString(2, prodId)
            stmt.insertCodeIdx.executeInsert()
        }

        stmt.deleteFts.clearBindings()
        stmt.deleteFts.bindString(1, prodId)
        stmt.deleteFts.executeUpdateDelete()

        stmt.insertFts.clearBindings()
        stmt.insertFts.bindString(1, prodId)
        stmt.insertFts.bindString(2, CodeInterpreter.stripAccents(product.productName))
        stmt.insertFts.bindString(3, buildFtsCodesText(product))
        stmt.insertFts.bindString(4, product.searchTokens.joinToString(" "))
        stmt.insertFts.executeInsert()
    }

    private fun collectAllNormalizedCodesForProduct(p: MasterProduct): Set<String> {
        val codes = linkedSetOf<String>()
        p.normalizedAllCodes.forEach { c ->
            CodeInterpreter.buildSearchVariants(c).forEach { codes.add(it) }
        }
        CodeInterpreter.buildSearchVariants(p.originalCode1).forEach { codes.add(it) }
        CodeInterpreter.buildSearchVariants(p.originalCode2).forEach { codes.add(it) }
        p.identifiedBarcode?.let { b -> CodeInterpreter.buildSearchVariants(b).forEach { codes.add(it) } }
        p.additionalEquivalences.forEach { eq -> CodeInterpreter.buildSearchVariants(eq).forEach { codes.add(it) } }
        return codes.filterTo(linkedSetOf()) { it.isNotBlank() }
    }

    private fun buildFtsCodesText(p: MasterProduct): String = buildSet {
        add(p.originalCode1)
        add(p.originalCode2)
        add(p.normalizedCode1)
        add(p.normalizedCode2)
        p.identifiedBarcode?.let { add(it) }
        addAll(p.additionalEquivalences)
        addAll(p.normalizedAllCodes)
    }.filter { it.isNotBlank() }.joinToString(" ")

    private fun android.database.Cursor.toMasterProduct(): MasterProduct {
        val updatedMs = getLong(getColumnIndexOrThrow("updated_at_ms"))
        val id = getString(getColumnIndexOrThrow("internal_product_id"))
        return MasterProduct(
            id = id,
            internalProductId = id,
            productName = getString(getColumnIndexOrThrow("product_name")),
            originalCode1 = getString(getColumnIndexOrThrow("original_code1")),
            originalCode2 = getString(getColumnIndexOrThrow("original_code2")),
            normalizedCode1 = getString(getColumnIndexOrThrow("normalized_code1")),
            normalizedCode2 = getString(getColumnIndexOrThrow("normalized_code2")),
            identifiedProviderCode = getStringOrNull("identified_provider_code"),
            identifiedBarcode = getStringOrNull("identified_barcode"),
            identifiedBarcodeFormat = getStringOrNull("identified_barcode_format"),
            codeClassificationNote = getStringOrNull("code_classification_note"),
            additionalEquivalences = parseJsonArray(getString(getColumnIndexOrThrow("additional_equivalences_json"))),
            normalizedAllCodes = parseJsonArray(getString(getColumnIndexOrThrow("normalized_all_codes_json"))),
            searchTokens = parseJsonArray(getString(getColumnIndexOrThrow("search_tokens_json"))),
            unitOfMeasure = getString(getColumnIndexOrThrow("unit_of_measure")),
            presentation = getStringOrNull("presentation"),
            supplierName = getStringOrNull("supplier_name"),
            active = getInt(getColumnIndexOrThrow("active")) == 1,
            hasCorruptedCode = getInt(getColumnIndexOrThrow("has_corrupted_code")) == 1,
            corruptionNote = getStringOrNull("corruption_note"),
            importBatchId = getStringOrNull("import_batch_id"),
            modificationCount = getLong(getColumnIndexOrThrow("modification_count")),
            syncVersion = getColumnIndex("sync_version").let { idx -> if (idx >= 0 && !isNull(idx)) getLong(idx) else 0L },
            organizationId = getString(getColumnIndexOrThrow("organization_id")),
            updatedAt = if (updatedMs > 0L) Timestamp(Date(updatedMs)) else null,
        )
    }

    fun getAllProducts(limit: Int = 500): List<MasterProduct> =
        getProductsPage(limit = limit, offset = 0)

    fun getProductsPage(limit: Int = 100, offset: Int = 0): List<MasterProduct> {
        val list = mutableListOf<MasterProduct>()
        val sql = "SELECT * FROM products ORDER BY product_name COLLATE NOCASE ASC LIMIT ? OFFSET ?"
        readableDatabase.rawQuery(sql, arrayOf(limit.toString(), offset.coerceAtLeast(0).toString())).use { c ->
            while (c.moveToNext()) {
                list.add(c.toMasterProduct())
            }
        }
        return list
    }

    fun searchCatalogFiltered(
        query: String = "",
        filterMode: String = "ALL",
        limit: Int = 60,
        offset: Int = 0,
        customSynonyms: Map<String, String> = emptyMap(),
    ): List<MasterProduct> {
        val clean = query.trim()
        if (filterMode == "ALL") {
            return searchProductsLocal(
                query = clean,
                limit = limit,
                offset = offset,
                customSynonyms = customSynonyms,
            )
        }
        val base = if (clean.isNotEmpty()) {
            searchProductsLocal(
                query = clean,
                limit = 400,
                offset = 0,
                customSynonyms = customSynonyms,
            ).filter { matchesCatalogFilterMode(it, filterMode) }
                .drop(offset.coerceAtLeast(0))
                .take(limit)
        } else {
            val whereClause = catalogFilterSqlWhere(filterMode)
            val list = mutableListOf<MasterProduct>()
            readableDatabase.rawQuery(
                "SELECT * FROM products WHERE $whereClause ORDER BY product_name COLLATE NOCASE ASC LIMIT ? OFFSET ?",
                arrayOf(limit.toString(), offset.coerceAtLeast(0).toString()),
            ).use { c ->
                while (c.moveToNext()) list.add(c.toMasterProduct())
            }
            list
        }
        return base
    }

    fun countCatalogFiltered(filterMode: String = "ALL"): Int {
        val whereClause = catalogFilterSqlWhere(filterMode)
        readableDatabase.rawQuery("SELECT COUNT(*) FROM products WHERE $whereClause", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    private fun catalogFilterSqlWhere(filterMode: String): String = when (filterMode) {
        "CORRUPTED" -> "has_corrupted_code = 1"
        "MISSING_PROVIDER" -> "(identified_provider_code IS NULL OR TRIM(identified_provider_code) = '')"
        "MISSING_BARCODE" -> "(identified_barcode IS NULL OR TRIM(identified_barcode) = '')"
        "DUPLICATE_CODE" -> """
            internal_product_id IN (
                SELECT pci.internal_product_id FROM product_code_index pci
                WHERE pci.normalized_code IN (
                    SELECT normalized_code FROM product_code_index
                    GROUP BY normalized_code HAVING COUNT(DISTINCT internal_product_id) > 1
                )
            )
        """.trimIndent()
        else -> "1 = 1"
    }

    private fun matchesCatalogFilterMode(prod: MasterProduct, filterMode: String): Boolean = when (filterMode) {
        "CORRUPTED" -> prod.hasCorruptedCode
        "MISSING_PROVIDER" -> prod.identifiedProviderCode.isNullOrBlank()
        "MISSING_BARCODE" -> prod.identifiedBarcode.isNullOrBlank()
        "DUPLICATE_CODE" -> {
            val codes = collectAllNormalizedCodesForProduct(prod).toList()
            if (codes.isEmpty()) false else {
                val ph = codes.joinToString(",") { "?" }
                readableDatabase.rawQuery(
                    "SELECT COUNT(*) FROM (SELECT normalized_code FROM product_code_index WHERE normalized_code IN ($ph) GROUP BY normalized_code HAVING COUNT(DISTINCT internal_product_id) > 1)",
                    codes.toTypedArray(),
                ).use { c -> c.moveToFirst() && c.getInt(0) > 0 }
            }
        }
        else -> true
    }

    fun getProductsByIds(ids: List<String>): Map<String, MasterProduct> {
        val cleanIds = ids.filter { it.isNotBlank() }.distinct()
        if (cleanIds.isEmpty()) return emptyMap()
        val result = linkedMapOf<String, MasterProduct>()
        cleanIds.chunked(400).forEach { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            val sql = "SELECT * FROM products WHERE internal_product_id IN ($placeholders)"
            readableDatabase.rawQuery(sql, chunk.toTypedArray()).use { c ->
                while (c.moveToNext()) {
                    val prod = c.toMasterProduct()
                    result[prod.internalProductId] = prod
                }
            }
        }
        return result
    }

    /**
     * Búsqueda local ultra rápida en 16k–100k+ productos combinando:
     * 1) Índice exacto `product_code_index` (incluye códigos con ceros iniciales y equivalencias).
     * 2) Índice FTS4 `products_fts` con coincidencia por prefijo para descripción y sinónimos.
     * 3) Respaldo `LIKE` acotado para consultas con símbolos especiales (ej. `3/8"`).
     */
    fun searchProductsLocal(
        query: String,
        limit: Int = 100,
        offset: Int = 0,
        customSynonyms: Map<String, String> = emptyMap(),
    ): List<MasterProduct> {
        val clean = query.trim()
        if (clean.isEmpty()) {
            return getProductsPage(limit = limit, offset = offset)
        }

        val candidateIds = linkedSetOf<String>()
        val db = readableDatabase
        val candidateCap = (limit * 4).coerceIn(150, 450)

        // 1. Índice exacto de códigos (código 1, código 2, barras, equivalencias y variantes con ceros)
        val codeVariants = CodeInterpreter.buildSearchVariants(clean).distinct()
        if (codeVariants.isNotEmpty()) {
            val placeholders = codeVariants.joinToString(",") { "?" }
            db.rawQuery(
                "SELECT DISTINCT internal_product_id FROM product_code_index WHERE normalized_code IN ($placeholders) LIMIT $candidateCap",
                codeVariants.toTypedArray(),
            ).use { c ->
                while (c.moveToNext()) {
                    candidateIds.add(c.getString(0))
                }
            }
        }

        // 2. Búsqueda FTS4 con prefijos
        if (candidateIds.size < candidateCap) {
            val ftsQuery = buildFtsMatchExpression(clean, customSynonyms)
            if (ftsQuery.isNotBlank()) {
                runCatching {
                    db.rawQuery(
                        "SELECT internal_product_id FROM products_fts WHERE products_fts MATCH ? LIMIT ${candidateCap - candidateIds.size}",
                        arrayOf(ftsQuery),
                    ).use { c ->
                        while (c.moveToNext()) {
                            candidateIds.add(c.getString(0))
                        }
                    }
                }
            }
        }

        // 3. Respaldo por LIKE sobre columnas indexadas/prefijos cuando FTS no devolvió suficientes candidatos
        if (candidateIds.isEmpty()) {
            val rawTerms = clean.split(Regex("\\s+")).map { it.trim() }.filter { it.length >= 2 }.take(4)
            if (rawTerms.isNotEmpty()) {
                val clauses = mutableListOf<String>()
                val args = mutableListOf<String>()
                rawTerms.forEach { term ->
                    val upper = CodeInterpreter.stripAccents(term).uppercase(Locale.ROOT)
                    clauses.add("normalized_code1 LIKE ?")
                    args.add("$upper%")
                    clauses.add("normalized_code2 LIKE ?")
                    args.add("$upper%")
                    clauses.add("LOWER(product_name) LIKE ?")
                    args.add("%${term.lowercase(Locale.ROOT)}%")
                }
                val sql = "SELECT internal_product_id FROM products WHERE ${clauses.joinToString(" OR ")} LIMIT $candidateCap"
                db.rawQuery(sql, args.toTypedArray()).use { c ->
                    while (c.moveToNext()) {
                        candidateIds.add(c.getString(0))
                    }
                }
            }
        }

        if (candidateIds.isEmpty()) return emptyList()
        val candidates = getProductsByIds(candidateIds.toList()).values.toList()
        if (candidates.isEmpty()) return emptyList()
        val ranked = ProductMatcher.rankCandidates(clean, candidates, limit = limit + offset, customSynonyms = customSynonyms)
        return if (offset > 0) ranked.drop(offset).take(limit) else ranked.take(limit)
    }

    private fun buildFtsMatchExpression(
        rawQuery: String,
        customSynonyms: Map<String, String>,
    ): String {
        val stripped = CodeInterpreter.stripAccents(rawQuery).uppercase(Locale.ROOT)
        val rawTokens = stripped.split(Regex("[^A-Z0-9]+")).filter { it.length >= 2 }.take(5)
        if (rawTokens.isEmpty()) return ""

        val synonymExtras = ProductMatcher.normalizeAndExpandWords(rawQuery, customSynonyms)
            .map { CodeInterpreter.stripAccents(it).uppercase(Locale.ROOT).replace(Regex("[^A-Z0-9]"), "") }
            .filter { it.length >= 2 }
            .distinct()

        return if (rawTokens.size == 1 && synonymExtras.size > 1) {
            synonymExtras.take(5).joinToString(" OR ") { "$it*" }
        } else {
            rawTokens.joinToString(" ") { "$it*" }
        }
    }

    /**
     * Búsqueda por lote de códigos mediante `product_code_index` O(log N) sin escaneo completo de tabla.
     */
    fun lookupByNormalizedCodes(rawCodes: List<String>): Map<String, List<MasterProduct>> {
        val variants = rawCodes.flatMap { CodeInterpreter.buildSearchVariants(it) }.distinct()
        if (variants.isEmpty()) return emptyMap()

        val db = readableDatabase
        val matchedIds = linkedSetOf<String>()
        variants.chunked(400).forEach { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            db.rawQuery(
                "SELECT DISTINCT internal_product_id FROM product_code_index WHERE normalized_code IN ($placeholders)",
                chunk.toTypedArray(),
            ).use { c ->
                while (c.moveToNext()) {
                    matchedIds.add(c.getString(0))
                }
            }
        }
        if (matchedIds.isEmpty()) return emptyMap()

        val productsById = getProductsByIds(matchedIds.toList())
        val variantSet = variants.toSet()
        val result = linkedMapOf<String, MutableList<MasterProduct>>()
        productsById.values.forEach { prod ->
            collectAllNormalizedCodesForProduct(prod).forEach { code ->
                if (code in variantSet) {
                    result.getOrPut(code) { mutableListOf() }.add(prod)
                }
            }
        }
        return result.mapValues { it.value.distinctBy { p -> p.internalProductId } }
    }

    fun upsertSupplierMappings(mappings: List<SupplierProductMapping>) {
        if (mappings.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            mappings.forEach { m ->
                val id = m.id.ifBlank { "${m.supplierKey}_${m.normalizedProviderCode}" }
                val cv = ContentValues().apply {
                    put("id", id)
                    put("supplier_key", m.supplierKey)
                    put("supplier_rfc", m.supplierRfc)
                    put("supplier_name", m.supplierName)
                    put("provider_code", m.providerCode)
                    put("normalized_provider_code", m.normalizedProviderCode)
                    put("internal_product_id", m.internalProductId)
                    put("master_product_name", m.masterProductName)
                    put("confirmed_by_uid", m.confirmedByUid)
                    put("confirmed_by_name", m.confirmedByName)
                    put("active", if (m.active) 1 else 0)
                    put("organization_id", m.organizationId)
                    put("updated_at_ms", m.updatedAt?.toDate()?.time ?: System.currentTimeMillis())
                }
                db.insertWithOnConflict("supplier_mappings", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getAllSupplierMappings(): List<SupplierProductMapping> {
        val list = mutableListOf<SupplierProductMapping>()
        readableDatabase.rawQuery("SELECT * FROM supplier_mappings WHERE active = 1", null).use { c ->
            while (c.moveToNext()) {
                val updatedMs = c.getLong(c.getColumnIndexOrThrow("updated_at_ms"))
                list.add(
                    SupplierProductMapping(
                        id = c.getString(c.getColumnIndexOrThrow("id")),
                        supplierKey = c.getString(c.getColumnIndexOrThrow("supplier_key")),
                        supplierRfc = c.getStringOrNull("supplier_rfc"),
                        supplierName = c.getString(c.getColumnIndexOrThrow("supplier_name")),
                        providerCode = c.getString(c.getColumnIndexOrThrow("provider_code")),
                        normalizedProviderCode = c.getString(c.getColumnIndexOrThrow("normalized_provider_code")),
                        internalProductId = c.getString(c.getColumnIndexOrThrow("internal_product_id")),
                        masterProductName = c.getString(c.getColumnIndexOrThrow("master_product_name")),
                        confirmedByUid = c.getString(c.getColumnIndexOrThrow("confirmed_by_uid")),
                        confirmedByName = c.getString(c.getColumnIndexOrThrow("confirmed_by_name")),
                        active = c.getInt(c.getColumnIndexOrThrow("active")) == 1,
                        organizationId = c.getString(c.getColumnIndexOrThrow("organization_id")),
                        updatedAt = if (updatedMs > 0L) Timestamp(Date(updatedMs)) else null,
                    ),
                )
            }
        }
        return list
    }

    fun findSupplierMapping(
        supplierRfc: String?,
        supplierName: String,
        candidateCodes: List<String>,
    ): SupplierProductMapping? {
        val cleanRfc = supplierRfc?.trim()?.uppercase(Locale.ROOT)?.ifBlank { null }
        val cleanName = supplierName.trim().uppercase(Locale.ROOT)
        val normCodes = candidateCodes.flatMap { CodeInterpreter.buildSearchVariants(it) }.toSet()
        if (normCodes.isEmpty()) return null

        return getAllSupplierMappings().firstOrNull { m ->
            val supplierMatches = when {
                cleanRfc != null && !m.supplierRfc.isNullOrBlank() ->
                    m.supplierRfc.equals(cleanRfc, ignoreCase = true)
                cleanRfc != null && m.supplierKey.equals(cleanRfc, ignoreCase = true) -> true
                cleanName.isNotBlank() ->
                    m.supplierName.trim().uppercase(Locale.ROOT) == cleanName
                else -> false
            }
            supplierMatches && (m.normalizedProviderCode in normCodes || CodeInterpreter.normalizeForSearch(m.providerCode) in normCodes)
        }
    }

    fun upsertSupplierRules(rules: List<SupplierParsingRule>) {
        if (rules.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            rules.forEach { r ->
                val id = r.id.ifBlank { "${r.supplierRfc}_${r.templateId}" }
                val cv = ContentValues().apply {
                    put("id", id)
                    put("supplier_rfc", r.supplierRfc)
                    put("supplier_name", r.supplierName)
                    put("template_id", r.templateId)
                    put("format_version", r.formatVersion)
                    put("code_placement", r.codePlacement)
                    put("separator", r.separator)
                    put("code_regex", r.codeRegex)
                    if (r.codeColumnIndex != null) put("code_col_idx", r.codeColumnIndex) else putNull("code_col_idx")
                    if (r.quantityColumnIndex != null) put("qty_col_idx", r.quantityColumnIndex) else putNull("qty_col_idx")
                    if (r.unitColumnIndex != null) put("unit_col_idx", r.unitColumnIndex) else putNull("unit_col_idx")
                    if (r.descriptionColumnIndex != null) put("desc_col_idx", r.descriptionColumnIndex) else putNull("desc_col_idx")
                    put("header_markers_json", JSONArray(r.headerMarkers).toString())
                    put("date_format_hint", r.dateFormatHint)
                    put("folio_marker", r.folioMarker)
                    put("ignored_keywords_json", JSONArray(r.ignoredLineKeywords).toString())
                    put("layout_signature", r.layoutSignature)
                    put("active", if (r.active) 1 else 0)
                    put("prefers_xml", if (r.prefersXmlNoIdentificacion) 1 else 0)
                    put("updated_by_uid", r.updatedByUid)
                    put("updated_by_name", r.updatedByName)
                    put("organization_id", r.organizationId)
                    put("updated_at_ms", r.updatedAt?.toDate()?.time ?: System.currentTimeMillis())
                }
                db.insertWithOnConflict("supplier_parsing_rules", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getAllSupplierRules(): List<SupplierParsingRule> {
        val list = mutableListOf<SupplierParsingRule>()
        readableDatabase.rawQuery("SELECT * FROM supplier_parsing_rules ORDER BY format_version DESC", null).use { c ->
            while (c.moveToNext()) {
                val updatedMs = c.getLong(c.getColumnIndexOrThrow("updated_at_ms"))
                list.add(
                    SupplierParsingRule(
                        id = c.getString(c.getColumnIndexOrThrow("id")),
                        supplierRfc = c.getString(c.getColumnIndexOrThrow("supplier_rfc")),
                        supplierName = c.getString(c.getColumnIndexOrThrow("supplier_name")),
                        templateId = c.getString(c.getColumnIndexOrThrow("template_id")),
                        formatVersion = c.getLong(c.getColumnIndexOrThrow("format_version")),
                        codePlacement = c.getString(c.getColumnIndexOrThrow("code_placement")),
                        separator = c.getStringOrNull("separator"),
                        codeRegex = c.getStringOrNull("code_regex"),
                        codeColumnIndex = c.getLongOrNull("code_col_idx"),
                        quantityColumnIndex = c.getLongOrNull("qty_col_idx"),
                        unitColumnIndex = c.getLongOrNull("unit_col_idx"),
                        descriptionColumnIndex = c.getLongOrNull("desc_col_idx"),
                        headerMarkers = parseJsonArray(c.getString(c.getColumnIndexOrThrow("header_markers_json"))),
                        dateFormatHint = c.getStringOrNull("date_format_hint"),
                        folioMarker = c.getStringOrNull("folio_marker"),
                        ignoredLineKeywords = parseJsonArray(c.getString(c.getColumnIndexOrThrow("ignored_keywords_json"))),
                        layoutSignature = c.getStringOrNull("layout_signature"),
                        active = c.getInt(c.getColumnIndexOrThrow("active")) == 1,
                        prefersXmlNoIdentificacion = c.getInt(c.getColumnIndexOrThrow("prefers_xml")) == 1,
                        updatedByUid = c.getString(c.getColumnIndexOrThrow("updated_by_uid")),
                        updatedByName = c.getString(c.getColumnIndexOrThrow("updated_by_name")),
                        organizationId = c.getString(c.getColumnIndexOrThrow("organization_id")),
                        updatedAt = if (updatedMs > 0L) Timestamp(Date(updatedMs)) else null,
                    ),
                )
            }
        }
        return list
    }

    fun upsertBarcodeMappings(mappings: List<BarcodeMapping>) {
        if (mappings.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            mappings.forEach { b ->
                val id = b.id.ifBlank { b.barcode }
                val cv = ContentValues().apply {
                    put("id", id)
                    put("barcode", b.barcode)
                    put("barcode_format", b.barcodeFormat)
                    put("internal_code", b.internalCode)
                    put("internal_product_id", b.internalProductId)
                    put("product_description", b.productDescription)
                    put("supplier_name", b.supplierName)
                    put("supplier_rfc", b.supplierRfc)
                    put("unit_of_measure", b.unitOfMeasure)
                    put("presentation", b.presentation)
                    put("verified_by_uid", b.verifiedByUid)
                    put("verified_by_name", b.verifiedByName)
                    put("organization_id", b.organizationId)
                    put("updated_at_ms", b.updatedAt?.toDate()?.time ?: System.currentTimeMillis())
                }
                db.insertWithOnConflict("barcode_mappings", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun lookupBarcodeMapping(rawBarcode: String): BarcodeMapping? {
        val variants = CodeInterpreter.buildSearchVariants(rawBarcode)
            .plus(rawBarcode.trim())
            .filter { it.isNotBlank() }
            .distinct()
        if (variants.isEmpty()) return null
        val placeholders = variants.joinToString(",") { "?" }
        readableDatabase.rawQuery(
            "SELECT * FROM barcode_mappings WHERE barcode IN ($placeholders) LIMIT 1",
            variants.toTypedArray(),
        ).use { c ->
            if (c.moveToFirst()) {
                return c.toBarcodeMapping()
            }
        }
        return null
    }

    fun getAllBarcodeMappings(limit: Int = 300): List<BarcodeMapping> {
        val list = mutableListOf<BarcodeMapping>()
        readableDatabase.rawQuery(
            "SELECT * FROM barcode_mappings ORDER BY updated_at_ms DESC LIMIT ?",
            arrayOf(limit.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                list.add(c.toBarcodeMapping())
            }
        }
        return list
    }

    private fun android.database.Cursor.toBarcodeMapping(): BarcodeMapping {
        val updatedMs = getLong(getColumnIndexOrThrow("updated_at_ms"))
        return BarcodeMapping(
            id = getString(getColumnIndexOrThrow("id")),
            barcode = getString(getColumnIndexOrThrow("barcode")),
            barcodeFormat = getStringOrNull("barcode_format"),
            internalCode = getString(getColumnIndexOrThrow("internal_code")),
            internalProductId = getStringOrNull("internal_product_id"),
            productDescription = getString(getColumnIndexOrThrow("product_description")),
            supplierName = getStringOrNull("supplier_name"),
            supplierRfc = getStringOrNull("supplier_rfc"),
            unitOfMeasure = getStringOrNull("unit_of_measure"),
            presentation = getStringOrNull("presentation"),
            verifiedByUid = getString(getColumnIndexOrThrow("verified_by_uid")),
            verifiedByName = getString(getColumnIndexOrThrow("verified_by_name")),
            organizationId = getString(getColumnIndexOrThrow("organization_id")),
            updatedAt = if (updatedMs > 0L) Timestamp(Date(updatedMs)) else null,
        )
    }

    private fun putSyncState(db: SQLiteDatabase, key: String, valueText: String, valueLong: Long) {
        val cv = ContentValues().apply {
            put("state_key", key)
            put("value_text", valueText)
            put("value_long", valueLong)
        }
        db.insertWithOnConflict("catalog_sync_state", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun parseJsonArray(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { idx -> arr.optString(idx, "") }.filter { it.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    private fun android.database.Cursor.getStringOrNull(columnName: String): String? {
        val idx = getColumnIndexOrThrow(columnName)
        return if (isNull(idx)) null else getString(idx)
    }

    private fun android.database.Cursor.getLongOrNull(columnName: String): Long? {
        val idx = getColumnIndexOrThrow(columnName)
        return if (isNull(idx)) null else getLong(idx)
    }

    // --- V3: COLA PERSISTENTE OFFLINE (pending_sync_ops) & CACHÉ DRIVE (drive_file_cache) ---

    fun enqueuePendingSyncOp(op: PendingSyncOp) {
        val db = writableDatabase
        val normalizedOrg = op.organizationId.trim().ifBlank { com.example.domain.model.MATHERRAM_ORG_ID }
        val cleanUid = op.ownerUid.trim()
        var resolvedOp = op.copy(ownerUid = cleanUid, organizationId = normalizedOrg)
        val existingRow = db.rawQuery(
            "SELECT payload_json, owner_uid FROM pending_sync_ops WHERE operation_id = ? LIMIT 1",
            arrayOf(resolvedOp.operationId),
        ).use { c ->
            if (c.moveToFirst()) c.getString(0) to c.getString(1) else null
        }
        if (op.opType == SyncOpType.ANNOUNCEMENT_READ) {
            val existingPayload = existingRow?.first
            val existingConfirmed = existingPayload?.let { raw ->
                runCatching { org.json.JSONObject(raw).optBoolean("confirm", false) }.getOrDefault(false)
            } == true
            val incomingPayload = runCatching { org.json.JSONObject(resolvedOp.payloadJson) }.getOrNull()
            val incomingConfirmed = incomingPayload?.optBoolean("confirm", false) == true
            if (existingConfirmed && !incomingConfirmed && incomingPayload != null) {
                incomingPayload.put("confirm", true)
                incomingPayload.optJSONObject("rpcParams")?.put("p_confirm", true)
                resolvedOp = resolvedOp.copy(payloadJson = incomingPayload.toString())
            }
        } else if (existingRow != null && resolvedOp.opType != SyncOpType.RETRY_DRIVE_DELETIONS) {
            // Mantiene el payload original inmutable para evitar drift de hashes/timestamps en reintentos.
            val existingUid = existingRow.second.orEmpty()
            val preservedPayload = existingRow.first.ifBlank { resolvedOp.payloadJson }
            resolvedOp = resolvedOp.copy(
                payloadJson = preservedPayload,
                ownerUid = cleanUid.ifBlank { existingUid },
            )
        }
        val cv = ContentValues().apply {
            put("operation_id", resolvedOp.operationId)
            put("invoice_id", resolvedOp.invoiceId)
            put("item_id", resolvedOp.itemId)
            put("op_type", resolvedOp.opType.name)
            put("payload_json", resolvedOp.payloadJson)
            put("status", resolvedOp.status.name)
            put("retry_count", resolvedOp.retryCount)
            put("last_error", resolvedOp.lastError)
            put("next_retry_at_ms", resolvedOp.nextRetryAtMs)
            put("created_at_ms", resolvedOp.createdAtMs)
            put("owner_uid", resolvedOp.ownerUid)
            put("organization_id", resolvedOp.organizationId)
            put("depends_on_op_id", resolvedOp.dependsOnOpId)
            put("error_category", resolvedOp.errorCategory)
            put("failure_reason_code", resolvedOp.failureReasonCode)
        }
        db.insertWithOnConflict("pending_sync_ops", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        refreshPendingSyncFlows()
    }

    /**
     * Encola una operación de eliminación evitando duplicados activos por factura y propietario.
     * Retorna el `operationId` activo (nuevo o ya existente).
     */
    fun enqueueDeletionSyncOp(op: PendingSyncOp): String {
        require(op.opType.isDeletionOp) { "enqueueDeletionSyncOp solo admite operaciones de eliminación." }
        val db = writableDatabase
        val normalizedOrg = op.organizationId.trim().ifBlank { com.example.domain.model.MATHERRAM_ORG_ID }
        val cleanUid = op.ownerUid.trim()
        val scopedOpId = if (op.opType == SyncOpType.RETRY_DRIVE_DELETIONS && cleanUid.isNotBlank() && op.operationId == "retry_drive_deletions") {
            "retry_drive_deletions_$cleanUid"
        } else {
            op.operationId
        }
        val existingOpId: String? = when (op.opType) {
            SyncOpType.RETRY_DRIVE_DELETIONS -> {
                db.rawQuery(
                    "SELECT operation_id FROM pending_sync_ops WHERE op_type = ? AND owner_uid = ? AND organization_id = ? LIMIT 1",
                    arrayOf(SyncOpType.RETRY_DRIVE_DELETIONS.name, cleanUid, normalizedOrg),
                ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
            }
            SyncOpType.DELETE_UNSTARTED_INVOICE, SyncOpType.DELETE_RECEPTION -> {
                db.rawQuery(
                    "SELECT operation_id FROM pending_sync_ops WHERE invoice_id = ? AND owner_uid = ? AND organization_id = ? AND op_type IN (?, ?) LIMIT 1",
                    arrayOf(
                        op.invoiceId,
                        cleanUid,
                        normalizedOrg,
                        SyncOpType.DELETE_UNSTARTED_INVOICE.name,
                        SyncOpType.DELETE_RECEPTION.name,
                    ),
                ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
            }
            else -> null
        }

        if (!existingOpId.isNullOrBlank()) {
            if (!op.lastError.isNullOrBlank()) {
                db.execSQL(
                    "UPDATE pending_sync_ops SET last_error = ?, next_retry_at_ms = ? WHERE operation_id = ?",
                    arrayOf<Any>(op.lastError.take(240), op.nextRetryAtMs, existingOpId),
                )
                refreshPendingSyncFlows()
            }
            return existingOpId
        }

        // Si la factura se va a eliminar, descartamos cargas/movimientos pendientes previos de esa misma factura
        // y limpiamos solo las fotos locales no referenciadas por otras operaciones.
        if (op.opType != SyncOpType.RETRY_DRIVE_DELETIONS && op.invoiceId.isNotBlank()) {
            val candidatePaths = mutableListOf<String>()
            db.rawQuery(
                "SELECT payload_json FROM pending_sync_ops WHERE invoice_id = ? AND op_type = ?",
                arrayOf(op.invoiceId, SyncOpType.UPLOAD_EVIDENCE_PHOTO.name),
            ).use { c ->
                while (c.moveToNext()) {
                    extractLocalFilePath(c.getString(0))?.let { candidatePaths.add(it) }
                }
            }
            db.delete(
                "pending_sync_ops",
                "invoice_id = ? AND op_type IN (?, ?, ?)",
                arrayOf(
                    op.invoiceId,
                    SyncOpType.RECORD_MOVEMENT.name,
                    SyncOpType.FINALIZE_SHORTAGE.name,
                    SyncOpType.UPLOAD_EVIDENCE_PHOTO.name,
                ),
            )
            candidatePaths.distinct().forEach { path -> deleteLocalFileIfUnreferenced(db, path) }
        }

        val cv = ContentValues().apply {
            put("operation_id", scopedOpId)
            put("invoice_id", op.invoiceId)
            put("item_id", op.itemId)
            put("op_type", op.opType.name)
            put("payload_json", op.payloadJson)
            put("status", op.status.name)
            put("retry_count", op.retryCount)
            put("last_error", op.lastError)
            put("next_retry_at_ms", op.nextRetryAtMs)
            put("created_at_ms", op.createdAtMs)
            put("owner_uid", cleanUid)
            put("organization_id", normalizedOrg)
            put("depends_on_op_id", op.dependsOnOpId)
            put("error_category", op.errorCategory)
            put("failure_reason_code", op.failureReasonCode)
        }
        db.insertWithOnConflict("pending_sync_ops", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        refreshPendingSyncFlows()
        return scopedOpId
    }

    fun getPendingDeletionOps(
        ownerUid: String? = activeOwnerUidScope,
        organizationId: String? = if (ownerUid != null) activeOrgIdScope else null,
    ): List<PendingSyncOp> {
        if (ownerUid != null && ownerUid.isBlank()) return emptyList()
        val list = mutableListOf<PendingSyncOp>()
        val whereParts = mutableListOf("op_type IN (?, ?, ?)")
        val args = mutableListOf(
            SyncOpType.DELETE_UNSTARTED_INVOICE.name,
            SyncOpType.DELETE_RECEPTION.name,
            SyncOpType.RETRY_DRIVE_DELETIONS.name,
        )
        if (!ownerUid.isNullOrBlank()) {
            whereParts.add("owner_uid = ?")
            args.add(ownerUid.trim())
        }
        if (!organizationId.isNullOrBlank()) {
            whereParts.add("organization_id = ?")
            args.add(organizationId.trim())
        }
        readableDatabase.rawQuery(
            "SELECT * FROM pending_sync_ops WHERE ${whereParts.joinToString(" AND ")} ORDER BY created_at_ms ASC",
            args.toTypedArray(),
        ).use { c ->
            while (c.moveToNext()) {
                list.add(c.toPendingSyncOp())
            }
        }
        return list
    }

    fun isDeletionQueuedForInvoice(
        invoiceId: String,
        ownerUid: String? = activeOwnerUidScope,
        organizationId: String? = if (ownerUid != null) activeOrgIdScope else null,
    ): Boolean {
        if (invoiceId.isBlank()) return false
        if (ownerUid != null && ownerUid.isBlank()) return false
        val whereParts = mutableListOf("invoice_id = ?", "op_type IN (?, ?)")
        val args = mutableListOf(
            invoiceId,
            SyncOpType.DELETE_UNSTARTED_INVOICE.name,
            SyncOpType.DELETE_RECEPTION.name,
        )
        if (!ownerUid.isNullOrBlank()) {
            whereParts.add("owner_uid = ?")
            args.add(ownerUid.trim())
        }
        if (!organizationId.isNullOrBlank()) {
            whereParts.add("organization_id = ?")
            args.add(organizationId.trim())
        }
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM pending_sync_ops WHERE ${whereParts.joinToString(" AND ")}",
            args.toTypedArray(),
        ).use { c ->
            return c.moveToFirst() && c.getInt(0) > 0
        }
    }

    fun getPendingSyncOps(
        limit: Int = 50,
        offset: Int = 0,
        ownerUid: String? = activeOwnerUidScope,
        organizationId: String? = if (ownerUid != null) activeOrgIdScope else null,
    ): List<PendingSyncOp> {
        if (ownerUid != null && ownerUid.isBlank()) return emptyList()
        val list = mutableListOf<PendingSyncOp>()
        val whereParts = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (!ownerUid.isNullOrBlank()) {
            whereParts.add("owner_uid = ?")
            args.add(ownerUid.trim())
        }
        if (!organizationId.isNullOrBlank()) {
            whereParts.add("organization_id = ?")
            args.add(organizationId.trim())
        }
        val whereSql = if (whereParts.isEmpty()) "" else "WHERE ${whereParts.joinToString(" AND ")}"
        args.add(limit.coerceAtLeast(1).toString())
        args.add(offset.coerceAtLeast(0).toString())
        readableDatabase.rawQuery(
            "SELECT * FROM pending_sync_ops $whereSql ORDER BY created_at_ms ASC LIMIT ? OFFSET ?",
            args.toTypedArray(),
        ).use { c ->
            while (c.moveToNext()) {
                list.add(c.toPendingSyncOp())
            }
        }
        return list
    }

    fun getAllPendingSyncOpsForUser(
        ownerUid: String,
        organizationId: String = com.example.domain.model.MATHERRAM_ORG_ID,
    ): List<PendingSyncOp> {
        if (ownerUid.isBlank()) return emptyList()
        val list = mutableListOf<PendingSyncOp>()
        val cleanOrg = organizationId.ifBlank { com.example.domain.model.MATHERRAM_ORG_ID }
        readableDatabase.rawQuery(
            "SELECT * FROM pending_sync_ops WHERE owner_uid = ? AND organization_id = ? ORDER BY created_at_ms ASC",
            arrayOf(ownerUid.trim(), cleanOrg),
        ).use { c ->
            while (c.moveToNext()) {
                list.add(c.toPendingSyncOp())
            }
        }
        return list
    }

    fun getAllPendingSyncOpsForOwner(ownerUid: String): List<PendingSyncOp> {
        if (ownerUid.isBlank()) return emptyList()
        val list = mutableListOf<PendingSyncOp>()
        readableDatabase.rawQuery(
            "SELECT * FROM pending_sync_ops WHERE owner_uid = ? ORDER BY created_at_ms ASC",
            arrayOf(ownerUid.trim()),
        ).use { c ->
            while (c.moveToNext()) {
                list.add(c.toPendingSyncOp())
            }
        }
        return list
    }

    fun getPermanentFailedSyncOps(
        ownerUid: String? = activeOwnerUidScope,
        organizationId: String? = if (ownerUid != null) activeOrgIdScope else null,
    ): List<PendingSyncOp> {
        if (ownerUid != null && ownerUid.isBlank()) return emptyList()
        val list = mutableListOf<PendingSyncOp>()
        val whereParts = mutableListOf("failure_reason_code IS NOT NULL", "failure_reason_code <> ''")
        val args = mutableListOf<String>()
        if (!ownerUid.isNullOrBlank()) {
            whereParts.add("owner_uid = ?")
            args.add(ownerUid.trim())
        }
        if (!organizationId.isNullOrBlank()) {
            whereParts.add("organization_id = ?")
            args.add(organizationId.trim())
        }
        readableDatabase.rawQuery(
            "SELECT * FROM pending_sync_ops WHERE ${whereParts.joinToString(" AND ")} ORDER BY created_at_ms DESC",
            if (args.isEmpty()) null else args.toTypedArray(),
        ).use { c ->
            while (c.moveToNext()) {
                list.add(c.toPendingSyncOp())
            }
        }
        return list
    }

    fun getConflictSyncOps(
        ownerUid: String? = activeOwnerUidScope,
        organizationId: String? = if (ownerUid != null) activeOrgIdScope else null,
    ): List<PendingSyncOp> {
        if (ownerUid != null && ownerUid.isBlank()) return emptyList()
        val list = mutableListOf<PendingSyncOp>()
        val whereParts = mutableListOf("status = 'CONFLICT'")
        val args = mutableListOf<String>()
        if (!ownerUid.isNullOrBlank()) {
            whereParts.add("owner_uid = ?")
            args.add(ownerUid.trim())
        }
        if (!organizationId.isNullOrBlank()) {
            whereParts.add("organization_id = ?")
            args.add(organizationId.trim())
        }
        readableDatabase.rawQuery(
            "SELECT * FROM pending_sync_ops WHERE ${whereParts.joinToString(" AND ")} ORDER BY created_at_ms DESC",
            if (args.isEmpty()) null else args.toTypedArray(),
        ).use { c ->
            while (c.moveToNext()) {
                list.add(c.toPendingSyncOp())
            }
        }
        return list
    }

    fun getLegacyUnownedSyncOps(
        organizationId: String = com.example.domain.model.MATHERRAM_ORG_ID,
    ): List<PendingSyncOp> {
        val list = mutableListOf<PendingSyncOp>()
        val cleanOrg = organizationId.ifBlank { com.example.domain.model.MATHERRAM_ORG_ID }
        readableDatabase.rawQuery(
            "SELECT * FROM pending_sync_ops WHERE (owner_uid IS NULL OR TRIM(owner_uid) = '') AND organization_id = ? ORDER BY created_at_ms ASC",
            arrayOf(cleanOrg),
        ).use { c ->
            while (c.moveToNext()) {
                list.add(c.toPendingSyncOp())
            }
        }
        return list
    }

    fun claimLegacySyncOpToUser(
        operationId: String,
        targetUid: String,
        targetOrgId: String = com.example.domain.model.MATHERRAM_ORG_ID,
    ): Boolean {
        if (operationId.isBlank() || targetUid.isBlank()) return false
        val cv = ContentValues().apply {
            put("owner_uid", targetUid.trim())
            put("organization_id", targetOrgId.ifBlank { com.example.domain.model.MATHERRAM_ORG_ID })
            put("status", SyncOpStatus.PENDING.name)
            put("next_retry_at_ms", 0L)
        }
        val updated = writableDatabase.update(
            "pending_sync_ops",
            cv,
            "operation_id = ? AND (owner_uid IS NULL OR TRIM(owner_uid) = '')",
            arrayOf(operationId),
        ) > 0
        if (updated) refreshPendingSyncFlows()
        return updated
    }

    fun discardLegacySyncOp(operationId: String): Boolean {
        if (operationId.isBlank()) return false
        val db = writableDatabase
        val localPath = db.rawQuery(
            "SELECT payload_json FROM pending_sync_ops WHERE operation_id = ? AND (owner_uid IS NULL OR TRIM(owner_uid) = '') LIMIT 1",
            arrayOf(operationId),
        ).use { c -> if (c.moveToFirst()) extractLocalFilePath(c.getString(0)) else null }
        val deleted = db.delete(
            "pending_sync_ops",
            "operation_id = ? AND (owner_uid IS NULL OR TRIM(owner_uid) = '')",
            arrayOf(operationId),
        ) > 0
        if (deleted) {
            if (!localPath.isNullOrBlank()) {
                deleteLocalFileIfUnreferenced(db, localPath)
            }
            refreshPendingSyncFlows()
        }
        return deleted
    }

    fun isSyncOpStillPending(operationId: String): Boolean {
        if (operationId.isBlank()) return false
        readableDatabase.rawQuery(
            "SELECT 1 FROM pending_sync_ops WHERE operation_id = ? LIMIT 1",
            arrayOf(operationId),
        ).use { c ->
            return c.moveToFirst()
        }
    }

    fun updatePendingTaskExpectedVersion(
        parentOrAssignmentId: String,
        confirmedVersion: Int,
        assignmentId: String? = null,
    ) {
        if (parentOrAssignmentId.isBlank() || confirmedVersion <= 0) return
        val db = writableDatabase
        val targetOps = mutableListOf<PendingSyncOp>()
        db.rawQuery(
            "SELECT * FROM pending_sync_ops WHERE op_type = ? AND status IN ('PENDING', 'FAILED') AND (depends_on_op_id = ? OR item_id = ?)",
            arrayOf(SyncOpType.TASK_SUBMIT.name, parentOrAssignmentId, assignmentId ?: parentOrAssignmentId),
        ).use { c ->
            while (c.moveToNext()) targetOps.add(c.toPendingSyncOp())
        }
        targetOps.forEach { op ->
            runCatching {
                val obj = org.json.JSONObject(op.payloadJson)
                obj.put("p_expected_version", confirmedVersion)
                val cv = ContentValues().apply {
                    put("payload_json", obj.toString())
                    put("status", SyncOpStatus.PENDING.name)
                    put("next_retry_at_ms", 0L)
                }
                db.update("pending_sync_ops", cv, "operation_id = ?", arrayOf(op.operationId))
            }
        }
        if (targetOps.isNotEmpty()) refreshPendingSyncFlows()
    }

    fun getSyncOpById(operationId: String): PendingSyncOp? {
        if (operationId.isBlank()) return null
        readableDatabase.rawQuery(
            "SELECT * FROM pending_sync_ops WHERE operation_id = ? LIMIT 1",
            arrayOf(operationId),
        ).use { c ->
            return if (c.moveToFirst()) c.toPendingSyncOp() else null
        }
    }

    fun attachUploadedEvidenceToPendingMovement(
        movementOperationId: String,
        photoId: String,
        storagePath: String,
        driveFileRowId: String,
        sha256: String,
        byteSize: Long,
        warehouseId: String,
        storedQuantity: Long,
    ): Boolean {
        if (movementOperationId.isBlank()) return false
        val db = writableDatabase
        val existingRaw = db.rawQuery(
            "SELECT payload_json FROM pending_sync_ops WHERE operation_id = ? AND op_type = ? LIMIT 1",
            arrayOf(movementOperationId, SyncOpType.RECORD_MOVEMENT.name),
        ).use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: return false

        return runCatching {
            val payload = org.json.JSONObject(existingRaw)
            val evidenceArr = payload.optJSONArray("p_evidence_photos_payload")
                ?: payload.optJSONArray("_evidencePhotos")
                ?: JSONArray()
            var updated = false
            for (i in 0 until evidenceArr.length()) {
                val obj = evidenceArr.optJSONObject(i) ?: continue
                if (obj.optString("photo_id", obj.optString("photoId")) == photoId) {
                    obj.put("storage_path", storagePath)
                    obj.put("storagePath", storagePath)
                    obj.put("drive_file_id", driveFileRowId)
                    obj.put("driveFileRowId", driveFileRowId)
                    if (sha256.isNotBlank()) {
                        obj.put("sha256_hash", sha256)
                        obj.put("sha256Hash", sha256)
                    }
                    if (byteSize > 0L) {
                        obj.put("compressed_bytes", byteSize)
                        obj.put("compressedBytes", byteSize)
                    }
                    updated = true
                }
            }
            if (!updated) {
                evidenceArr.put(
                    org.json.JSONObject().apply {
                        put("id", photoId)
                        put("photo_id", photoId)
                        put("warehouse_id", warehouseId)
                        put("stored_quantity", storedQuantity)
                        put("storage_path", storagePath)
                        put("drive_file_id", driveFileRowId)
                        put("sha256_hash", sha256)
                        put("compressed_bytes", byteSize)
                    },
                )
            }
            payload.put("p_evidence_photos_payload", evidenceArr)
            val allocs = payload.optJSONArray("p_allocations")
            if (allocs != null) {
                for (i in 0 until allocs.length()) {
                    val a = allocs.optJSONObject(i) ?: continue
                    if (a.optString("evidencePhotoId", a.optString("evidence_photo_id")) == photoId) {
                        a.put("evidenceStoragePath", storagePath)
                    }
                }
            }
            val cv = ContentValues().apply { put("payload_json", payload.toString()) }
            db.update("pending_sync_ops", cv, "operation_id = ?", arrayOf(movementOperationId)) > 0
        }.getOrDefault(false)
    }

    private fun android.database.Cursor.toPendingSyncOp(): PendingSyncOp =
        PendingSyncOp(
            operationId = getString(getColumnIndexOrThrow("operation_id")),
            invoiceId = getString(getColumnIndexOrThrow("invoice_id")),
            itemId = getString(getColumnIndexOrThrow("item_id")),
            opType = runCatching {
                SyncOpType.valueOf(getString(getColumnIndexOrThrow("op_type")))
            }.getOrDefault(SyncOpType.UNKNOWN),
            payloadJson = getString(getColumnIndexOrThrow("payload_json")),
            status = runCatching {
                SyncOpStatus.valueOf(getString(getColumnIndexOrThrow("status")))
            }.getOrDefault(SyncOpStatus.PENDING),
            retryCount = getInt(getColumnIndexOrThrow("retry_count")),
            lastError = getStringOrNull("last_error"),
            nextRetryAtMs = getLong(getColumnIndexOrThrow("next_retry_at_ms")),
            createdAtMs = getLong(getColumnIndexOrThrow("created_at_ms")),
            ownerUid = runCatching { getStringOrNull("owner_uid").orEmpty() }.getOrDefault(""),
            organizationId = runCatching {
                getStringOrNull("organization_id").orEmpty().ifBlank { com.example.domain.model.MATHERRAM_ORG_ID }
            }.getOrDefault(com.example.domain.model.MATHERRAM_ORG_ID),
            dependsOnOpId = runCatching { getStringOrNull("depends_on_op_id") }.getOrNull(),
            errorCategory = runCatching { getStringOrNull("error_category") }.getOrNull(),
            failureReasonCode = runCatching { getStringOrNull("failure_reason_code") }.getOrNull(),
        )

    fun getPendingSyncCountForInvoice(
        invoiceId: String,
        ownerUid: String? = activeOwnerUidScope,
        organizationId: String? = if (ownerUid != null) activeOrgIdScope else null,
    ): Int {
        if (invoiceId.isBlank()) return 0
        if (ownerUid != null && ownerUid.isBlank()) return 0
        val whereParts = mutableListOf("invoice_id = ?")
        val args = mutableListOf(invoiceId)
        if (!ownerUid.isNullOrBlank()) {
            whereParts.add("owner_uid = ?")
            args.add(ownerUid.trim())
        }
        if (!organizationId.isNullOrBlank()) {
            whereParts.add("organization_id = ?")
            args.add(organizationId.trim())
        }
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM pending_sync_ops WHERE ${whereParts.joinToString(" AND ")}",
            args.toTypedArray(),
        ).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun getTotalPendingSyncCount(
        ownerUid: String? = activeOwnerUidScope,
        organizationId: String? = if (ownerUid != null) activeOrgIdScope else null,
    ): Int {
        val whereParts = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (ownerUid != null) {
            if (ownerUid.isBlank()) {
                _totalPendingSyncOps.value = 0
                _pendingDeletionOps.value = emptyList()
                _conflictSyncOps.value = emptyList()
                _legacyUnownedSyncOps.value = getLegacyUnownedSyncOps(activeOrgIdScope)
                return 0
            }
            whereParts.add("owner_uid = ?")
            args.add(ownerUid.trim())
        }
        if (!organizationId.isNullOrBlank()) {
            whereParts.add("organization_id = ?")
            args.add(organizationId.trim())
        }
        val whereSql = if (whereParts.isEmpty()) "" else "WHERE ${whereParts.joinToString(" AND ")}"
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM pending_sync_ops $whereSql",
            if (args.isEmpty()) null else args.toTypedArray(),
        ).use { c ->
            val count = if (c.moveToFirst()) c.getInt(0) else 0
            _totalPendingSyncOps.value = count
            _pendingDeletionOps.value = getPendingDeletionOps(ownerUid, organizationId)
            _conflictSyncOps.value = getConflictSyncOps(ownerUid, organizationId)
            _legacyUnownedSyncOps.value = getLegacyUnownedSyncOps(organizationId ?: activeOrgIdScope)
            return count
        }
    }

    private fun refreshPendingSyncFlows() {
        getTotalPendingSyncCount(activeOwnerUidScope, if (activeOwnerUidScope != null) activeOrgIdScope else null)
    }

    fun markPendingSyncInFlight(operationId: String) {
        writableDatabase.execSQL(
            "UPDATE pending_sync_ops SET status = 'IN_FLIGHT' WHERE operation_id = ? AND status <> 'CONFLICT'",
            arrayOf<Any>(operationId),
        )
        refreshPendingSyncFlows()
    }

    fun resetRetryTimestampsForImmediateRetry(
        ownerUid: String? = activeOwnerUidScope,
        organizationId: String? = if (ownerUid != null) activeOrgIdScope else null,
    ) {
        if (ownerUid != null && ownerUid.isBlank()) return
        val whereParts = mutableListOf("status <> 'CONFLICT'", "op_type IN (?, ?, ?)")
        val args = mutableListOf<Any>(
            SyncOpType.DELETE_UNSTARTED_INVOICE.name,
            SyncOpType.DELETE_RECEPTION.name,
            SyncOpType.RETRY_DRIVE_DELETIONS.name,
        )
        if (!ownerUid.isNullOrBlank()) {
            whereParts.add("owner_uid = ?")
            args.add(ownerUid.trim())
        }
        if (!organizationId.isNullOrBlank()) {
            whereParts.add("organization_id = ?")
            args.add(organizationId.trim())
        }
        writableDatabase.execSQL(
            "UPDATE pending_sync_ops SET next_retry_at_ms = 0 WHERE ${whereParts.joinToString(" AND ")}",
            args.toTypedArray(),
        )
        refreshPendingSyncFlows()
    }

    fun markPendingSyncSuccess(operationId: String) {
        writableDatabase.delete("pending_sync_ops", "operation_id = ?", arrayOf(operationId))
        refreshPendingSyncFlows()
    }

    fun markPendingSyncRetry(operationId: String, error: String, nextRetryAtMs: Long) {
        writableDatabase.execSQL(
            "UPDATE pending_sync_ops SET status = 'FAILED', retry_count = retry_count + 1, last_error = ?, next_retry_at_ms = ? WHERE operation_id = ? AND status <> 'CONFLICT'",
            arrayOf<Any>(error.take(240), nextRetryAtMs, operationId),
        )
        refreshPendingSyncFlows()
    }

    fun markPendingSyncConflict(
        operationId: String,
        reasonCode: String,
        error: String,
    ) {
        writableDatabase.execSQL(
            "UPDATE pending_sync_ops SET status = 'CONFLICT', error_category = 'CONFLICT', failure_reason_code = ?, last_error = ?, next_retry_at_ms = ? WHERE operation_id = ?",
            arrayOf<Any>(reasonCode.take(64), error.take(240), Long.MAX_VALUE / 4, operationId),
        )
        refreshPendingSyncFlows()
    }

    fun requeueConflictSyncOp(operationId: String) {
        writableDatabase.execSQL(
            "UPDATE pending_sync_ops SET status = 'PENDING', error_category = NULL, failure_reason_code = NULL, last_error = NULL, retry_count = 0, next_retry_at_ms = 0 WHERE operation_id = ?",
            arrayOf<Any>(operationId),
        )
        refreshPendingSyncFlows()
    }

    fun discardConflictSyncOp(operationId: String) {
        writableDatabase.delete("pending_sync_ops", "operation_id = ?", arrayOf(operationId))
        refreshPendingSyncFlows()
    }

    fun markPendingSyncPermanentFailure(
        operationId: String,
        category: String,
        reasonCode: String,
        error: String,
    ) {
        writableDatabase.execSQL(
            "UPDATE pending_sync_ops SET status = 'FAILED', error_category = ?, failure_reason_code = ?, last_error = ?, next_retry_at_ms = ? WHERE operation_id = ?",
            arrayOf<Any>(category.take(64), reasonCode.take(64), error.take(240), Long.MAX_VALUE / 4, operationId),
        )
        refreshPendingSyncFlows()
    }

    fun putDriveFileCache(
        fileKey: String,
        driveFileId: String,
        sha256: String,
        localPath: String,
        mimeType: String,
        byteSize: Long,
        maxCacheBytes: Long = 120L * 1024L * 1024L,
    ) {
        val cv = ContentValues().apply {
            put("file_key", fileKey)
            put("drive_file_id", driveFileId)
            put("sha256", sha256)
            put("local_path", localPath)
            put("mime_type", mimeType)
            put("byte_size", byteSize)
            put("last_accessed_ms", System.currentTimeMillis())
        }
        val db = writableDatabase
        db.insertWithOnConflict("drive_file_cache", null, cv, SQLiteDatabase.CONFLICT_REPLACE)

        // Evicción LRU controlada si supera maxCacheBytes
        var total = 0L
        db.rawQuery("SELECT COALESCE(SUM(byte_size), 0) FROM drive_file_cache", null).use { c ->
            if (c.moveToFirst()) total = c.getLong(0)
        }
        if (total > maxCacheBytes) {
            val protectedPaths = collectReferencedPendingFilePaths(db)
            val victims = mutableListOf<Triple<String, String, Long>>()
            db.rawQuery("SELECT file_key, local_path, byte_size FROM drive_file_cache ORDER BY last_accessed_ms ASC", null).use { c ->
                while (c.moveToNext() && total > maxCacheBytes) {
                    val fk = c.getString(0)
                    val lp = c.getString(1)
                    val bs = c.getLong(2)
                    val canonical = runCatching { File(lp).canonicalPath }.getOrDefault(lp)
                    if (lp in protectedPaths || canonical in protectedPaths) {
                        continue
                    }
                    victims.add(Triple(fk, lp, bs))
                    total -= bs
                }
            }
            victims.forEach { (fk, lp, _) ->
                db.delete("drive_file_cache", "file_key = ?", arrayOf(fk))
                deleteLocalFileIfUnreferenced(db, lp)
            }
        }
    }

    fun getDriveFileCache(keyOrSha: String): CachedDriveFile? {
        if (keyOrSha.isBlank()) return null
        readableDatabase.rawQuery(
            "SELECT * FROM drive_file_cache WHERE file_key = ? OR drive_file_id = ? OR (sha256 <> '' AND sha256 = ?) LIMIT 1",
            arrayOf(keyOrSha, keyOrSha, keyOrSha),
        ).use { c ->
            if (!c.moveToFirst()) return null
            val entry = CachedDriveFile(
                fileKey = c.getString(c.getColumnIndexOrThrow("file_key")),
                driveFileId = c.getString(c.getColumnIndexOrThrow("drive_file_id")),
                sha256 = c.getString(c.getColumnIndexOrThrow("sha256")),
                localPath = c.getString(c.getColumnIndexOrThrow("local_path")),
                mimeType = c.getString(c.getColumnIndexOrThrow("mime_type")),
                byteSize = c.getLong(c.getColumnIndexOrThrow("byte_size")),
                lastAccessedMs = c.getLong(c.getColumnIndexOrThrow("last_accessed_ms")),
            )
            if (!File(entry.localPath).exists()) {
                writableDatabase.delete("drive_file_cache", "file_key = ?", arrayOf(entry.fileKey))
                return null
            }
            writableDatabase.execSQL(
                "UPDATE drive_file_cache SET last_accessed_ms = ? WHERE file_key = ?",
                arrayOf<Any>(System.currentTimeMillis(), entry.fileKey),
            )
            return entry
        }
    }

    fun clearInvoiceLocalArtifacts(invoiceId: String, storagePaths: List<String> = emptyList()) {
        val db = writableDatabase
        if (invoiceId.isNotBlank()) {
            val candidatePaths = mutableListOf<String>()
            db.rawQuery(
                "SELECT payload_json FROM pending_sync_ops WHERE invoice_id = ? AND op_type IN (?, ?)",
                arrayOf(invoiceId, SyncOpType.UPLOAD_EVIDENCE_PHOTO.name, SyncOpType.TASK_UPLOAD_EVIDENCE.name),
            ).use { c ->
                while (c.moveToNext()) {
                    extractLocalFilePath(c.getString(0))?.let { candidatePaths.add(it) }
                }
            }
            db.delete("pending_sync_ops", "invoice_id = ?", arrayOf(invoiceId))
            candidatePaths.distinct().forEach { path -> deleteLocalFileIfUnreferenced(db, path) }
            refreshPendingSyncFlows()
        }
        storagePaths.filter { it.isNotBlank() }.forEach { path ->
            val rowsToDelete = mutableListOf<Pair<String, String>>()
            db.rawQuery(
                "SELECT file_key, local_path FROM drive_file_cache WHERE file_key = ? OR drive_file_id = ?",
                arrayOf(path, path.removePrefix("drive://").substringBefore("/")),
            ).use { c ->
                while (c.moveToNext()) {
                    rowsToDelete.add(c.getString(0) to c.getString(1))
                }
            }
            rowsToDelete.forEach { (fk, lp) ->
                db.delete("drive_file_cache", "file_key = ?", arrayOf(fk))
                deleteLocalFileIfUnreferenced(db, lp)
            }
        }
    }

    fun getLocalStorageDiagnostics(): LocalStorageStats {
        val dbPath = appContext.getDatabasePath(databaseName ?: CACHE_DB_NAME)
        val dbWal = File("${dbPath.absolutePath}-wal")
        val sqliteBytes = (if (dbPath.exists()) dbPath.length() else 0L) +
            (if (dbWal.exists()) dbWal.length() else 0L)

        var driveCacheBytes = 0L
        readableDatabase.rawQuery("SELECT COALESCE(SUM(byte_size), 0) FROM drive_file_cache", null).use { c ->
            if (c.moveToFirst()) driveCacheBytes = c.getLong(0)
        }
        val manifest = getManifestSyncState()
        return LocalStorageStats(
            sqliteDbBytes = sqliteBytes,
            driveCacheBytes = driveCacheBytes,
            pendingSyncOpsCount = getTotalPendingSyncCount(),
            localProductCount = getProductCount(),
            lastCatalogSyncMs = manifest.lastSyncMs,
            catalogVersion = manifest.manifestVersion,
        )
    }

    // --- V4: CACHÉ LOCAL DE TAREAS, COMUNICADOS Y BADGES INTERNOS ---

    fun saveTasksPageCache(
        itemsArray: JSONArray,
        organizationId: String,
        replaceExistingForOrg: Boolean = false,
    ) {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            if (replaceExistingForOrg) {
                db.delete("tasks_cache", "organization_id = ?", arrayOf(organizationId))
            }
            for (i in 0 until itemsArray.length()) {
                val obj = itemsArray.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").trim()
                if (id.isBlank()) continue
                val cv = ContentValues().apply {
                    put("task_id", id)
                    put("organization_id", obj.optString("organization_id", organizationId))
                    put("status", obj.optString("status", "ACTIVE"))
                    put("due_at_iso", obj.optString("due_at", "").takeIf { it.isNotBlank() && it != "null" })
                    put("updated_at_iso", obj.optString("updated_at", ""))
                    put("raw_json", obj.toString())
                    put("cached_at_ms", now)
                }
                db.insertWithOnConflict("tasks_cache", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getCachedTasks(
        organizationId: String,
        limit: Int = 60,
        offset: Int = 0,
        userId: String? = activeOwnerUidScope,
    ): List<com.example.domain.model.TaskItem> {
        val rawItems = mutableListOf<com.example.domain.model.TaskItem>()
        readableDatabase.rawQuery(
            """
            SELECT raw_json FROM tasks_cache
            WHERE organization_id = ?
            ORDER BY CASE WHEN status = 'ACTIVE' THEN 0 ELSE 1 END,
                     COALESCE(due_at_iso, '9999') ASC,
                     updated_at_iso DESC
            LIMIT ? OFFSET ?
            """.trimIndent(),
            arrayOf(organizationId, limit.toString(), offset.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val raw = c.getString(0)
                runCatching {
                    val obj = org.json.JSONObject(raw)
                    with(com.example.data.remote.TasksAnnouncementsMappers) {
                        rawItems.add(obj.toTaskItem())
                    }
                }
            }
        }
        val scopedOps = if (!userId.isNullOrBlank()) {
            getAllPendingSyncOpsForUser(userId, organizationId)
        } else {
            emptyList()
        }
        val pendingOps = scopedOps.filter { it.opType.isTaskOrAnnouncementOp }
        if (pendingOps.isEmpty()) return rawItems

        val opsByAssignment = pendingOps.groupBy { it.itemId }
        return rawItems.map { task ->
            val updatedAssignments = task.assignments.map { asg ->
                val ops = opsByAssignment[asg.id].orEmpty()
                if (ops.isEmpty()) {
                    asg
                } else {
                    val hasError = ops.any { it.status == SyncOpStatus.FAILED && !it.lastError.isNullOrBlank() }
                    val lastErr = ops.lastOrNull { !it.lastError.isNullOrBlank() }?.lastError
                    var targetStatus = asg.status
                    var extraComment = asg.employeeComment
                    val extraEvidences = asg.evidences.toMutableList()
                    ops.forEach { op ->
                        val p = runCatching { org.json.JSONObject(op.payloadJson) }.getOrNull()
                        when (op.opType) {
                            SyncOpType.TASK_START -> {
                                if (targetStatus == com.example.domain.model.TaskAssignmentStatus.PENDING ||
                                    targetStatus == com.example.domain.model.TaskAssignmentStatus.CORRECTION_REQUESTED
                                ) {
                                    targetStatus = com.example.domain.model.TaskAssignmentStatus.IN_PROGRESS
                                }
                                p?.optString("p_comment", "")?.ifBlank { p.optString("comment", "") }
                                    ?.takeIf { it.isNotBlank() && it != "null" }?.let { extraComment = it }
                            }
                            SyncOpType.TASK_SUBMIT -> {
                                targetStatus = com.example.domain.model.TaskAssignmentStatus.SUBMITTED
                                p?.optString("p_comment", "")?.ifBlank { p.optString("comment", "") }
                                    ?.takeIf { it.isNotBlank() && it != "null" }?.let { extraComment = it }
                            }
                            SyncOpType.TASK_UPLOAD_EVIDENCE -> {
                                val localPath = p?.optString("localFilePath", "") ?: ""
                                if (localPath.isNotBlank() && extraEvidences.none { it.localPendingPath == localPath }) {
                                    extraEvidences.add(
                                        com.example.domain.model.TaskEvidence(
                                            id = op.operationId,
                                            assignmentId = asg.id,
                                            storagePath = "local://$localPath",
                                            sha256Hash = p?.optString("sha256Hex", "") ?: "",
                                            compressedBytes = p?.optLong("compressedBytes", 0L) ?: 0L,
                                            caption = p?.optString("caption", "")?.takeIf { it.isNotBlank() },
                                            uploadedByUid = asg.assigneeUid,
                                            uploadedByName = asg.assigneeName,
                                            localPendingPath = localPath,
                                        ),
                                    )
                                }
                            }
                            else -> Unit
                        }
                    }
                    asg.copy(
                        status = targetStatus,
                        employeeComment = extraComment,
                        evidences = extraEvidences,
                        localSyncBadge = if (hasError) com.example.domain.model.LocalSyncBadge.ERROR else com.example.domain.model.LocalSyncBadge.PENDING,
                        localSyncError = lastErr,
                    )
                }
            }
            task.copy(assignments = updatedAssignments)
        }
    }

    fun saveAnnouncementsPageCache(
        itemsArray: JSONArray,
        organizationId: String,
        replaceExistingForOrg: Boolean = false,
    ) {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            if (replaceExistingForOrg) {
                db.delete("announcements_cache", "organization_id = ?", arrayOf(organizationId))
            }
            for (i in 0 until itemsArray.length()) {
                val obj = itemsArray.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").trim()
                if (id.isBlank()) continue
                val cv = ContentValues().apply {
                    put("announcement_id", id)
                    put("organization_id", obj.optString("organization_id", organizationId))
                    put("priority", obj.optString("priority", "NORMAL"))
                    put("created_at_iso", obj.optString("created_at", ""))
                    put("raw_json", obj.toString())
                    put("cached_at_ms", now)
                }
                db.insertWithOnConflict("announcements_cache", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getCachedAnnouncements(
        organizationId: String,
        limit: Int = 60,
        offset: Int = 0,
        userId: String? = activeOwnerUidScope,
    ): List<com.example.domain.model.AnnouncementItem> {
        val list = mutableListOf<com.example.domain.model.AnnouncementItem>()
        readableDatabase.rawQuery(
            """
            SELECT raw_json FROM announcements_cache
            WHERE organization_id = ?
            ORDER BY CASE WHEN priority = 'IMPORTANT' THEN 0 ELSE 1 END,
                     created_at_iso DESC
            LIMIT ? OFFSET ?
            """.trimIndent(),
            arrayOf(organizationId, limit.toString(), offset.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                runCatching {
                    val obj = org.json.JSONObject(c.getString(0))
                    with(com.example.data.remote.TasksAnnouncementsMappers) {
                        val base = obj.toAnnouncementItem()
                        val resolved = if (!userId.isNullOrBlank()) {
                            val userRead = base.reads.firstOrNull { it.userId == userId }
                            if (userRead != null) {
                                base.copy(
                                    myReadAtIso = userRead.readAtIso,
                                    myConfirmedAtIso = userRead.confirmedAtIso,
                                )
                            } else {
                                base.copy(
                                    myReadAtIso = base.myReadAtIso?.takeIf { obj.optJSONObject("my_read")?.optString("user_id", userId) == userId },
                                    myConfirmedAtIso = base.myConfirmedAtIso?.takeIf { obj.optJSONObject("my_read")?.optString("user_id", userId) == userId },
                                )
                            }
                        } else {
                            base
                        }
                        list.add(resolved)
                    }
                }
            }
        }
        val scopedOps = if (!userId.isNullOrBlank()) {
            getAllPendingSyncOpsForUser(userId, organizationId)
        } else {
            emptyList()
        }
        val pendingReads = scopedOps
            .filter { it.opType == SyncOpType.ANNOUNCEMENT_READ }
            .associateBy { it.invoiceId }
        if (pendingReads.isEmpty()) return list

        return list.map { ann ->
            val pending = pendingReads[ann.id] ?: return@map ann
            val p = runCatching { org.json.JSONObject(pending.payloadJson) }.getOrNull()
            val confirmed = p?.optBoolean("confirm", false) == true
            ann.copy(
                myReadAtIso = ann.myReadAtIso ?: "pending_local",
                myConfirmedAtIso = if (confirmed) (ann.myConfirmedAtIso ?: "pending_local") else ann.myConfirmedAtIso,
                localSyncBadge = if (pending.status == SyncOpStatus.FAILED && !pending.lastError.isNullOrBlank()) {
                    com.example.domain.model.LocalSyncBadge.ERROR
                } else {
                    com.example.domain.model.LocalSyncBadge.PENDING
                },
            )
        }
    }

    fun saveInboxBadges(
        userId: String,
        badges: com.example.domain.model.InternalInboxBadges,
    ) {
        if (userId.isBlank()) return
        val cv = ContentValues().apply {
            put("user_id", userId)
            put("pending_tasks", badges.pendingTasks)
            put("review_tasks", badges.reviewTasks)
            put("unread_announcements", badges.unreadAnnouncements)
            put("pending_confirm_announcements", badges.pendingConfirmAnnouncements)
            put("updated_at_ms", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("inbox_badges_cache", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getCachedInboxBadges(userId: String): com.example.domain.model.InternalInboxBadges {
        if (userId.isBlank()) return com.example.domain.model.InternalInboxBadges()
        readableDatabase.rawQuery(
            "SELECT pending_tasks, review_tasks, unread_announcements, pending_confirm_announcements FROM inbox_badges_cache WHERE user_id = ? LIMIT 1",
            arrayOf(userId),
        ).use { c ->
            if (!c.moveToFirst()) return com.example.domain.model.InternalInboxBadges()
            return com.example.domain.model.InternalInboxBadges(
                pendingTasks = c.getInt(0),
                reviewTasks = c.getInt(1),
                unreadAnnouncements = c.getInt(2),
                pendingConfirmAnnouncements = c.getInt(3),
            )
        }
    }

    fun markAnnouncementReadOptimistically(
        announcementId: String,
        userId: String,
        userName: String,
        confirm: Boolean,
        nowIso: String,
    ) {
        if (announcementId.isBlank() || userId.isBlank()) return
        val db = writableDatabase
        val existingRaw = db.rawQuery(
            "SELECT raw_json FROM announcements_cache WHERE announcement_id = ? LIMIT 1",
            arrayOf(announcementId),
        ).use { c -> if (c.moveToFirst()) c.getString(0) else null }

        if (!existingRaw.isNullOrBlank()) {
            runCatching {
                val obj = org.json.JSONObject(existingRaw)
                val myRead = obj.optJSONObject("my_read") ?: org.json.JSONObject()
                val myReadOwner = myRead.optString("user_id", "")
                val sameOwner = myReadOwner.isBlank() || myReadOwner == userId
                val hadReadAt = sameOwner && myRead.optString("read_at", "").takeIf { it.isNotBlank() && it != "null" } != null
                val hadConfirmedAt = sameOwner && myRead.optString("confirmed_at", "").takeIf { it.isNotBlank() && it != "null" } != null
                myRead.put("user_id", userId)
                if (!hadReadAt) {
                    myRead.put("read_at", nowIso)
                    obj.put("read_count", obj.optInt("read_count", 0) + 1)
                }
                if (confirm && !hadConfirmedAt) {
                    myRead.put("confirmed_at", nowIso)
                }
                obj.put("my_read", myRead)

                val readsArr = obj.optJSONArray("reads") ?: JSONArray()
                var found = false
                for (i in 0 until readsArr.length()) {
                    val r = readsArr.optJSONObject(i) ?: continue
                    if (r.optString("user_id", "") == userId) {
                        if (r.optString("read_at", "").isBlank()) r.put("read_at", nowIso)
                        if (confirm && r.optString("confirmed_at", "").isBlank()) r.put("confirmed_at", nowIso)
                        found = true
                        break
                    }
                }
                if (!found) {
                    readsArr.put(
                        org.json.JSONObject().apply {
                            put("user_id", userId)
                            put("user_name", userName)
                            put("read_at", nowIso)
                            put("confirmed_at", if (confirm) nowIso else org.json.JSONObject.NULL)
                        },
                    )
                }
                obj.put("reads", readsArr)
                val cv = ContentValues().apply {
                    put("raw_json", obj.toString())
                    put("cached_at_ms", System.currentTimeMillis())
                }
                db.update("announcements_cache", cv, "announcement_id = ?", arrayOf(announcementId))

                val requiresConf = obj.optBoolean("requires_read_confirmation", false)
                val currentBadges = getCachedInboxBadges(userId)
                val nextUnread = if (!hadReadAt) (currentBadges.unreadAnnouncements - 1).coerceAtLeast(0) else currentBadges.unreadAnnouncements
                val nextPendingConfirm = when {
                    !requiresConf -> currentBadges.pendingConfirmAnnouncements
                    !hadReadAt && !confirm -> currentBadges.pendingConfirmAnnouncements + 1
                    hadReadAt && !hadConfirmedAt && confirm -> (currentBadges.pendingConfirmAnnouncements - 1).coerceAtLeast(0)
                    else -> currentBadges.pendingConfirmAnnouncements
                }
                saveInboxBadges(
                    userId,
                    currentBadges.copy(
                        unreadAnnouncements = nextUnread,
                        pendingConfirmAnnouncements = nextPendingConfirm,
                    ),
                )
            }
        }
    }

    fun removeTaskFromCache(taskId: String) {
        if (taskId.isBlank()) return
        val db = writableDatabase
        val pathsToClean = mutableListOf<String>()
        db.rawQuery(
            "SELECT payload_json FROM pending_sync_ops WHERE invoice_id = ? AND op_type = ?",
            arrayOf(taskId, SyncOpType.TASK_UPLOAD_EVIDENCE.name),
        ).use { c ->
            while (c.moveToNext()) {
                runCatching {
                    val p = org.json.JSONObject(c.getString(0)).optString("localFilePath", "")
                    if (p.isNotBlank()) pathsToClean.add(p)
                }
            }
        }
        db.delete("tasks_cache", "task_id = ?", arrayOf(taskId))
        db.delete(
            "pending_sync_ops",
            "invoice_id = ? AND op_type IN (?, ?, ?)",
            arrayOf(
                taskId,
                SyncOpType.TASK_UPLOAD_EVIDENCE.name,
                SyncOpType.TASK_START.name,
                SyncOpType.TASK_SUBMIT.name,
            ),
        )
        pathsToClean.forEach { path -> deleteLocalFileIfUnreferenced(db, path) }
        refreshPendingSyncFlows()
    }

    fun removeAnnouncementFromCache(announcementId: String) {
        if (announcementId.isBlank()) return
        val db = writableDatabase
        db.delete("announcements_cache", "announcement_id = ?", arrayOf(announcementId))
        db.delete(
            "pending_sync_ops",
            "invoice_id = ? AND op_type = ?",
            arrayOf(announcementId, SyncOpType.ANNOUNCEMENT_READ.name),
        )
        refreshPendingSyncFlows()
    }

    private fun extractLocalFilePath(payloadJson: String): String? =
        runCatching {
            org.json.JSONObject(payloadJson).optString("localFilePath", "").trim().ifBlank { null }
        }.getOrNull()

    private fun collectReferencedPendingFilePaths(db: SQLiteDatabase): Set<String> {
        val paths = mutableSetOf<String>()
        db.rawQuery(
            "SELECT payload_json FROM pending_sync_ops WHERE op_type IN (?, ?)",
            arrayOf(SyncOpType.UPLOAD_EVIDENCE_PHOTO.name, SyncOpType.TASK_UPLOAD_EVIDENCE.name),
        ).use { c ->
            while (c.moveToNext()) {
                extractLocalFilePath(c.getString(0))?.let {
                    paths.add(it)
                    runCatching { paths.add(File(it).canonicalPath) }
                }
            }
        }
        return paths
    }

    private fun deleteLocalFileIfUnreferenced(db: SQLiteDatabase, path: String) {
        if (path.isBlank()) return
        val referenced = collectReferencedPendingFilePaths(db)
        val canonical = runCatching { File(path).canonicalPath }.getOrDefault(path)
        if (path !in referenced && canonical !in referenced) {
            runCatching { File(path).delete() }
        }
    }

    /**
     * Limpia únicamente cachés de lectura transitorias al cerrar sesión.
     * NUNCA elimina `pending_sync_ops` ni archivos locales referenciados por operaciones pendientes
     * no confirmadas por el servidor, ni trunca el catálogo maestro ni sus equivalencias.
     */
    fun clearUserScopedOperationalStateOnSignOut(signedOutUid: String? = null) {
        val db = writableDatabase
        val protectedPaths = collectReferencedPendingFilePaths(db)
        val cachedPathsToCheck = mutableListOf<Pair<String, String>>()
        db.rawQuery("SELECT file_key, local_path FROM drive_file_cache", null).use { c ->
            while (c.moveToNext()) {
                val fk = c.getString(0).orEmpty()
                val lp = c.getString(1).orEmpty()
                if (fk.isNotBlank()) cachedPathsToCheck.add(fk to lp)
            }
        }
        db.beginTransaction()
        try {
            cachedPathsToCheck.forEach { (fk, lp) ->
                val canonical = runCatching { File(lp).canonicalPath }.getOrDefault(lp)
                if (lp.isBlank() || (lp !in protectedPaths && canonical !in protectedPaths)) {
                    db.delete("drive_file_cache", "file_key = ?", arrayOf(fk))
                }
            }
            db.delete("tasks_cache", null, null)
            db.delete("announcements_cache", null, null)
            if (!signedOutUid.isNullOrBlank()) {
                db.delete("inbox_badges_cache", "user_id = ?", arrayOf(signedOutUid.trim()))
            } else {
                db.delete("inbox_badges_cache", null, null)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        cachedPathsToCheck.forEach { (_, lp) ->
            if (lp.isNotBlank()) {
                val canonical = runCatching { File(lp).canonicalPath }.getOrDefault(lp)
                if (lp !in protectedPaths && canonical !in protectedPaths) {
                    runCatching { File(lp).delete() }
                }
            }
        }
        activeOwnerUidScope = null
        refreshPendingSyncFlows()
    }

    companion object {
        @Volatile
        private var defaultInstance: CatalogLocalCache? = null

        fun getInstance(context: Context): CatalogLocalCache =
            defaultInstance ?: synchronized(this) {
                defaultInstance ?: CatalogLocalCache(context.applicationContext, CACHE_DB_NAME).also {
                    defaultInstance = it
                }
            }

        private const val STATE_MANIFEST_VERSION = "manifest_version"
        private const val STATE_MANIFEST_HASH = "manifest_hash"
        private const val STATE_LAST_MANIFEST_CHECK_MS = "last_manifest_check_ms"
        private const val STATE_LAST_MANIFEST_SYNC_MS = "last_manifest_sync_ms"
        private const val STATE_MANIFEST_TOTAL_PRODUCTS = "manifest_total_products"
        private const val STATE_SUPPLIER_DATA_VERSION = "supplier_data_version"
        private const val STATE_BARCODE_MAPPINGS_VERSION = "barcode_mappings_version"
    }
}
