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
        val DRAFT_PREFIX = "count_draft_"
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

    suspend fun getOrCreateDeviceSessionId(): String {
        var resolved = ""
        context.matherramDataStore.edit { prefs ->
            val existing = prefs[Keys.DEVICE_SESSION_ID]?.trim().orEmpty()
            if (existing.isNotBlank()) {
                resolved = existing
            } else {
                val created = "dev_${UUID.randomUUID().toString().replace("-", "").take(16)}"
                prefs[Keys.DEVICE_SESSION_ID] = created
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

    private fun draftKey(invoiceId: String, itemId: String) =
        stringPreferencesKey("${Keys.DRAFT_PREFIX}${invoiceId}_$itemId")

    suspend fun saveCountDraft(draft: LocalCountDraft) {
        val allocArray = JSONArray().apply {
            draft.allocations.forEach { alloc ->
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
            put("invoiceId", draft.invoiceId)
            put("itemId", draft.itemId)
            put("operationId", draft.operationId)
            put("productCode", draft.productCode)
            put("receivedQuantity", draft.receivedQuantity)
            put("shelfQuantity", draft.shelfQuantity)
            put("boxOrLotId", draft.boxOrLotId)
            put("observations", draft.observations)
            put("evidencePhotoUri", draft.evidencePhotoUri ?: "")
            put("allocations", allocArray)
            put("pendingUpload", draft.pendingUpload)
            put("markComplete", draft.markComplete)
            put("savedAtEpochMs", draft.savedAtEpochMs)
        }.toString()
        context.matherramDataStore.edit { prefs ->
            prefs[draftKey(draft.invoiceId, draft.itemId)] = json
        }
    }

    fun observeCountDraft(invoiceId: String, itemId: String): Flow<LocalCountDraft?> =
        context.matherramDataStore.data.map { prefs ->
            val raw = prefs[draftKey(invoiceId, itemId)] ?: return@map null
            parseDraftJson(raw)
        }

    fun observeAllPendingDrafts(): Flow<List<LocalCountDraft>> =
        context.matherramDataStore.data.map { prefs ->
            prefs.asMap().entries
                .filter { (key, _) -> key.name.startsWith(Keys.DRAFT_PREFIX) }
                .mapNotNull { (_, value) -> (value as? String)?.let { parseDraftJson(it) } }
                .sortedByDescending { it.savedAtEpochMs }
        }

    suspend fun clearCountDraft(invoiceId: String, itemId: String) {
        context.matherramDataStore.edit { prefs ->
            prefs.remove(draftKey(invoiceId, itemId))
        }
    }

    suspend fun clearCountDraftsForInvoice(invoiceId: String) {
        if (invoiceId.isBlank()) return
        val prefix = "${Keys.DRAFT_PREFIX}${invoiceId}_"
        context.matherramDataStore.edit { prefs ->
            val keysToRemove = prefs.asMap().keys.filter { it.name.startsWith(prefix) }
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
        )
    }.getOrNull()
}
