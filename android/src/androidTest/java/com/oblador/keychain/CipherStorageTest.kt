package com.oblador.keychain

import android.content.Context
import android.security.keystore.KeyInfo
import android.util.Base64
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.oblador.keychain.cipherStorage.*
import com.oblador.keychain.resultHandler.ResultHandlerNonInteractive
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.security.Key
import java.security.KeyStore
import java.security.spec.InvalidKeySpecException
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class CipherStorageTest {
  private lateinit var context: StorageTestContext
  private lateinit var reactContext: NativeTestContext
  private val aliases = mutableListOf<String>()
  private val jobs = mutableListOf<Job>()

  @Before fun setUp() {
    context = StorageTestContext(ApplicationProvider.getApplicationContext<Context>())
    reactContext = NativeTestContext(context)
  }

  @After fun tearDown() {
    jobs.forEach { runBlocking { it.cancelAndJoin() } }
    KeyStore.getInstance("AndroidKeyStore").apply {
      load(null)
      aliases.forEach { deleteEntry(it) }
    }
    CipherCache.clearCache()
    context.close()
  }

  private fun alias() = "keychain-test-${UUID.randomUUID()}".also { aliases.add(it) }
  private fun storage(): DataStorePrefsStorage {
    val job = SupervisorJob().also { jobs.add(it) }
    return DataStorePrefsStorage(context, CoroutineScope(Dispatchers.IO + job))
  }

  private fun encrypt(cipher: CipherStorage, alias: String): CipherStorage.EncryptionResult {
    val handler = ResultHandlerNonInteractive()
    cipher.encrypt(handler, alias, "test-user 🔑", "password 🔒\u0000secret", SecurityLevel.ANY)
    assertNull(handler.error)
    return requireNotNull(handler.encryptionResult)
  }

  @Test fun recordedCipherDecryptsAfterReopeningStorageAndCreatingANewCipher() {
    val first = storage()
    // CBC remains a supported reader even though new writes default to GCM.
    for (cipher in listOf(CipherStorageKeystoreAesCbc(reactContext), CipherStorageKeystoreAesGcm(reactContext, false))) {
      val service = alias()
      val entry = encrypt(cipher, service)
      if (cipher is CipherStorageKeystoreAesCbc) {
        // Previous releases wrote these literal keys and Base64 values to SharedPreferences.
        context.getSharedPreferences("RN_KEYCHAIN", Context.MODE_PRIVATE).edit()
          .putString("$service:u", Base64.encodeToString(entry.username, Base64.DEFAULT))
          .putString("$service:p", Base64.encodeToString(entry.password, Base64.DEFAULT))
          .putString("$service:c", "KeystoreAESCBC")
          .commit()
      } else {
        first.storeEncryptedEntry(service, entry)
      }
    }
    runBlocking { jobs.last().cancelAndJoin() }
    CipherCache.clearCache()
    val reopened = storage()
    for (service in aliases) {
      val entry = reopened.getEncryptedEntry(service)!!
      val cipher = when (entry.cipherStorageName) {
        "KeystoreAESCBC" -> CipherStorageKeystoreAesCbc(reactContext)
        "KeystoreAESGCM_NoAuth" -> CipherStorageKeystoreAesGcm(reactContext, false)
        else -> error("Unexpected recorded cipher: ${entry.cipherStorageName}")
      }
      val handler = ResultHandlerNonInteractive()
      cipher.decrypt(handler, service, entry.username!!, entry.password!!, SecurityLevel.ANY)
      assertNull(handler.error)
      assertEquals("test-user 🔑", handler.decryptionResult!!.username)
      assertEquals("password 🔒\u0000secret", handler.decryptionResult!!.password)
    }
  }

  @Test fun downgradeSaveAndReupgradeDecryptsTheCredentialSavedByTheOlderWriter() {
    val service = alias()
    val replacement = alias()
    val cipher = CipherStorageKeystoreAesGcm(reactContext, false)
    val entry = encrypt(cipher, replacement)
    // An early PR build kept the replacement alias in a separate preference.
    val draft = context.getSharedPreferences("RN_KEYCHAIN", Context.MODE_PRIVATE).edit()
      .putString("$service:c", entry.cipherName)
      .putString("$service:u", Base64.encodeToString(entry.username, Base64.DEFAULT))
      .putString("$service:p", Base64.encodeToString(entry.password, Base64.DEFAULT))
      .putString("$service:keyAlias", replacement)
    assertTrue(draft.commit())
    val current = storage()
    assertEquals(replacement, current.getEncryptedEntry(service)!!.keyAlias)
    current.storeEncryptedEntry(service, entry, keyAlias = replacement)
    assertEquals(replacement, current.getEncryptedEntry(service)!!.keyAlias)
    assertEquals(setOf(cipher.getCipherStorageName()), current.usedCipherNames)
    runBlocking { jobs.last().cancelAndJoin() }

    // v11 writes to the original service key and replaces only the preference fields it knows.
    val legacy = ResultHandlerNonInteractive()
    cipher.encrypt(legacy, service, "older writer", "after downgrade", SecurityLevel.ANY)
    val saved = requireNotNull(legacy.encryptionResult)
    val job = SupervisorJob().also { jobs.add(it) }
    val oldStore = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job)) {
      context.preferencesDataStoreFile("RN_KEYCHAIN")
    }
    runBlocking {
      oldStore.edit {
        it[stringPreferencesKey("$service:u")] = Base64.encodeToString(saved.username, Base64.DEFAULT)
        it[stringPreferencesKey("$service:p")] = Base64.encodeToString(saved.password, Base64.DEFAULT)
        it[stringPreferencesKey("$service:c")] = saved.cipherName
      }
      job.cancelAndJoin()
    }

    val upgraded = requireNotNull(storage().getEncryptedEntry(service))
    assertNull(upgraded.keyAlias)
    val read = ResultHandlerNonInteractive()
    cipher.decrypt(read, upgraded.keyAlias ?: service, upgraded.username!!, upgraded.password!!, SecurityLevel.ANY)
    assertEquals("after downgrade", requireNotNull(read.decryptionResult).password)
  }

  @Test fun temporaryKeyInfoFailurePreservesTheOriginalCredentialOnReadAndWrite() {
    val service = alias()
    val cipher = CipherStorageKeystoreAesGcm(reactContext, false)
    val entry = encrypt(cipher, service)
    val unavailable = object : CipherStorageKeystoreAesGcm(reactContext, false) {
      override fun getKeyInfo(key: Key): KeyInfo =
        throw InvalidKeySpecException("Keystore temporarily unavailable")
    }

    val read = ResultHandlerNonInteractive()
    unavailable.decrypt(read, service, entry.username, entry.password, SecurityLevel.ANY)
    assertNotNull(read.error)
    val write = ResultHandlerNonInteractive()
    unavailable.encrypt(write, service, "replacement", "password", SecurityLevel.ANY)
    assertNotNull(write.error)

    val recovered = ResultHandlerNonInteractive()
    cipher.decrypt(recovered, service, entry.username, entry.password, SecurityLevel.ANY)
    assertNull(recovered.error)
    assertEquals("password 🔒\u0000secret", recovered.decryptionResult!!.password)
  }

  @Test fun tamperingAndDeletedKeysFailWithoutReturningCredentials() {
    val cipher = CipherStorageKeystoreAesGcm(reactContext, false)
    val service = alias()
    val entry = encrypt(cipher, service)
    val modified = entry.password.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
    val tampered = ResultHandlerNonInteractive()
    cipher.decrypt(tampered, service, entry.username, modified, SecurityLevel.ANY)
    assertNotNull(tampered.error)
    assertNull(tampered.decryptionResult)
    // A failed operation must not poison subsequent valid reads.
    val recovered = ResultHandlerNonInteractive()
    cipher.decrypt(recovered, service, entry.username, entry.password, SecurityLevel.ANY)
    assertNull(recovered.error)
    assertNotNull(recovered.decryptionResult)
    cipher.removeKey(service)
    CipherCache.clearCache()
    val missingKey = ResultHandlerNonInteractive()
    CipherStorageKeystoreAesGcm(reactContext, false).decrypt(
      missingKey, service, entry.username, entry.password, SecurityLevel.ANY
    )
    assertNotNull(missingKey.error)
    assertNull(missingKey.decryptionResult)
    assertFalse(service in cipher.getAllKeys())
  }
}
