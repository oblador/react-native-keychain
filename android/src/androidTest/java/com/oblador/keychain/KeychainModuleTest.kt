package com.oblador.keychain

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.util.Base64
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.facebook.react.bridge.*
import com.facebook.react.soloader.OpenSourceMergedSoMapping
import com.facebook.soloader.SoLoader
import com.oblador.keychain.cipherStorage.CipherStorage.EncryptionResult
import com.oblador.keychain.cipherStorage.CipherStorageKeystoreAesGcm
import com.oblador.keychain.cipherStorage.CipherStorageKeystoreRsaEcb
import com.oblador.keychain.exceptions.KeyStoreAccessException
import com.oblador.keychain.resultHandler.ResultHandlerNonInteractive
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.security.Key
import java.security.KeyStore
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class KeychainModuleTest {
  private lateinit var context: StorageTestContext
  private lateinit var module: KeychainModule
  private val service = "keychain-module-${UUID.randomUUID()}"

  @Before fun setUp() {
    context = StorageTestContext(ApplicationProvider.getApplicationContext<Context>())
    SoLoader.init(context, OpenSourceMergedSoMapping)
    module = KeychainModule(NativeTestContext(context))
  }

  @After fun tearDown() {
    call { module.resetGenericPasswordForOptions(options(), it) }
    module.invalidate()
    KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(service) }
    context.close()
  }

  private fun options() = Arguments.createMap().apply { putString("service", service); putString("server", service) }
  private data class Rejected(val code: String?)
  private fun pending(action: (Promise) -> Unit): CompletableFuture<Any?> {
    val future = CompletableFuture<Any?>()
    action(PromiseImpl(
      Callback { args -> check(future.complete(args.firstOrNull())) { "Promise resolved twice" } },
      Callback { args -> check(future.complete(Rejected((args[0] as ReadableMap).getString("code")))) { "Promise rejected twice" } },
    ))
    return future
  }
  private fun call(action: (Promise) -> Unit): Any? = pending(action).get(10, TimeUnit.SECONDS)

  @Test fun bothCredentialApisPreserveMissingAndInvalidParameterResults() {
    for (internet in listOf(false, true)) {
      assertEquals(false, call {
        if (internet) module.getInternetCredentialsForServer(service, null, it)
        else module.getGenericPasswordForOptions(options(), it)
      })
      assertEquals(Rejected("E_INVALID_PARAMETERS"), call {
        if (internet) module.setInternetCredentialsForServer(service, "", "password", null, it)
        else module.setGenericPasswordForOptions(options(), "", "password", it)
      })
      assertEquals(false, call {
        if (internet) module.hasInternetCredentialsForOptions(options(), it)
        else module.hasGenericPasswordForOptions(options(), it)
      })
    }
  }

  @Test fun decryptionFailureWithoutAMessageRejectsWithTheOriginalErrorCode() {
    val options = options().apply { putString("storage", "KeystoreAESGCM_NoAuth") }
    assertTrue(call { module.setGenericPasswordForOptions(options, "user", "original", it) } is ReadableMap)
    val faulty = object : CipherStorageKeystoreAesGcm(NativeTestContext(context), false) {
      override fun decryptBytes(key: Key, bytes: ByteArray): String {
        throw KeyStoreAccessException(null)
      }
    }
    module.addCipherStorageToMap(faulty)
    assertEquals(Rejected("E_STORAGE_ACCESS_ERROR"), call { module.getGenericPasswordForOptions(options, it) })
  }

  @Test fun concurrentWritesKeepCredentialPairsTogetherAndResetIsIdempotent() {
    val writes = (1..4).map { index -> pending {
      module.setGenericPasswordForOptions(options(), "user-$index", "password-$index", it)
    } }
    writes.forEach { assertTrue(it.get(10, TimeUnit.SECONDS) is ReadableMap) }
    val value = call { module.getGenericPasswordForOptions(options(), it) } as ReadableMap
    val index = value.getString("username")!!.removePrefix("user-")
    assertTrue(value.getString("password") == "password-$index")
    repeat(2) { assertEquals(true, call { module.resetGenericPasswordForOptions(options(), it) }) }
    assertEquals(false, call { module.getGenericPasswordForOptions(options(), it) })
  }

  @Test fun softwareSecurityRequestRoundTripsAndReportsTheRecordedCipher() {
    for (cipher in listOf("KeystoreAESCBC", "KeystoreAESGCM_NoAuth")) {
      val options = options().apply { putString("storage", cipher); putString("securityLevel", "SECURE_SOFTWARE") }
      val saved = call { module.setGenericPasswordForOptions(options, "user", "password", it) } as ReadableMap
      assertEquals(cipher, saved.getString("storage"))
      // The read deliberately omits the storage option.
      val read = call { module.getGenericPasswordForOptions(options(), it) } as ReadableMap
      assertEquals(cipher, read.getString("storage"))
      assertTrue(read.getString("password") == "password")
    }
  }

  @Test fun rotatingTheDefaultCredentialPreservesANamedServiceSharingItsLegacyKey() {
    val cipher = "KeystoreAESGCM_NoAuth"
    val default = Arguments.createMap().apply { putString("storage", cipher) }
    val named = Arguments.createMap().apply { putString("service", cipher); putString("storage", cipher) }
    try {
      val legacyCipher = CipherStorageKeystoreAesGcm(NativeTestContext(context), false)
      val prefs = context.getSharedPreferences("RN_KEYCHAIN", Context.MODE_PRIVATE).edit()
      for ((service, password) in listOf("" to "first", cipher to "second")) {
        val handler = ResultHandlerNonInteractive()
        legacyCipher.encrypt(handler, service, "user", password, SecurityLevel.ANY)
        val result = requireNotNull(handler.encryptionResult)
        prefs.putString("$service:c", cipher)
          .putString("$service:u", Base64.encodeToString(result.username, Base64.DEFAULT))
          .putString("$service:p", Base64.encodeToString(result.password, Base64.DEFAULT))
      }
      assertTrue(prefs.commit())
      default.putString("storage", "KeystoreAESCBC")
      assertTrue(call { module.setGenericPasswordForOptions(default, "default", "updated", it) } is ReadableMap)

      val kept = call { module.getGenericPasswordForOptions(named, it) } as ReadableMap
      assertEquals("second", kept.getString("password"))
      assertEquals(true, call { module.resetGenericPasswordForOptions(named, it) })
      val rotated = call { module.getGenericPasswordForOptions(default, it) } as ReadableMap
      assertEquals("updated", rotated.getString("password"))
    } finally {
      call { module.resetGenericPasswordForOptions(default, it) }
      call { module.resetGenericPasswordForOptions(named, it) }
    }
  }

  @Test fun writingANewCredentialDoesNotReplaceAnExistingUnownedAlias() {
    val existingCipher = CipherStorageKeystoreAesGcm(NativeTestContext(context), false)
    val existing = ResultHandlerNonInteractive()
    existingCipher.encrypt(existing, service, "other", "original", SecurityLevel.ANY)
    val ciphertext = requireNotNull(existing.encryptionResult)

    val options = options().apply { putString("storage", "KeystoreAESCBC") }
    assertTrue(call { module.setGenericPasswordForOptions(options, "user", "new", it) } is ReadableMap)
    assertEquals("new", (call { module.getGenericPasswordForOptions(options, it) } as ReadableMap).getString("password"))
    assertEquals(true, call { module.resetGenericPasswordForOptions(options, it) })
    val preserved = ResultHandlerNonInteractive()
    existingCipher.decrypt(preserved, service, ciphertext.username, ciphertext.password, SecurityLevel.ANY)
    assertEquals("original", requireNotNull(preserved.decryptionResult).password)
  }

  @Test fun failedCipherChangeLeavesTheOriginalPasswordReadable() {
    assertTrue(call { module.setGenericPasswordForOptions(options(), "old", "original", it) } is ReadableMap)
    val rsa = options().apply { putString("storage", "KeystoreRSAECB") }
    // A 2048-bit RSA key cannot encrypt this password.
    assertTrue(call { module.setGenericPasswordForOptions(rsa, "new", "x".repeat(512), it) } is Rejected)
    val original = call { module.getGenericPasswordForOptions(options(), it) } as ReadableMap
    assertEquals("original", original.getString("password"))
  }

  @Test fun storedCredentialsWithAMissingKeyRejectBothReadsAndLeaveTheAliasAbsent() {
    assertTrue(call { module.setGenericPasswordForOptions(options(), "old", "original", it) } is ReadableMap)
    val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(service) }
    assertEquals(Rejected("E_STORAGE_ACCESS_ERROR"), call { module.getGenericPasswordForOptions(options(), it) })
    assertEquals(Rejected("E_STORAGE_ACCESS_ERROR"), call { module.getInternetCredentialsForServer(service, null, it) })
    assertFalse(keyStore.containsAlias(service))
    assertEquals(true, call { module.hasGenericPasswordForOptions(options(), it) })
    assertTrue(call { module.setGenericPasswordForOptions(options(), "user", "new sign-in", it) } is ReadableMap)
    assertEquals("new sign-in", (call { module.getGenericPasswordForOptions(options(), it) } as ReadableMap).getString("password"))
  }

  @Test fun explicitOverwriteReplacesOnlyAPermanentlyInvalidatedKeyAfterLookupFailure() {
    val options = options().apply { putString("storage", "KeystoreAESGCM_NoAuth") }
    val healthy = CipherStorageKeystoreAesGcm(NativeTestContext(context), false)
    val before = healthy.getAllKeys()
    for (invalidation in listOf(null, KeyPermanentlyInvalidatedException())) {
      module.addCipherStorageToMap(healthy)
      assertTrue(call { module.setGenericPasswordForOptions(options, "user", "original", it) } is ReadableMap)
      var providerUnavailable = true
      val faulty = object : CipherStorageKeystoreAesGcm(NativeTestContext(context), false) {
        override fun readKey(alias: String): Key? {
          if (alias == service || providerUnavailable) {
            throw UnrecoverableKeyException("Key unavailable").apply {
              if (alias == service) initCause(invalidation)
            }
          }
          return super.readKey(alias)
        }
      }
      module.addCipherStorageToMap(faulty)
      val readError = if (invalidation == null) "E_STORAGE_ACCESS_ERROR" else "E_AUTH_INVALIDATED"
      assertEquals(Rejected(readError), call { module.getGenericPasswordForOptions(options, it) })
      assertEquals(Rejected("E_STORAGE_ACCESS_ERROR"), call {
        module.setGenericPasswordForOptions(options, "user", "discarded", it)
      })
      assertEquals(before + service, healthy.getAllKeys())
      module.addCipherStorageToMap(healthy)
      assertEquals("original", (call { module.getGenericPasswordForOptions(options, it) } as ReadableMap).getString("password"))

      providerUnavailable = false // Only lookup of the original alias still fails.
      module.addCipherStorageToMap(faulty)
      if (invalidation == null) {
        assertEquals(Rejected("E_STORAGE_ACCESS_ERROR"), call {
          module.setGenericPasswordForOptions(options, "user", "discarded", it)
        })
        module.addCipherStorageToMap(healthy)
        assertEquals("original", (call { module.getGenericPasswordForOptions(options, it) } as ReadableMap).getString("password"))
      }
      assertTrue(call { module.setGenericPasswordForOptions(options, "user", "new sign-in", it) } is ReadableMap)
      assertEquals("new sign-in", (call { module.getGenericPasswordForOptions(options, it) } as ReadableMap).getString("password"))
      assertEquals(invalidation == null, service in healthy.getAllKeys())
      assertEquals(true, call { module.resetGenericPasswordForOptions(options, it) })
      assertEquals(before, healthy.getAllKeys())
    }
  }

  @Test fun overwritePreservesTheOriginalKeyWhenInspectionFails() {
    val options = options().apply {
      putString("storage", "KeystoreAESGCM_NoAuth")
      putString("securityLevel", "SECURE_SOFTWARE")
    }
    assertTrue(call { module.setGenericPasswordForOptions(options, "user", "original", it) } is ReadableMap)
    val faulty = object : CipherStorageKeystoreAesGcm(NativeTestContext(context), false) {
      override fun getKeyInfo(key: Key): KeyInfo {
        val info = super.getKeyInfo(key)
        if (info.keystoreAlias == service) throw ProviderException("Metadata unavailable")
        return info
      }
    }
    module.addCipherStorageToMap(faulty)
    assertEquals(Rejected("E_STORAGE_ACCESS_ERROR"), call {
      module.setGenericPasswordForOptions(options, "user", "discarded", it)
    })
    module.addCipherStorageToMap(CipherStorageKeystoreAesGcm(NativeTestContext(context), false))
    assertEquals("original", (call { module.getGenericPasswordForOptions(options, it) } as ReadableMap).getString("password"))
    assertTrue(service in faulty.getAllKeys())
  }

  @Test fun cipherFailureAfterSuccessfulKeyInspectionPreservesTheCredential() {
    val options = options().apply { putString("storage", "KeystoreAESGCM_NoAuth") }
    assertTrue(call { module.setGenericPasswordForOptions(options, "user", "original", it) } is ReadableMap)
    val cipher = object : CipherStorageKeystoreAesGcm(NativeTestContext(context), false) {
      override fun decryptBytes(key: Key, bytes: ByteArray): String =
        throw ProviderException("Cipher unavailable")

      override fun encryptString(key: Key, value: String): ByteArray =
        throw ProviderException("Cipher unavailable")
    }
    module.addCipherStorageToMap(cipher)
    val before = cipher.getAllKeys()
    assertTrue(call { module.getGenericPasswordForOptions(options, it) } is Rejected)
    assertTrue(call { module.setGenericPasswordForOptions(options, "user", "discarded", it) } is Rejected)
    assertEquals(before, cipher.getAllKeys())
    module.addCipherStorageToMap(CipherStorageKeystoreAesGcm(NativeTestContext(context), false))
    assertEquals("original", (call { module.getGenericPasswordForOptions(options, it) } as ReadableMap).getString("password"))
  }

  @Test fun existenceChecksRejectUnreadableStorage() {
    val file = context.preferencesDataStoreFile("RN_KEYCHAIN")
    file.parentFile!!.mkdirs()
    file.writeBytes(byteArrayOf(0))
    assertEquals(Rejected("E_STORAGE_ACCESS_ERROR"), call { module.hasGenericPasswordForOptions(options(), it) })
    assertEquals(Rejected("E_STORAGE_ACCESS_ERROR"), call { module.hasInternetCredentialsForOptions(options(), it) })
  }

  @Test fun failedRenameDiscardsTheUncommittedKeyAndDoesNotExposeCachedCredentials() {
    assertEquals(false, call { module.hasGenericPasswordForOptions(options(), it) })
    val file = context.preferencesDataStoreFile("RN_KEYCHAIN")
    val scratch = File("$file.tmp")
    val parent = file.parentFile!!
    parent.mkdirs()
    // Let DataStore write its temporary file, but prevent its final rename.
    assertTrue(scratch.createNewFile())
    assertTrue(parent.setWritable(false, false))
    try {
      assertEquals(Rejected("E_STORAGE_ACCESS_ERROR"), call {
        module.setGenericPasswordForOptions(options(), "user", "saved", it)
      })
    } finally {
      parent.setWritable(true)
      scratch.delete()
    }
    assertEquals(false, call { module.getGenericPasswordForOptions(options(), it) })
    assertFalse(KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias(service))
    assertEquals(true, call { module.resetGenericPasswordForOptions(options(), it) })
    assertEquals(false, call { module.hasGenericPasswordForOptions(options(), it) })
  }

  @Test fun ioExceptionAfterCommitPreservesBothFirstAndReplacementKeys() {
    module.invalidate()
    module = KeychainModule(NativeTestContext(context)) { scope ->
      val storage = DataStorePrefsStorage(context, scope)
      object : PrefsStorageBase by storage {
        override fun storeEncryptedEntry(
          service: String, encryptionResult: EncryptionResult, authenticators: Int?,
          credentialKind: String?, keyAlias: String?,
        ): PrefsStorageBase.KeyCleanup? {
          storage.storeEncryptedEntry(service, encryptionResult, authenticators, credentialKind, keyAlias)
          throw IOException("Injected after DataStore committed")
        }
      }
    }
    for (cipher in listOf("KeystoreAESGCM_NoAuth", "KeystoreAESCBC")) {
      val options = options().apply { putString("storage", cipher) }
      assertEquals(Rejected("E_STORAGE_ACCESS_ERROR"), call {
        module.setGenericPasswordForOptions(options, "user", "saved", it)
      })
      val read = call { module.getGenericPasswordForOptions(options, it) } as ReadableMap
      assertEquals(cipher, read.getString("storage"))
      assertEquals("saved", read.getString("password"))
    }
  }

  @Test fun failedKeyCleanupIsRetriedAfterReopeningWithoutLosingTheReplacement() {
    val cipher = object : CipherStorageKeystoreAesGcm(NativeTestContext(context), false) {
      override fun removeKey(alias: String, retiredAt: Long?) = throw KeyStoreAccessException("Keystore unavailable")
    }
    module.addCipherStorageToMap(cipher)
    val initial = options().apply { putString("storage", cipher.getCipherStorageName()) }
    assertTrue(call { module.setGenericPasswordForOptions(initial, "user", "old", it) } is ReadableMap)
    val options = options().apply { putString("storage", "KeystoreAESCBC") }
    val replacement = call { module.setGenericPasswordForOptions(options, "user", "new", it) } as ReadableMap
    assertEquals("KeystoreAESCBC", replacement.getString("storage"))
    assertTrue(service in cipher.getAllKeys())
    module.invalidate()
    module = KeychainModule(NativeTestContext(context))
    assertEquals("new", (call { module.getGenericPasswordForOptions(options, it) } as ReadableMap).getString("password"))
    assertTrue(call { module.setGenericPasswordForOptions(options, "user", "updated", it) } is ReadableMap)
    assertFalse(service in cipher.getAllKeys())
    assertEquals("updated", (call { module.getGenericPasswordForOptions(options, it) } as ReadableMap).getString("password"))
  }

  @Test fun resetOfPartialRecordOnlyRemovesAnExplicitReplacementKey() {
    val cipher = CipherStorageKeystoreAesGcm(NativeTestContext(context), false)
    val rotated = "RNKeychain-replacement-${UUID.randomUUID()}"
    val unrelated = "RNKeychain-replacement-${UUID.randomUUID()}"
    try {
      for (alias in listOf(service, rotated, unrelated)) {
        cipher.generateKeyAndStoreUnderAlias(alias, SecurityLevel.ANY)
      }
      assertTrue(context.getSharedPreferences("RN_KEYCHAIN", Context.MODE_PRIVATE).edit()
        .putString("$service:c", "${cipher.getCipherStorageName()}:$rotated")
        .putString("$service:u", "AQ==")
        .commit())
      assertEquals(false, call { module.hasGenericPasswordForOptions(options(), it) })
      assertEquals(true, call { module.resetGenericPasswordForOptions(options(), it) })
      assertTrue(service in cipher.getAllKeys())
      assertTrue(unrelated in cipher.getAllKeys())
      assertFalse(rotated in cipher.getAllKeys())
    } finally {
      cipher.removeKey(rotated)
      cipher.removeKey(unrelated)
    }
  }

  @Test fun cleanupRetryLeavesAReusedAliasAlone() {
    val cipher = object : CipherStorageKeystoreAesGcm(NativeTestContext(context), false) {
      override fun removeKey(alias: String, retiredAt: Long?) {
        super.removeKey(alias, retiredAt)
        throw KeyStoreAccessException("Could not confirm deletion")
      }
    }
    module.addCipherStorageToMap(cipher)
    val options = options().apply { putString("storage", cipher.getCipherStorageName()) }
    assertTrue(call { module.setGenericPasswordForOptions(options, "user", "old", it) } is ReadableMap)
    assertEquals(true, call { module.resetGenericPasswordForOptions(options, it) })
    assertFalse(service in cipher.getAllKeys())
    val other = CipherStorageKeystoreAesGcm(NativeTestContext(context), false)
    other.generateKeyAndStoreUnderAlias(service, SecurityLevel.ANY)
    module.addCipherStorageToMap(other)
    assertEquals(true, call { module.resetGenericPasswordForOptions(options, it) })
    assertTrue(service in other.getAllKeys())
  }

  @Test fun rsaOverwriteReplacesAPairWhosePublicKeyStillEncryptsAfterPrivateKeyInvalidation() {
    val options = options().apply { putString("storage", "KeystoreRSAECB") }
    var invalidated = false
    val rsa = object : CipherStorageKeystoreRsaEcb(NativeTestContext(context)) {
      // Instrumentation runs before PIN enrollment. Use real RSA keys and inject only the
      // private-operation failure; Detox covers protected overwrites with an expired auth window.
      override fun isAuthSupported() = false
      override fun getKeyGenSpecBuilder(alias: String): KeyGenParameterSpec.Builder =
        super.getKeyGenSpecBuilder(alias).setUserAuthenticationRequired(false)

      override fun decryptBytes(key: Key, bytes: ByteArray): String {
        if (invalidated && getKeyInfo(key).keystoreAlias == service) throw KeyPermanentlyInvalidatedException()
        return super.decryptBytes(key, bytes)
      }
    }
    module.addCipherStorageToMap(rsa)
    val before = rsa.getAllKeys()
    assertTrue(call { module.setGenericPasswordForOptions(options, "user", "original", it) } is ReadableMap)
    assertTrue(call { module.setGenericPasswordForOptions(options, "user", "healthy overwrite", it) } is ReadableMap)
    assertEquals(before + service, rsa.getAllKeys())
    invalidated = true
    assertEquals(Rejected("E_AUTH_INVALIDATED"), call { module.getGenericPasswordForOptions(options, it) })
    assertTrue(call { module.setGenericPasswordForOptions(options, "user", "new sign-in", it) } is ReadableMap)
    assertEquals("new sign-in", (call { module.getGenericPasswordForOptions(options, it) } as ReadableMap).getString("password"))
    assertFalse(service in rsa.getAllKeys())
    assertEquals(true, call { module.resetGenericPasswordForOptions(options, it) })
    assertEquals(before, rsa.getAllKeys())
  }

  @Test fun malformedCiphertextDoesNotBlockOverwriteOrReset() {
    val cipher = CipherStorageKeystoreAesGcm(NativeTestContext(context), false)
    val cipherName = cipher.getCipherStorageName()
    val server = "$service-server"
    val rotated = "RNKeychain-replacement-${UUID.randomUUID()}"
    val serverOptions = options().apply { putString("server", server) }
    try {
      val prefs = context.getSharedPreferences("RN_KEYCHAIN", Context.MODE_PRIVATE).edit()
      for ((record, alias) in listOf(service to service, server to rotated)) {
        val handler = ResultHandlerNonInteractive()
        cipher.encrypt(handler, alias, "user", "original", SecurityLevel.ANY)
        assertNotNull(handler.encryptionResult)
        prefs.putString("$record:c", if (record == service) cipherName else "$cipherName:$alias")
          .putString("$record:u", if (record == service) "A" else "AQ==")
          .putString("$record:p", if (record == service) "Ag==" else "A")
      }
      assertTrue(prefs.commit())
      assertEquals(Rejected("E_STORAGE_ACCESS_ERROR"), call { module.getGenericPasswordForOptions(options(), it) })
      assertEquals(Rejected("E_STORAGE_ACCESS_ERROR"), call { module.getInternetCredentialsForServer(server, null, it) })
      assertEquals(true, call { module.hasGenericPasswordForOptions(options(), it) })
      assertEquals(true, call { module.hasInternetCredentialsForOptions(serverOptions, it) })
      assertTrue(call { module.setGenericPasswordForOptions(options(), "user", "recovered", it) } is ReadableMap)
      assertEquals(true, call { module.resetInternetCredentialsForOptions(serverOptions, it) })
      assertFalse(rotated in cipher.getAllKeys())
      assertEquals(false, call { module.getInternetCredentialsForServer(server, null, it) })
      assertEquals("recovered", (call { module.getGenericPasswordForOptions(options(), it) } as ReadableMap).getString("password"))
    } finally {
      cipher.removeKey(rotated)
    }
  }

  @Test fun invalidationAtEncryptionRetriesOnlyForAnExistingKeyAndCleansUpFailedNewKeys() {
    val options = options().apply { putString("storage", "KeystoreAESGCM_NoAuth") }
    var failEveryKey = true
    val faulty = object : CipherStorageKeystoreAesGcm(NativeTestContext(context), false) {
      override fun encryptString(key: Key, value: String): ByteArray {
        if (failEveryKey || getKeyInfo(key).keystoreAlias == service) throw KeyPermanentlyInvalidatedException()
        return super.encryptString(key, value)
      }
    }
    module.addCipherStorageToMap(faulty)
    val before = faulty.getAllKeys()
    assertEquals(Rejected("E_AUTH_INVALIDATED"), call {
      module.setGenericPasswordForOptions(options, "user", "first", it)
    })
    assertEquals(before, faulty.getAllKeys())
    assertEquals(false, call { module.hasGenericPasswordForOptions(options(), it) })

    module.addCipherStorageToMap(CipherStorageKeystoreAesGcm(NativeTestContext(context), false))
    assertTrue(call { module.setGenericPasswordForOptions(options, "user", "original", it) } is ReadableMap)
    assertTrue(call { module.setGenericPasswordForOptions(options, "user", "updated", it) } is ReadableMap)
    assertEquals(before + service, faulty.getAllKeys())

    module.addCipherStorageToMap(faulty)
    assertEquals(Rejected("E_AUTH_INVALIDATED"), call {
      module.setGenericPasswordForOptions(options, "user", "discarded", it)
    })
    assertEquals(before + service, faulty.getAllKeys())
    assertEquals("updated", (call { module.getGenericPasswordForOptions(options, it) } as ReadableMap).getString("password"))
    failEveryKey = false
    assertTrue(call { module.setGenericPasswordForOptions(options, "user", "new sign-in", it) } is ReadableMap)
    assertEquals("new sign-in", (call { module.getGenericPasswordForOptions(options, it) } as ReadableMap).getString("password"))
    assertEquals(true, call { module.resetGenericPasswordForOptions(options, it) })
    assertEquals(before, faulty.getAllKeys())
  }

  @Test fun unknownCipherRecordsRejectInsteadOfReportingMissing() {
    // DataStore's migration is lazy. Seed the previous on-disk format before the first read.
    context.getSharedPreferences("RN_KEYCHAIN", Context.MODE_PRIVATE).edit()
      .putString("$service:u", "AQ==")
      .putString("$service:p", "Ag==")
      .putString("$service:c", "UnknownCipher")
      .commit()
    assertEquals(Rejected("E_STORAGE_ACCESS_ERROR"), call {
      module.getGenericPasswordForOptions(options(), it)
    })
    assertEquals(Rejected("E_STORAGE_ACCESS_ERROR"), call {
      module.getInternetCredentialsForServer(service, null, it)
    })
  }

  @Test fun hardwareSecurityRequirementIsNeverSilentlyDowngraded() {
    val supported = call { module.getSecurityLevel(null, it) }
    val options = options().apply { putString("securityLevel", "SECURE_HARDWARE") }
    val result = call { module.setGenericPasswordForOptions(options, "user", "password", it) }
    if (supported == "SECURE_HARDWARE") {
      assertTrue(result is ReadableMap)
      assertTrue(call { module.getGenericPasswordForOptions(options(), it) } is ReadableMap)
    } else {
      assertEquals(Rejected("E_INVALID_PARAMETERS"), result)
      assertEquals(false, call { module.hasGenericPasswordForOptions(options(), it) })
    }
  }
}
