package com.oblador.keychain

import android.content.Context
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.facebook.react.bridge.*
import com.facebook.react.soloader.OpenSourceMergedSoMapping
import com.facebook.soloader.SoLoader
import com.oblador.keychain.cipherStorage.CipherStorageKeystoreAesGcm
import com.oblador.keychain.resultHandler.ResultHandlerNonInteractive
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.security.Key
import java.security.KeyStore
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

  @Test fun temporaryLookupFailureRejectsButConfirmedInvalidationAllowsANewSignIn() {
    val cipher = "KeystoreAESGCM_NoAuth"
    val options = options().apply { putString("storage", cipher) }
    assertTrue(call { module.setGenericPasswordForOptions(options, "user", "original", it) } is ReadableMap)
    var failure = UnrecoverableKeyException("Provider unavailable")
    val faulty = object : CipherStorageKeystoreAesGcm(NativeTestContext(context), false) {
      override fun readKey(alias: String): Key? {
        if (alias == service) throw failure
        return super.readKey(alias)
      }
    }
    module.addCipherStorageToMap(faulty)
    val originalKeys = faulty.getAllKeys()
    assertEquals(Rejected("E_STORAGE_ACCESS_ERROR"), call {
      module.setGenericPasswordForOptions(options, "user", "discarded", it)
    })
    assertEquals(originalKeys, faulty.getAllKeys())

    failure = UnrecoverableKeyException("Wrapped provider failure").apply {
      initCause(KeyPermanentlyInvalidatedException())
    }
    assertEquals(Rejected("E_AUTH_INVALIDATED"), call { module.getGenericPasswordForOptions(options, it) })
    assertEquals(originalKeys, faulty.getAllKeys())
    assertTrue(call { module.setGenericPasswordForOptions(options, "user", "new sign-in", it) } is ReadableMap)
    val read = call { module.getGenericPasswordForOptions(options, it) } as ReadableMap
    assertEquals("new sign-in", read.getString("password"))
    assertFalse(service in faulty.getAllKeys())
    assertEquals(true, call { module.resetGenericPasswordForOptions(options, it) })
    assertEquals(originalKeys - service, faulty.getAllKeys())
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
