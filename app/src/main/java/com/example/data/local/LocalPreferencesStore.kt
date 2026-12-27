package com.example.data.local

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.domain.catalog.CodeInterpreter
import com.example.domain.catalog.WarehouseCatalog
import com.example.domain.model.LocalCountDraft
import com.example.domain.model.LocalStorageAllocationDraft
import com.example.domain.model.MATHERRAM_ORG_ID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

private val Context.matherramDataStore by preferencesDataStore(name = "matherram_prefs")

enum class ThemePreference(val labelEs: String) {
    SYSTEM("Sistema"),
    LIGHT("Claro"),
    DARK("Oscuro");

    companion object {
        fun fromRaw(raw: String?): ThemePreference =
            entries.firstOrNull { it.name == raw } ?: SYSTEM
    }
}

data class UserLocalPreferences(
    val themePreference: ThemePreference = ThemePreference.SYSTEM,
    val scannerBeepEnabled: Boolean = true,
    val scannerHapticsEnabled: Boolean = true,
    val lastSelectedInvoiceId: String? = null,
    val customSynonyms: Map<String, String> = emptyMap(),
)

data class LoginThrottleState(
    val failedAttempts: Int = 0,
    val lockoutUntilEpochMs: Long = 0L,
) {
    fun remainingLockoutSeconds(nowEpochMs: Long = System.currentTimeMillis()): Long {
        val diff = lockoutUntilEpochMs - nowEpochMs
        return if (diff > 0L) ((diff + 999L) / 1000L) else 0L
    }
}

class LocalPreferencesStore(private val context: Context) {
    private object Keys {
        val THEME = stringPreferencesKey("theme_preference")
        val SCANNER_BEEP = booleanPreferencesKey("scanner_beep_enabled")
        val SCANNER_HAPTICS = booleanPreferencesKey("scanner_haptics_enabled")
        val LAST_INVOICE_ID = stringPreferencesKey("last_selected_invoice_id")
        val FAILED_LOGIN_COUNT = intPreferencesKey("failed_login_count")
        val LOCKOUT_UNTIL_EPOCH_MS = longPreferencesKey("lockout_until_epoch_ms")
        val RECENT_WAREHOUSES = stringPreferencesKey("recent_warehouse_ids")
        val CUSTOM_SYNONYMS = stringPreferencesKey("custom_ferreteria_synonyms_json")
        val DEVICE_SESSION_ID = stringPreferencesKey("device_session_id")
        val DEVICE_SESSION_USER_PREFIX = "device_session_uid_"
        val DRAFT_PREFIX = "count_draft_"
        val SCOPED_DRAFT_PREFIX = "count_draft_v2_"
    }

    val preferences: Flow<UserLocalPreferences> = context.matherramDataStore.data.map { prefs ->
        UserLocalPreferences(
            themePreference = ThemePreference.fromRaw(prefs[Keys.THEME]),
            scannerBeepEnabled = prefs[Keys.SCANNER_BEEP] ?: true,
            scannerHapticsEnabled = prefs[Keys.SCANNER_HAPTICS] ?: true,
            lastSelectedInvoiceId = prefs[Keys.LAST_INVOICE_ID],
            customSynonyms = parseSynonymsJson(prefs[Keys.CUSTOM_SYNONYMS]),
        )
    }

    val customSynonyms: Flow<Map<String, String>> = preferences.map { it.customSynonyms }

    val loginThrottle: Flow<LoginThrottleState> = context.matherramDataStore.data.map { prefs ->
        LoginThrottleState(
            failedAttempts = prefs[Keys.FAILED_LOGIN_COUNT] ?: 0,
            lockoutUntilEpochMs = prefs[Keys.LOCKOUT_UNTIL_EPOCH_MS] ?: 0L,
        )
    }

    val recentWarehouseIds: Flow<List<String>> = context.matherramDataStore.data.map { prefs ->
        val raw = prefs[Keys.RECENT_WAREHOUSES].orEmpty()
        if (raw.isBlank()) {
            emptyList()
        } else {
            raw.split(",")
                .mapNotNull { WarehouseCatalog.findById(it)?.id }
                .distinct()
        }
    }

    suspend fun getLoginThrottle(): LoginThrottleState = loginThrottle.first()

    /**
     * Genera y conserva un identificador de sesión de dispositivo distinto por cuenta de usuario.
     * Si varios empleados usan el mismo teléfono, cada cuenta conserva su propio ID de sesión
     * para evitar colisiones de `count_locks` o `device_sync_heartbeats`.
     */
    suspend fun getOrCreateDeviceSessionId(userId: String = ""): String {
        val cleanUid = userId.trim()
        val key = if (cleanUid.isNotBlank()) {
            stringPreferencesKey("${Keys.DEVICE_SESSION_USER_PREFIX}${cleanUid}")
        } else {
            Keys.DEVICE_SESSION_ID
        }
        var resolved = ""
        context.matherramDataStore.edit { prefs ->
            val existing = prefs[key]?.trim().orEmpty()
            if (existing.isNotBlank()) {
                resolved = existing
            } else {
                val suffix = UUID.randomUUID().toString().replace("-", "").take(16)
                val created = if (cleanUid.isNotBlank()) {
                    "dev_${cleanUid.take(8)}_$suffix"
                } else {
                    "dev_$suffix"
                }
                prefs[key] = created
                resolved = created
            }
        }
        return resolved
    }

    suspend fun recordFailedLoginAttempt(nowEpochMs: Long = System.currentTimeMillis()): Long {
        var appliedLockSeconds = 0L
        context.matherramDataStore.edit { prefs ->
            val nextCount = (prefs[Keys.FAILED_LOGIN_COUNT] ?: 0) + 1
            prefs[Keys.FAILED_LOGIN_COUNT] = nextCount
            val cooldownSec = when {
                nextCount >= 8 -> 120L
                nextCount >= 5 -> 30L
                else -> 0L
            }
            if (cooldownSec > 0L) {
                appliedLockSeconds = cooldownSec
                prefs[Keys.LOCKOUT_UNTIL_EPOCH_MS] = nowEpochMs + cooldownSec * 1000L
            }
        }
        return appliedLockSeconds
    }

    suspend fun clearLoginThrottle() {
        context.matherramDataStore.edit { prefs ->
            prefs.remove(Keys.FAILED_LOGIN_COUNT)
            prefs.remove(Keys.LOCKOUT_UNTIL_EPOCH_MS)
        }
    }

    suspend fun setThemePreference(pref: ThemePreference) {
        context.matherramDataStore.edit { it[Keys.THEME] = pref.name }
    }

    suspend fun setScannerBeep(enabled: Boolean) {
        context.matherramDataStore.edit { it[Keys.SCANNER_BEEP] = enabled }
    }

    suspend fun setScannerHaptics(enabled: Boolean) {
        context.matherramDataStore.edit { it[Keys.SCANNER_HAPTICS] = enabled }
    }

    suspend fun setLastSelectedInvoiceId(invoiceId: String?) {
        context.matherramDataStore.edit { prefs ->
            if (invoiceId.isNullOrBlank()) {
                prefs.remove(Keys.LAST_INVOICE_ID)
            } else {
                prefs[Keys.LAST_INVOICE_ID] = invoiceId
            }
        }
    }

    suspend fun addCustomSynonym(alias: String, canonical: String) {
        val cleanAlias = normalizeSynonymToken(alias)
        val cleanCanonical = normalizeSynonymToken(canonical)
        if (cleanAlias.isBlank() || cleanCanonical.isBlank() || cleanAlias == cleanCanonical) return
        context.matherramDataStore.edit { prefs ->
            val current = parseSynonymsJson(prefs[Keys.CUSTOM_SYNONYMS]).toMutableMap()
            current[cleanAlias] = cleanCanonical
            prefs[Keys.CUSTOM_SYNONYMS] = JSONObject(current as Map<*, *>).toString()
        }
    }

    suspend fun removeCustomSynonym(alias: String) {
        val cleanAlias = normalizeSynonymToken(alias)
        if (cleanAlias.isBlank()) return
        context.matherramDataStore.edit { prefs ->
            val current = parseSynonymsJson(prefs[Keys.CUSTOM_SYNONYMS]).toMutableMap()
            current.remove(cleanAlias)
            if (current.isEmpty()) {
                prefs.remove(Keys.CUSTOM_SYNONYMS)
            } else {
                prefs[Keys.CUSTOM_SYNONYMS] = JSONObject(current as Map<*, *>).toString()
            }
        }
    }

    suspend fun recordRecentWarehouses(warehouseIds: List<String>) {
        val valid = warehouseIds.mapNotNull { WarehouseCatalog.findById(it)?.id }.distinct()
        if (valid.isEmpty()) return
        context.matherramDataStore.edit { prefs ->
            val existing = prefs[Keys.RECENT_WAREHOUSES].orEmpty()
                .split(",")
                .mapNotNull { WarehouseCatalog.findById(it)?.id }
            val merged = (valid + existing).distinct().take(12)
            prefs[Keys.RECENT_WAREHOUSES] = merged.joinToString(",")
        }
    }

    private fun legacyDraftKey(invoiceId: String, itemId: String) =
        stringPreferencesKey("${Keys.DRAFT_PREFIX}${invoiceId}_$itemId")

    private fun scopedDraftKey(
        organizationId: String,
        ownerUid: String,
        invoiceId: String,
        itemId: String,
    ) = stringPreferencesKey(
        "${Keys.SCOPED_DRAFT_PREFIX}${organizationId.ifBlank { MATHERRAM_ORG_ID }}_${ownerUid.trim()}_${invoiceId}_$itemId",
    )

    suspend fun saveCountDraft(
        draft: LocalCountDraft,
        ownerUid: String = draft.ownerUid,
        organizationId: String = draft.organizationId,
    ) {
        val effectiveUid = ownerUid.trim()
        val effectiveOrg = organizationId.ifBlank { MATHERRAM_ORG_ID }
        val normalized = draft.copy(ownerUid = effectiveUid, organizationId = effectiveOrg)
        val allocArray = JSONArray().apply {
            normalized.allocations.forEach { alloc ->
                put(
                    JSONObject().apply {
                        put("id", alloc.id)
                        put("warehouseId", alloc.warehouseId)
                        put("quantity", alloc.quantity)
                        put("boxOrLotId", alloc.boxOrLotId)
                        put("localRawPhotoPath", alloc.localRawPhotoPath ?: "")
                        put("compressedPhotoPath", alloc.compressedPhotoPath ?: "")
                        put("compressedBytes", alloc.compressedBytes)
                        put("legibilityExceptionUsed", alloc.legibilityExceptionUsed)
                        put("reusedFromPhotoId", alloc.reusedFromPhotoId ?: "")
                        put("reusedFromLabel", alloc.reusedFromLabel ?: "")
                        put("uploadedPhotoId", alloc.uploadedPhotoId ?: "")
                        put("uploadedStoragePath", alloc.uploadedStoragePath ?: "")
                    },
                )
            }
        }
        val json = JSONObject().apply {
            put("invoiceId", normalized.invoiceId)
            put("itemId", normalized.itemId)
            put("operationId", normalized.operationId)
            put("productCode", normalized.productCode)
            put("receivedQuantity", normalized.receivedQuantity)
            put("shelfQuantity", normalized.shelfQuantity)
            put("boxOrLotId", normalized.boxOrLotId)
            put("observations", normalized.observations)
            put("evidencePhotoUri", normalized.evidencePhotoUri ?: "")
            put("allocations", allocArray)
            put("pendingUpload", normalized.pendingUpload)
            put("markComplete", normalized.markComplete)
            put("savedAtEpochMs", normalized.savedAtEpochMs)
            put("ownerUid", normalized.ownerUid)
            put("organizationId", normalized.organizationId)
        }.toString()
        context.matherramDataStore.edit { prefs ->
            if (effectiveUid.isNotBlank()) {
                prefs[scopedDraftKey(effectiveOrg, effectiveUid, normalized.invoiceId, normalized.itemId)] = json
            } else {
                prefs[legacyDraftKey(normalized.invoiceId, normalized.itemId)] = json
            }
        }
    }

    fun observeCountDraft(
        invoiceId: String,
        itemId: String,
        ownerUid: String? = null,
        organizationId: String = MATHERRAM_ORG_ID,
    ): Flow<LocalCountDraft?> =
        context.matherramDataStore.data.map { prefs ->
            val cleanUid = ownerUid?.trim()
            if (cleanUid != null) {
                if (cleanUid.isBlank()) return@map null
                val raw = prefs[scopedDraftKey(organizationId, cleanUid, invoiceId, itemId)]
                    ?: return@map null
                parseDraftJson(raw)?.takeIf {
                    it.ownerUid == cleanUid &&
                        it.organizationId.ifBlank { MATHERRAM_ORG_ID } == organizationId.ifBlank { MATHERRAM_ORG_ID }
                }
            } else {
                val raw = prefs[legacyDraftKey(invoiceId, itemId)] ?: return@map null
                parseDraftJson(raw)
            }
        }

    fun observeAllPendingDrafts(
        ownerUid: String? = null,
        organizationId: String = MATHERRAM_ORG_ID,
    ): Flow<List<LocalCountDraft>> =
        context.matherramDataStore.data.map { prefs ->
            val cleanOrg = organizationId.ifBlank { MATHERRAM_ORG_ID }
            val cleanUid = ownerUid?.trim()
            prefs.asMap().entries
                .filter { (key, _) ->
                    if (cleanUid != null) {
                        key.name.startsWith(Keys.SCOPED_DRAFT_PREFIX)
                    } else {
                        key.name.startsWith(Keys.DRAFT_PREFIX)
                    }
                }
                .mapNotNull { (_, value) -> (value as? String)?.let { parseDraftJson(it) } }
                .filter { draft ->
                    if (cleanUid == null) {
                        true
                    } else {
                        cleanUid.isNotBlank() &&
                            draft.ownerUid == cleanUid &&
                            draft.organizationId.ifBlank { MATHERRAM_ORG_ID } == cleanOrg
                    }
                }
                .sortedByDescending { it.savedAtEpochMs }
        }

    fun observeLegacyUnownedDrafts(): Flow<List<LocalCountDraft>> =
        context.matherramDataStore.data.map { prefs ->
            prefs.asMap().entries
                .filter { (key, _) ->
                    key.name.startsWith(Keys.DRAFT_PREFIX) && !key.name.startsWith(Keys.SCOPED_DRAFT_PREFIX)
                }
                .mapNotNull { (_, value) -> (value as? String)?.let { parseDraftJson(it) } }
                .filter { it.ownerUid.isBlank() }
                .sortedByDescending { it.savedAtEpochMs }
        }

    suspend fun clearCountDraft(
        invoiceId: String,
        itemId: String,
        ownerUid: String? = null,
        organizationId: String = MATHERRAM_ORG_ID,
    ) {
        val cleanUid = ownerUid?.trim()
        context.matherramDataStore.edit { prefs ->
            if (!cleanUid.isNullOrBlank()) {
                prefs.remove(scopedDraftKey(organizationId, cleanUid, invoiceId, itemId))
            } else {
                prefs.remove(legacyDraftKey(invoiceId, itemId))
            }
        }
    }

    suspend fun clearCountDraftsForInvoice(
        invoiceId: String,
        ownerUid: String? = null,
        organizationId: String = MATHERRAM_ORG_ID,
    ) {
        if (invoiceId.isBlank()) return
        val cleanUid = ownerUid?.trim()
        val cleanOrg = organizationId.ifBlank { MATHERRAM_ORG_ID }
        context.matherramDataStore.edit { prefs ->
            val keysToRemove = if (!cleanUid.isNullOrBlank()) {
                val scopedPrefix = "${Keys.SCOPED_DRAFT_PREFIX}${cleanOrg}_${cleanUid}_${invoiceId}_"
                prefs.asMap().keys.filter { it.name.startsWith(scopedPrefix) }
            } else {
                val legacyPrefix = "${Keys.DRAFT_PREFIX}${invoiceId}_"
                val anyScopedSuffix = "_${invoiceId}_"
                prefs.asMap().keys.filter { k ->
                    k.name.startsWith(legacyPrefix) ||
                        (k.name.startsWith(Keys.SCOPED_DRAFT_PREFIX) && k.name.contains(anyScopedSuffix))
                }
            }
            keysToRemove.forEach { prefs.remove(it) }
        }
    }

    private fun normalizeSynonymToken(raw: String): String =
        CodeInterpreter.stripAccents(raw.trim()).lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9+._/-]"), "")

    private fun parseSynonymsJson(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(raw)
            val result = linkedMapOf<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optString(k, "").trim()
                if (k.isNotBlank() && v.isNotBlank()) {
                    result[k] = v
                }
            }
            result
        }.getOrDefault(emptyMap())
    }

    private fun parseDraftJson(raw: String): LocalCountDraft? = runCatching {
        val obj = JSONObject(raw)
        val allocs = mutableListOf<LocalStorageAllocationDraft>()
        val allocArray = obj.optJSONArray("allocations")
        if (allocArray != null) {
            for (i in 0 until allocArray.length()) {
                val a = allocArray.optJSONObject(i) ?: continue
                allocs.add(
                    LocalStorageAllocationDraft(
                        id = a.optString("id", "alloc_$i"),
                        warehouseId = a.optString("warehouseId", ""),
                        quantity = a.optInt("quantity", 0),
                        boxOrLotId = a.optString("boxOrLotId", ""),
                        localRawPhotoPath = a.optString("localRawPhotoPath", "").ifBlank { null },
                        compressedPhotoPath = a.optString("compressedPhotoPath", "").ifBlank { null },
                        compressedBytes = a.optLong("compressedBytes", 0L),
                        legibilityExceptionUsed = a.optBoolean("legibilityExceptionUsed", false),
                        reusedFromPhotoId = a.optString("reusedFromPhotoId", "").ifBlank { null },
                        reusedFromLabel = a.optString("reusedFromLabel", "").ifBlank { null },
                        uploadedPhotoId = a.optString("uploadedPhotoId", "").ifBlank { null },
                        uploadedStoragePath = a.optString("uploadedStoragePath", "").ifBlank { null },
                    ),
                )
            }
        }
        LocalCountDraft(
            invoiceId = obj.getString("invoiceId"),
            itemId = obj.getString("itemId"),
            operationId = obj.optString("operationId", ""),
            productCode = obj.getString("productCode"),
            receivedQuantity = obj.getInt("receivedQuantity"),
            shelfQuantity = obj.getInt("shelfQuantity"),
            boxOrLotId = obj.optString("boxOrLotId", ""),
            observations = obj.optString("observations", ""),
            evidencePhotoUri = obj.optString("evidencePhotoUri", "").ifBlank { null },
            allocations = allocs,
            pendingUpload = obj.optBoolean("pendingUpload", false),
            markComplete = obj.optBoolean("markComplete", false),
            savedAtEpochMs = obj.optLong("savedAtEpochMs", 0L),
            ownerUid = obj.optString("ownerUid", ""),
            organizationId = obj.optString("organizationId", MATHERRAM_ORG_ID).ifBlank { MATHERRAM_ORG_ID },
        )
    }.getOrNull()
}
