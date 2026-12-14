package com.oblador.keychain

import android.content.Context
import android.util.Base64
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.SharedPreferencesMigration
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.oblador.keychain.PrefsStorageBase.Companion.KEYCHAIN_DATA
import com.oblador.keychain.PrefsStorageBase.Companion.getKeyForCipherStorage
import com.oblador.keychain.PrefsStorageBase.Companion.getKeyForPassword
import com.oblador.keychain.PrefsStorageBase.Companion.getKeyForUsername
import com.oblador.keychain.PrefsStorageBase.Companion.isKeyForCipherStorage
import com.oblador.keychain.PrefsStorageBase.KeyCleanup
import com.oblador.keychain.PrefsStorageBase.KeyReference
import com.oblador.keychain.PrefsStorageBase.ResultSet
import com.oblador.keychain.PrefsStorageBase.RetiredKey
import com.oblador.keychain.cipherStorage.CipherStorage
import com.oblador.keychain.exceptions.KeyStoreAccessException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.IOException

class DataStorePrefsStorage(
  reactContext: Context,
  private val coroutineScope: CoroutineScope,
) : PrefsStorageBase {

  private val Context.prefs: DataStore<Preferences> by preferencesDataStore(
    name = KEYCHAIN_DATA,
    produceMigrations = ::sharedPreferencesMigration,
    scope = coroutineScope,
  )
  private val prefs: DataStore<Preferences> = reactContext.prefs
  private val retiredKeys = stringSetPreferencesKey("RNKeychain-retired-keys")
  private var verifyCache = false

  private val prefsData: Preferences get() = callSuspendable {
    val cached = prefs.data.first()
    if (!verifyCache) return@callSuspendable cached
    // DataStore 1.2.1 can publish an edit to the cache before the final file rename.
    // A no-op transaction reads the persisted snapshot even if that rename failed.
    val persisted = prefs.updateData { it }
    verifyCache = cached != persisted
    persisted
  }

  private fun sharedPreferencesMigration(context: Context): List<DataMigration<Preferences>> {
    return listOf(SharedPreferencesMigration(context, KEYCHAIN_DATA))
  }

  private fun Preferences.keyReference(service: String): KeyReference? {
    val cipher = this[stringPreferencesKey(getKeyForCipherStorage(service))] ?: return null
    return KeyReference(
      cipher.substringBefore(':'),
      // Early builds of this change stored the alias in a separate preference.
      if (':' in cipher) cipher.substringAfter(':') else this[stringPreferencesKey("$service:keyAlias")],
    )
  }

  private fun Preferences.hasPayload(service: String) =
    contains(stringPreferencesKey(getKeyForUsername(service))) &&
      contains(stringPreferencesKey(getKeyForPassword(service)))

  override fun getKeyReference(service: String): KeyReference? =
    prefsData.run { if (hasPayload(service)) keyReference(service) else null }

  private fun Preferences.keyReferences(): Map<String, KeyReference> {
    // Include partial entries when checking whether another record still uses a key.
    return asMap().keys.mapNotNull { key ->
      if (!isKeyForCipherStorage(key.name)) return@mapNotNull null
      val service = key.name.removeSuffix(":c")
      keyReference(service)?.let { service to it }
    }.toMap()
  }

  private fun RetiredKey.encode() = "$retiredAt:$cipherStorageName:$alias"

  private fun editEntry(service: String, edit: (MutablePreferences) -> Unit): KeyCleanup? {
    val committed = editPreferences { snapshot ->
      val old = snapshot.keyReference(service)
      // Only a complete record establishes ownership of an implicit service alias.
      val owned = old?.keyAlias?.let { CipherStorage.KeyForWrite.isReplacement(it) }
        ?: snapshot.hasPayload(service)
      edit(snapshot)
      if (old != null && owned && old != snapshot.keyReference(service)) {
        // Record the old alias atomically with the replacement or reset. A crash
        // before Keystore deletion leaves enough information for the next write.
        val retired = RetiredKey(old.cipherStorageName, old.keyAlias ?: service, System.currentTimeMillis())
        snapshot[retiredKeys] = snapshot[retiredKeys].orEmpty() + retired.encode()
      }
    }
    val pending = committed[retiredKeys] ?: return null
    val keys = pending.mapNotNullTo(mutableSetOf()) {
      val fields = it.split(':', limit = 3) // Service names can contain colons.
      if (fields.size != 3) return@mapNotNullTo null
      RetiredKey(fields[1], fields[2], fields[0].toLongOrNull() ?: return@mapNotNullTo null)
    }
    return KeyCleanup(keys, committed.keyReferences())
  }

  override fun forgetRetiredKeys(keys: Set<RetiredKey>) {
    editPreferences {
      val remaining = it[retiredKeys].orEmpty() - keys.map { key -> key.encode() }.toSet()
      if (remaining.isEmpty()) it.remove(retiredKeys) else it[retiredKeys] = remaining
    }
  }

  private fun editPreferences(edit: (MutablePreferences) -> Unit): Preferences =
    try {
      callSuspendable { prefs.edit { edit(it) } }
    } catch (e: IOException) {
      verifyCache = true
      throw e
    }

  override fun getEncryptedEntry(service: String): ResultSet? {
    val snapshot = prefsData
    val username = snapshot[stringPreferencesKey(getKeyForUsername(service))] ?: return null
    val password = snapshot[stringPreferencesKey(getKeyForPassword(service))] ?: return null
    val key = snapshot.keyReference(service) ?: return null
    return try {
      ResultSet(
        key.cipherStorageName,
        Base64.decode(username, Base64.DEFAULT),
        Base64.decode(password, Base64.DEFAULT),
        snapshot[intPreferencesKey("$service:a")],
        key.keyAlias,
      )
    } catch (e: IllegalArgumentException) {
      throw KeyStoreAccessException("Invalid Base64 in the stored credential", e)
    }
  }

  override fun getAllServices(): Set<String> = CredentialMetadata.services(prefsData)

  override fun getInternetServers(includeLegacy: Boolean): Set<String> =
    CredentialMetadata.internetServers(prefsData, includeLegacy)

  override fun removeEntry(service: String): KeyCleanup? {
    val keyForUsername = stringPreferencesKey(getKeyForUsername(service))
    val keyForPassword = stringPreferencesKey(getKeyForPassword(service))
    val keyForCipherStorage = stringPreferencesKey(getKeyForCipherStorage(service))
    return editEntry(service) {
      it.remove(keyForUsername)
      it.remove(keyForPassword)
      it.remove(keyForCipherStorage)
      it.remove(intPreferencesKey("$service:a"))
      it.remove(stringPreferencesKey("$service:k"))
      it.remove(stringPreferencesKey("$service:keyAlias"))
    }
  }

  override fun storeEncryptedEntry(
    service: String,
    encryptionResult: CipherStorage.EncryptionResult,
    authenticators: Int?,
    credentialKind: String?,
    keyAlias: String?,
  ): KeyCleanup? {
    val keyForUsername = stringPreferencesKey(getKeyForUsername(service))
    val keyForPassword = stringPreferencesKey(getKeyForPassword(service))
    val keyForCipherStorage = stringPreferencesKey(getKeyForCipherStorage(service))
    return editEntry(service) {
      it[keyForUsername] = Base64.encodeToString(encryptionResult.username, Base64.DEFAULT)
      it[keyForPassword] = Base64.encodeToString(encryptionResult.password, Base64.DEFAULT)
      // Every supported writer replaces :c, including older versions that use the service key.
      val cipher = encryptionResult.cipherName
      it[keyForCipherStorage] = if (keyAlias == null) cipher else "$cipher:$keyAlias"
      it.remove(stringPreferencesKey("$service:keyAlias"))
      val authKey = intPreferencesKey("$service:a")
      if (authenticators == null) it.remove(authKey) else it[authKey] = authenticators
      val kindKey = stringPreferencesKey("$service:k")
      if (credentialKind == null) it.remove(kindKey) else it[kindKey] = credentialKind
    }
  }

  override val usedCipherNames: Set<String?>
    get() {
      val result: MutableSet<String?> = HashSet()
      val snapshot = prefsData
      val keys = snapshot.asMap().keys.map { it.name }
      for (key in keys) {
        if (isKeyForCipherStorage(key)) {
          val cipher = snapshot[stringPreferencesKey(key)]
          result.add(cipher?.substringBefore(':'))
        }
      }
      return result
    }

  private fun <T> callSuspendable(block: suspend () -> T): T {
    return runBlocking(coroutineScope.coroutineContext) {
      block()
    }
  }

}
