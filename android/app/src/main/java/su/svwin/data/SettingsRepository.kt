package su.svwin.data

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import kotlin.io.encoding.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "settings")

/**
 * Settings persisted in DataStore.
 *
 * The HWID values (custom and preset) are secrets: they are only stored
 * encrypted through [SecretCipher] (Android Keystore in production,
 *). Every blob is bound to its purpose
 * with AAD, so `hwid_value` and `hwid_preset_value` cannot be swapped.
 * Plaintext or pre-AAD values written by older versions are migrated in place
 * on the first read. If the settings file is corrupt, the Keystore is
 * unavailable or the ciphertext cannot be decrypted, the app keeps working
 * with the safe default and an error flag instead of crashing or writing
 * plaintext.
 */
class SettingsRepository internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val cipher: SecretCipher,
) {

    constructor(context: Context) : this(
        context.applicationContext.settingsDataStore,
        KeystoreSecretCipher(),
    )

    private val migrationLock = Mutex()
    private val customCache = LastSecretCache()
    private val presetCache = LastSecretCache()

    @Volatile
    private var migrationDone = false

    @Volatile
    private var storeError = false

    val settings: Flow<AppSettings> = flow {
        val migrationFailed = migrateOnce()
        emitAll(
            dataStore.data
                .catch { error ->
                    if (error is IOException) {
                        Log.w(TAG, "settings file unreadable, using defaults", error)
                        emit(emptyPreferences())
                    } else {
                        throw error
                    }
                }
                .map { preferences -> preferences.toAppSettings(migrationFailed) },
        )
        // Keystore decryption and the migration edit are blocking binder
        // calls: they must not run on the main thread that collects settings.
    }.flowOn(Dispatchers.IO)

    suspend fun setHwidMode(mode: HwidMode) {
        editSafely { it[KEY_HWID_MODE] = mode.name }
    }

    suspend fun setHwidValue(value: String) {
        setSecret(KEY_HWID_VALUE, KEY_HWID_STORAGE_ERROR, PURPOSE_HWID, value)
    }

    suspend fun setPresetHwidValue(value: String) {
        setSecret(KEY_HWID_PRESET_VALUE, KEY_HWID_PRESET_STORAGE_ERROR, PURPOSE_PRESET, value)
    }

    suspend fun clearHwidStorageError() {
        editSafely {
            it[KEY_HWID_STORAGE_ERROR] = false
            it[KEY_HWID_PRESET_STORAGE_ERROR] = false
        }
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        editSafely { it[KEY_THEME_MODE] = mode.name }
    }

    suspend fun setDynamicColor(enabled: Boolean) {
        editSafely { it[KEY_DYNAMIC_COLOR] = enabled }
    }

    suspend fun setIpv6Mode(mode: Ipv6Mode) {
        editSafely {
            it[KEY_IPV6_MODE] = mode.name
            // The legacy boolean is migrated on read; drop it so it can never
            // shadow the mode again.
            it.remove(KEY_IPV6_TUNNEL)
        }
    }

    /** Cached IPv6-egress probe result of one endpoint key, if any. */
    suspend fun ipv6Capability(key: String): Ipv6Capability? {
        val stored = try {
            dataStore.data.first()[KEY_IPV6_CAPABILITY]
        } catch (error: IOException) {
            // Same corrupt-file case as [editSafely]: no cache is safe (AUTO
            // then keeps IPv6 off), a crash is not.
            Log.w(TAG, "settings unreadable, no cached IPv6 capability", error)
            return null
        }
        return Ipv6CapabilityCache.decode(stored)[key]
    }

    /** Stores one probe result; older entries are bounded by the codec. */
    suspend fun recordIpv6Capability(key: String, capability: Ipv6Capability) {
        editSafely { preferences ->
            val entries = Ipv6CapabilityCache
                .decode(preferences[KEY_IPV6_CAPABILITY])
                .toMutableMap()
            entries[key] = capability
            preferences[KEY_IPV6_CAPABILITY] = Ipv6CapabilityCache.encode(entries)
        }
    }

    suspend fun setHealthCheck(enabled: Boolean) {
        editSafely { it[KEY_HEALTH_CHECK] = enabled }
    }

    suspend fun setWatchdog(enabled: Boolean) {
        editSafely { it[KEY_WATCHDOG] = enabled }
    }

    suspend fun setMtu(value: Int) {
        editSafely { it[KEY_MTU] = AppSettings.normalizeMtu(value) }
    }

    suspend fun setMtuMode(mode: MtuMode) {
        editSafely { it[KEY_MTU_MODE] = mode.name }
    }

    suspend fun setDnsMode(mode: DnsMode) {
        editSafely { it[KEY_DNS_MODE] = mode.name }
    }

    suspend fun setDohUrl(value: String) {
        editSafely { it[KEY_DOH_URL] = value.trim() }
    }

    suspend fun setDnsQueryStrategy(strategy: DnsQueryStrategy) {
        editSafely { it[KEY_DNS_QUERY_STRATEGY] = strategy.name }
    }

    suspend fun setRoutingMode(mode: RoutingMode) {
        editSafely { it[KEY_ROUTING_MODE] = mode.name }
    }

    /** Replaces the per-app selection; package names, never app labels. */
    suspend fun setSelectedApps(packages: Set<String>) {
        editSafely { it[KEY_SELECTED_APPS] = packages }
    }

    suspend fun setLanBypass(enabled: Boolean) {
        editSafely { it[KEY_LAN_BYPASS] = enabled }
    }

    suspend fun setCheckTimeout(seconds: Int) {
        editSafely {
            it[KEY_CHECK_TIMEOUT] = AppSettings.normalizeCheckTimeout(seconds)
        }
    }

    suspend fun setServerOrder(order: ServerOrder) {
        editSafely { it[KEY_SERVER_ORDER] = order.name }
    }

    suspend fun setMaxAttempts(value: Int) {
        editSafely { it[KEY_MAX_ATTEMPTS] = AppSettings.normalizeMaxAttempts(value) }
    }

    suspend fun setMuxEnabled(enabled: Boolean) {
        editSafely { it[KEY_MUX_ENABLED] = enabled }
    }

    suspend fun setMuxConcurrency(value: Int) {
        editSafely { it[KEY_MUX_CONCURRENCY] = AppSettings.normalizeMuxConcurrency(value) }
    }

    suspend fun setKeepalive(seconds: Int) {
        editSafely { it[KEY_KEEPALIVE] = AppSettings.normalizeKeepalive(seconds) }
    }

    suspend fun setLanguage(language: AppLanguage) {
        editSafely { it[KEY_LANGUAGE] = language.name }
    }

    suspend fun setShowSpeed(enabled: Boolean) {
        editSafely { it[KEY_SHOW_SPEED] = enabled }
    }

    suspend fun setCompactList(enabled: Boolean) {
        editSafely { it[KEY_COMPACT_LIST] = enabled }
    }

    suspend fun setLogLevel(level: LogLevel) {
        editSafely { it[KEY_LOG_LEVEL] = level.name }
    }

    suspend fun setLogServerSwitches(enabled: Boolean) {
        editSafely { it[KEY_LOG_SERVER_SWITCHES] = enabled }
    }

    suspend fun setAutoModeFull(enabled: Boolean) {
        editSafely { it[KEY_AUTO_MODE_FULL] = enabled }
    }

    suspend fun setAutoModeConsiderSpeed(enabled: Boolean) {
        editSafely { it[KEY_AUTO_MODE_CONSIDER_SPEED] = enabled }
    }

    suspend fun setWhitelistMarker(marker: String) {
        editSafely { it[KEY_WHITELIST_MARKER] = marker }
    }

    suspend fun setWhitelistLastResort(enabled: Boolean) {
        editSafely { it[KEY_WHITELIST_LAST_RESORT] = enabled }
    }

    suspend fun setWhitelistOnMobile(enabled: Boolean) {
        editSafely { it[KEY_WHITELIST_ON_MOBILE] = enabled }
    }

    private suspend fun setSecret(
        valueKey: Preferences.Key<String>,
        errorKey: Preferences.Key<Boolean>,
        purpose: String,
        value: String,
    ) {
        val encrypted = try {
            encodeSecret(purpose, cipher.encrypt(value, purpose))
        } catch (error: SecretCipherException) {
            dataStore.edit { it[errorKey] = true }
            // Report the failed write to the editor; the plaintext is never persisted.
            throw IOException("HWID could not be encrypted", error)
        }
        dataStore.edit {
            it[valueKey] = encrypted
            it[errorKey] = false
        }
    }

    /**
     * Persists one settings change, tolerating an unreadable store.
     *
     * A corrupt settings file makes every read and write of the DataStore
     * throw `CorruptionException` (an [IOException]). The read side already
     * degrades to the documented defaults with an error flag; without this
     * guard every toggle would crash the app instead of keeping the default.
     */
    private suspend fun editSafely(transform: suspend (MutablePreferences) -> Unit) {
        try {
            dataStore.edit(transform)
        } catch (error: IOException) {
            Log.w(TAG, "settings write failed, keeping the previous value", error)
        }
    }

    /**
     * Runs the storage migration once per repository; returns true when the
     * settings file could not be read (a corrupt file is reported, not thrown).
     */
    private suspend fun migrateOnce(): Boolean {
        if (migrationDone) return storeError
        return migrationLock.withLock {
            if (migrationDone) return@withLock storeError
            storeError = try {
                migrateHwid()
                false
            } catch (error: IOException) {
                Log.w(TAG, "settings migration failed, using defaults", error)
                true
            }
            migrationDone = true
            storeError
        }
    }

    /** Encrypts legacy plaintext values, or replaces undecryptable ones with the default. */
    private suspend fun migrateHwid() {
        dataStore.edit { preferences ->
            preferences.migrateSecret(
                valueKey = KEY_HWID_VALUE,
                errorKey = KEY_HWID_STORAGE_ERROR,
                purpose = PURPOSE_HWID,
                fallback = AppSettings.DEFAULT_HWID,
            )
            preferences.migrateSecret(
                valueKey = KEY_HWID_PRESET_VALUE,
                errorKey = KEY_HWID_PRESET_STORAGE_ERROR,
                purpose = PURPOSE_PRESET,
                fallback = AppSettings.DEFAULT_PRESET_HWID,
            )
        }
    }

    private fun MutablePreferences.migrateSecret(
        valueKey: Preferences.Key<String>,
        errorKey: Preferences.Key<Boolean>,
        purpose: String,
        fallback: String,
    ) {
        val stored = this[valueKey] ?: return
        when (val read = readStored(stored, purpose)) {
            is StoredValue.Current -> Unit
            is StoredValue.Legacy -> reencrypt(valueKey, errorKey, purpose, read.value)
            StoredValue.Corrupt -> {
                this[errorKey] = true
                reencrypt(valueKey, errorKey, purpose, fallback)
            }
        }
    }

    private fun MutablePreferences.reencrypt(
        valueKey: Preferences.Key<String>,
        errorKey: Preferences.Key<Boolean>,
        purpose: String,
        value: String,
    ) {
        try {
            this[valueKey] = encodeSecret(purpose, cipher.encrypt(value, purpose))
        } catch (error: SecretCipherException) {
            // Keystore unavailable: keep the readable legacy value in memory and mark
            // the error; no new plaintext is ever written.
            this[errorKey] = true
        }
    }

    private fun Preferences.toAppSettings(storeError: Boolean): AppSettings {
        val hwid = readSecret(
            valueKey = KEY_HWID_VALUE,
            purpose = PURPOSE_HWID,
            fallback = AppSettings.DEFAULT_HWID,
            cache = customCache,
        )
        val preset = readSecret(
            valueKey = KEY_HWID_PRESET_VALUE,
            purpose = PURPOSE_PRESET,
            fallback = AppSettings.DEFAULT_PRESET_HWID,
            cache = presetCache,
        )
        return AppSettings(
            hwidMode = this[KEY_HWID_MODE].toHwidMode(),
            hwidValue = hwid.value,
            presetHwidValue = preset.value,
            hwidStorageError = storeError || (this[KEY_HWID_STORAGE_ERROR] ?: false) || hwid.failed,
            presetStorageError = storeError ||
                (this[KEY_HWID_PRESET_STORAGE_ERROR] ?: false) ||
                preset.failed,
            themeMode = this[KEY_THEME_MODE].toThemeMode(),
            dynamicColor = this[KEY_DYNAMIC_COLOR] ?: false,
            ipv6Mode = this[KEY_IPV6_MODE].toIpv6Mode()
                ?: this[KEY_IPV6_TUNNEL]?.let { if (it) Ipv6Mode.ON else Ipv6Mode.OFF }
                ?: Ipv6Mode.AUTO,
            healthCheck = this[KEY_HEALTH_CHECK] ?: false,
            watchdog = this[KEY_WATCHDOG] ?: true,
            mtu = AppSettings.normalizeMtu(this[KEY_MTU] ?: AppSettings.DEFAULT_MTU),
            // A stored MTU without a mode is the pre-release explicit slider
            // value: keep it manual instead of silently overriding the user.
            mtuMode = when {
                this[KEY_MTU_MODE] != null -> MtuMode.fromStorage(this[KEY_MTU_MODE])
                this[KEY_MTU] != null -> MtuMode.MANUAL
                else -> MtuMode.AUTO
            },
            dnsMode = DnsMode.fromStorage(this[KEY_DNS_MODE]),
            dohUrl = this[KEY_DOH_URL] ?: "",
            dnsQueryStrategy = DnsQueryStrategy.fromStorage(this[KEY_DNS_QUERY_STRATEGY]),
            routingMode = RoutingMode.fromStorage(this[KEY_ROUTING_MODE]),
            selectedApps = this[KEY_SELECTED_APPS] ?: emptySet(),
            lanBypass = this[KEY_LAN_BYPASS] ?: false,
            checkTimeoutSeconds = AppSettings.normalizeCheckTimeout(
                this[KEY_CHECK_TIMEOUT] ?: AppSettings.DEFAULT_CHECK_TIMEOUT,
            ),
            serverOrder = ServerOrder.fromStorage(this[KEY_SERVER_ORDER]),
            maxAttempts = AppSettings.normalizeMaxAttempts(
                this[KEY_MAX_ATTEMPTS] ?: AppSettings.DEFAULT_MAX_ATTEMPTS,
            ),
            muxEnabled = this[KEY_MUX_ENABLED] ?: false,
            muxConcurrency = AppSettings.normalizeMuxConcurrency(
                this[KEY_MUX_CONCURRENCY] ?: AppSettings.DEFAULT_MUX_CONCURRENCY,
            ),
            keepaliveSeconds = AppSettings.normalizeKeepalive(
                this[KEY_KEEPALIVE] ?: AppSettings.DEFAULT_KEEPALIVE,
            ),
            language = AppLanguage.fromStorage(this[KEY_LANGUAGE]),
            showSpeed = this[KEY_SHOW_SPEED] ?: true,
            compactList = this[KEY_COMPACT_LIST] ?: false,
            logLevel = LogLevel.fromStorage(this[KEY_LOG_LEVEL]),
            logServerSwitches = this[KEY_LOG_SERVER_SWITCHES] ?: false,
            autoModeFull = this[KEY_AUTO_MODE_FULL] ?: false,
            autoModeConsiderSpeed = this[KEY_AUTO_MODE_CONSIDER_SPEED] ?: true,
            whitelistMarker = this[KEY_WHITELIST_MARKER] ?: ServerWhitelist.DEFAULT_MARKER,
            whitelistLastResort = this[KEY_WHITELIST_LAST_RESORT] ?: true,
            whitelistOnMobile = this[KEY_WHITELIST_ON_MOBILE] ?: true,
        )
    }

    private fun Preferences.readSecret(
        valueKey: Preferences.Key<String>,
        purpose: String,
        fallback: String,
        cache: LastSecretCache,
    ): HwidRead {
        val stored = this[valueKey] ?: return HwidRead(value = fallback, failed = false)
        cache.get(stored)?.let { return HwidRead(value = it, failed = false) }
        return when (val read = readStored(stored, purpose)) {
            is StoredValue.Current -> {
                cache.put(stored, read.value)
                HwidRead(value = read.value, failed = false)
            }

            is StoredValue.Legacy -> HwidRead(value = read.value, failed = true)
            StoredValue.Corrupt -> HwidRead(value = fallback, failed = true)
        }
    }

    /**
     * Classifies a stored value without ever throwing: [StoredValue.Legacy] is
     * readable but must be re-encrypted (plaintext or pre-AAD ciphertext),
     * [StoredValue.Corrupt] is not readable at all.
     */
    private fun readStored(stored: String, purpose: String): StoredValue {
        if (!stored.startsWith(ENC_PREFIX)) return StoredValue.Legacy(stored)
        val body = stored.removePrefix(ENC_PREFIX)
        val separator = body.indexOf(':')
        if (separator < 0) {
            // First  revision: ciphertext without an AAD purpose.
            return try {
                StoredValue.Legacy(cipher.decryptLegacy(Base64.decode(body)))
            } catch (error: SecretCipherException) {
                StoredValue.Corrupt
            } catch (error: IllegalArgumentException) {
                StoredValue.Corrupt
            }
        }
        if (body.substring(0, separator) != purpose) return StoredValue.Corrupt
        return try {
            StoredValue.Current(
                cipher.decrypt(Base64.decode(body.substring(separator + 1)), purpose),
            )
        } catch (error: SecretCipherException) {
            StoredValue.Corrupt
        } catch (error: IllegalArgumentException) {
            StoredValue.Corrupt
        }
    }

    private fun encodeSecret(purpose: String, ciphertext: ByteArray): String =
        ENC_PREFIX + purpose + ":" + Base64.encode(ciphertext)

    private fun String?.toHwidMode(): HwidMode =
        HwidMode.entries.firstOrNull { it.name == this } ?: HwidMode.AUTO

    private fun String?.toThemeMode(): ThemeMode = ThemeMode.fromStorage(this)

    private fun String?.toIpv6Mode(): Ipv6Mode? =
        this?.let { value -> Ipv6Mode.entries.firstOrNull { it.name == value } }

    private data class HwidRead(val value: String, val failed: Boolean)

    private sealed interface StoredValue {
        data class Current(val value: String) : StoredValue

        /** Readable but not AAD-bound yet: plaintext or pre-AAD ciphertext. */
        data class Legacy(val value: String) : StoredValue

        data object Corrupt : StoredValue
    }

    /**
     * One-entry memo of the last successfully decrypted value. Keystore
     * decryption must not run again for every DataStore collection while the
     * stored ciphertext is unchanged.
     */
    private class LastSecretCache {
        @Volatile
        private var entry: Pair<String, String>? = null

        fun get(stored: String): String? = entry?.takeIf { it.first == stored }?.second

        fun put(stored: String, value: String) {
            entry = stored to value
        }
    }

    private companion object {
        const val TAG = "SettingsRepository"

        /** Versioned marker: `enc.v1:<purpose>:<base64>`. */
        const val ENC_PREFIX = "enc.v1:"

        const val PURPOSE_HWID = "hwid"
        const val PURPOSE_PRESET = "preset"

        val KEY_HWID_MODE = stringPreferencesKey("hwid_mode")
        val KEY_HWID_VALUE = stringPreferencesKey("hwid_value")
        val KEY_HWID_STORAGE_ERROR = booleanPreferencesKey("hwid_storage_error")
        val KEY_HWID_PRESET_VALUE = stringPreferencesKey("hwid_preset_value")
        val KEY_HWID_PRESET_STORAGE_ERROR = booleanPreferencesKey("hwid_preset_storage_error")
        val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
        val KEY_DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val KEY_IPV6_MODE = stringPreferencesKey("ipv6_mode")

        /** Legacy boolean of ; read once for the migration, then removed. */
        val KEY_IPV6_TUNNEL = booleanPreferencesKey("ipv6_tunnel")
        val KEY_IPV6_CAPABILITY = stringPreferencesKey("ipv6_capability")
        val KEY_HEALTH_CHECK = booleanPreferencesKey("health_check")
        val KEY_WATCHDOG = booleanPreferencesKey("watchdog")
        val KEY_MTU = intPreferencesKey("mtu")
        val KEY_MTU_MODE = stringPreferencesKey("mtu_mode")
        val KEY_DNS_MODE = stringPreferencesKey("dns_mode")
        val KEY_DOH_URL = stringPreferencesKey("doh_url")
        val KEY_DNS_QUERY_STRATEGY = stringPreferencesKey("dns_query_strategy")
        val KEY_ROUTING_MODE = stringPreferencesKey("routing_mode")
        val KEY_SELECTED_APPS = stringSetPreferencesKey("selected_apps")
        val KEY_LAN_BYPASS = booleanPreferencesKey("lan_bypass")
        val KEY_CHECK_TIMEOUT = intPreferencesKey("check_timeout_seconds")
        val KEY_SERVER_ORDER = stringPreferencesKey("server_order")
        val KEY_MAX_ATTEMPTS = intPreferencesKey("max_attempts")
        val KEY_MUX_ENABLED = booleanPreferencesKey("mux_enabled")
        val KEY_MUX_CONCURRENCY = intPreferencesKey("mux_concurrency")
        val KEY_KEEPALIVE = intPreferencesKey("keepalive_seconds")
        val KEY_LANGUAGE = stringPreferencesKey("language")
        val KEY_SHOW_SPEED = booleanPreferencesKey("show_speed")
        val KEY_COMPACT_LIST = booleanPreferencesKey("compact_list")
        val KEY_LOG_LEVEL = stringPreferencesKey("log_level")
        val KEY_LOG_SERVER_SWITCHES = booleanPreferencesKey("log_server_switches")
        val KEY_AUTO_MODE_FULL = booleanPreferencesKey("auto_mode_full")
        val KEY_AUTO_MODE_CONSIDER_SPEED = booleanPreferencesKey("auto_mode_consider_speed")
        val KEY_WHITELIST_MARKER = stringPreferencesKey("whitelist_marker")
        val KEY_WHITELIST_LAST_RESORT = booleanPreferencesKey("whitelist_last_resort")
        val KEY_WHITELIST_ON_MOBILE = booleanPreferencesKey("whitelist_on_mobile")
    }
}
