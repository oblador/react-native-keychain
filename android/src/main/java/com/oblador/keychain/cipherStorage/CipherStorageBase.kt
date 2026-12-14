package com.oblador.keychain.cipherStorage

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.UserNotAuthenticatedException
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.oblador.keychain.DeviceAvailability
import com.oblador.keychain.KeychainModule.Errors
import com.oblador.keychain.SecurityLevel
import com.oblador.keychain.cipherStorage.CipherStorage.KeyForWrite
import com.oblador.keychain.cipherStorage.CipherStorageBase.DecryptBytesHandler
import com.oblador.keychain.cipherStorage.CipherStorageBase.EncryptStringHandler
import com.oblador.keychain.exceptions.KeychainException
import com.oblador.keychain.exceptions.KeyStoreAccessException
import com.oblador.keychain.exceptions.isPermanentlyInvalidated
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.Charset
import java.security.GeneralSecurityException
import java.security.Key
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.NoSuchAlgorithmException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import java.util.Collections
import javax.crypto.Cipher
import javax.crypto.CipherOutputStream
import javax.crypto.NoSuchPaddingException


@Suppress("unused", "MemberVisibilityCanBePrivate", "UnusedReturnValue")
abstract class CipherStorageBase(protected val applicationContext: Context) : CipherStorage {
  // region Constants
  /** Logging tag. */
  protected val LOG_TAG = CipherStorageBase::class.java.simpleName

  /** Default key storage type/name. */
  companion object {
    const val KEYSTORE_TYPE = "AndroidKeyStore"

    /** Size of hash calculation buffer. Default: 4Kb. */
    private const val BUFFER_SIZE = 4 * 1024

    /** Default size of read/write operation buffer. Default: 16Kb. */
    private const val BUFFER_READ_WRITE_SIZE = 4 * BUFFER_SIZE

    /** Default charset encoding. */
    val UTF8: Charset = Charset.forName("UTF-8")

    /** Convert provided service name to safe not-null/not-empty value. */
    fun getDefaultAliasIfEmpty(service: String?, fallback: String): String {
      return if (service.isNullOrEmpty()) fallback else service
    }

    /**
     * Copy input stream to output.
     *
     * @param input instance of input stream.
     * @param output instance of output stream.
     * @throws IOException read/write operation failure.
     */
    @Throws(IOException::class)
    fun copy(input: InputStream, output: OutputStream) {
      val buf = ByteArray(BUFFER_READ_WRITE_SIZE)
      var len: Int
      while (input.read(buf).also { len = it } > 0) {
        output.write(buf, 0, len)
      }
    }
  }

  // endregion

  // region Members

  /** Cached instance of the Keystore. */
  @Transient
  protected var cachedKeyStore: KeyStore? = null

  // region Overrides

  /** Hardware supports keystore operations. */
  override fun securityLevel(): SecurityLevel {
    return SecurityLevel.SECURE_HARDWARE
  }

  /**
   * The higher value means better capabilities. Range: [19..1129]. Formula: `1000 *
   * isBiometrySupported() + 100 * isSecureHardware() + minSupportedApiLevel()`
   */
  override fun getCapabilityLevel(): Int {
    // max: 1000 + 100 + 29 == 1129
    // min: 0000 + 000 + 19 == 0019

    return (1000 * if (isAuthSupported()) 1 else 0) + (getMinSupportedApiLevel())
  }

  /** {@inheritDoc} */
  override fun getDefaultAliasServiceName(): String {
    return getCipherStorageName()
  }

  /** Remove key with provided name from security storage. */
  override fun removeKey(alias: String, retiredAt: Long?) {
    val safeAlias = getDefaultAliasIfEmpty(alias, getDefaultAliasServiceName())
    val ks = getKeyStoreAndLoad()

    try {
      if (retiredAt != null) {
        // A previous attempt may have deleted the key before cleanup was acknowledged.
        val created = ks.getCreationDate(safeAlias)
        if (created == null) {
          // Android can also return null for a provider error. Confirm absence before
          // acknowledging cleanup, and retry later if the key's age is uncertain.
          if (lookupKey(safeAlias) == null) return
          throw KeyStoreAccessException("Could not verify the retired key's creation date")
        }
        if (created.time > retiredAt) return
      }
      ks.deleteEntry(safeAlias)
    } catch (e: KeyStoreException) {
      throw KeyStoreAccessException("Could not remove the Keystore key", e)
    }
  }

  override fun getAllKeys(): Set<String> {
    val ks = getKeyStoreAndLoad()
    try {
      val aliases = ks.aliases()
      return HashSet(Collections.list(aliases))
    } catch (e: KeyStoreException) {
      throw KeyStoreAccessException("Error accessing aliases in keystore $ks", e)
    }
  }

  // endregion

  // region Abstract methods

  /** Get encryption algorithm specification builder instance. */
  @Throws(GeneralSecurityException::class)
  protected abstract fun getKeyGenSpecBuilder(alias: String): KeyGenParameterSpec.Builder


  /** Get information about provided key. */
  @Throws(GeneralSecurityException::class)
  protected abstract fun getKeyInfo(key: Key): KeyInfo

  /** Try to generate key from provided specification. */
  @Throws(GeneralSecurityException::class)
  protected abstract fun generateKey(spec: KeyGenParameterSpec): Key

  /** Get name of the required encryption algorithm. */
  protected abstract fun getEncryptionAlgorithm(): String

  /** Get transformation algorithm for encrypt/decrypt operations. */
  protected abstract fun getEncryptionTransformation(): String

  // endregion

  // region Implementation

  /** Get cipher instance and cache it for any next call. */
  @Throws(NoSuchAlgorithmException::class, NoSuchPaddingException::class)
  fun getCachedInstance(): Cipher {
    return CipherCache.getCipher(getEncryptionTransformation())
  }

  /** Check requirements to the security level. */
  @Throws(KeychainException::class)
  protected fun throwIfInsufficientLevel(level: SecurityLevel) {
    if (!securityLevel().satisfiesSafetyThreshold(level)) {
      throw KeychainException(
        "Insufficient security level (wants $level; got ${securityLevel()})",
        Errors.E_INVALID_PARAMETERS
      )
    }
  }

  @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
  protected open fun readKey(alias: String): Key? = getKeyStoreAndLoad().getKey(alias, null)

  private fun lookupKey(alias: String): Key? {
    return try {
      readKey(alias)
    } catch (e: UnrecoverableKeyException) {
      // Android can wrap a temporary provider failure in UnrecoverableKeyException.
      throw KeyStoreAccessException("Could not retrieve the Keystore key", e)
    }
  }

  protected fun getExistingKey(safeAlias: String): Key {
    val key = lookupKey(safeAlias) ?: throw KeyStoreAccessException("No Keystore key for the stored credential")
    if (!isKeyAlgorithmSupported(key, getEncryptionAlgorithm())) {
      throw KeyStoreAccessException("Keystore key does not match the stored credential")
    }
    return key
  }

  override fun selectKeyForWrite(alias: String, previousCipher: String?, level: SecurityLevel): KeyForWrite {
    if (previousCipher == null || previousCipher == getCipherStorageName()) {
      val safeAlias = getDefaultAliasIfEmpty(alias, getDefaultAliasServiceName())
      try {
        val key = lookupKey(safeAlias)
        if (key == null && previousCipher == null) return KeyForWrite(alias)
        if (key != null && previousCipher != null && matchesWriteOptions(key, level)) return KeyForWrite(alias, key)
      } catch (e: Exception) {
        if (e !is GeneralSecurityException && e !is ProviderException) throw e
        // A provider or metadata failure alone does not establish that the key is unusable.
        if (!e.isPermanentlyInvalidated()) {
          throw KeyStoreAccessException("Could not check the existing Keystore key", e)
        }
      }
    }
    // A different cipher, a missing or unsuitable saved key, or an alias owned by
    // another entry all require a separate key until the new credential is committed.
    return KeyForWrite.replacement()
  }

  private fun matchesWriteOptions(key: Key, level: SecurityLevel): Boolean =
    isKeyAlgorithmSupported(key, getEncryptionAlgorithm()) &&
      (level != SecurityLevel.SECURE_HARDWARE || validateKeySecurityLevel(level, key))

  /** Used for new writes only. Never replace a key already held under this alias. */
  protected fun getOrCreateKey(selected: KeyForWrite, safeAlias: String, level: SecurityLevel): Key {
    selected.existing?.let { return it }
    val key = lookupKey(safeAlias) ?: return generateKeyAndStoreUnderAlias(safeAlias, level, selected)
    if (!matchesWriteOptions(key, level)) {
      throw KeyStoreAccessException("Existing Keystore key does not satisfy the requested configuration")
    }
    return key
  }

  /** Verify that provided key satisfy minimal needed level. */
  @Throws(GeneralSecurityException::class)
  protected fun validateKeySecurityLevel(level: SecurityLevel, key: Key): Boolean {
    return getSecurityLevel(key).satisfiesSafetyThreshold(level)
  }

  /** Get the supported level of security for provided Key instance. */
  @Throws(GeneralSecurityException::class)
  protected fun getSecurityLevel(key: Key): SecurityLevel {
    val keyInfo = getKeyInfo(key)

    val insideSecureHardware = keyInfo.isInsideSecureHardware

    if (insideSecureHardware) {
      return SecurityLevel.SECURE_HARDWARE
    }


    return SecurityLevel.SECURE_SOFTWARE
  }

  /** Load key store. */
  @Throws(KeyStoreAccessException::class)
  fun getKeyStoreAndLoad(): KeyStore {
    if (cachedKeyStore == null) {
      synchronized(this) {
        if (cachedKeyStore == null) {
          // initialize instance
          try {
            val keyStore = KeyStore.getInstance(KEYSTORE_TYPE)
            keyStore.load(null)
            cachedKeyStore = keyStore
          } catch (fail: Throwable) {
            throw KeyStoreAccessException("Could not access Keystore", fail)
          }
        }
      }
    }
    return cachedKeyStore!!
  }

  /** Default encryption with cipher without initialization vector. */
  @Throws(IOException::class, GeneralSecurityException::class)
  open fun encryptString(key: Key, value: String): ByteArray {
    return encryptString(key, value, Defaults.encrypt)
  }

  /** Default decryption with cipher without initialization vector. */
  @Throws(IOException::class, GeneralSecurityException::class)
  open fun decryptBytes(key: Key, bytes: ByteArray): String {
    return decryptBytes(key, bytes, Defaults.decrypt)
  }

  /** Encrypt provided string value. */
  @Throws(IOException::class, GeneralSecurityException::class)
  protected fun encryptString(
    key: Key,
    value: String,
    handler: EncryptStringHandler?
  ): ByteArray {
    val cipher = getCachedInstance()
    try {
      ByteArrayOutputStream().use { output ->
        if (handler != null) {
          handler.initialize(cipher, key, output)
          output.flush()
        }

        CipherOutputStream(output, cipher).use { encrypt ->
          encrypt.write(
            value.toByteArray(
              UTF8
            )
          )
        }

        return output.toByteArray()
      }
    } catch (fail: Throwable) {
      Log.e(LOG_TAG, fail.message, fail)
      throw fail
    }
  }

  /** Decrypt provided bytes to a string. */
  @SuppressLint("NewApi")
  @Throws(GeneralSecurityException::class, IOException::class, KeychainException::class)
  protected open fun decryptBytes(
    key: Key,
    bytes: ByteArray,
    handler: DecryptBytesHandler?
  ): String {
    val cipher = getCachedInstance()
    try {
      ByteArrayInputStream(bytes).use { input ->
        ByteArrayOutputStream().use { output ->
          handler?.initialize(cipher, key, input)

          try {
            val decrypted = cipher.doFinal(input.readBytes())
            output.write(decrypted)
          } catch (e: Exception) {
            when {
              e is UserNotAuthenticatedException -> throw e
              e.cause is android.security.KeyStoreException &&
                e.cause?.message?.contains("Key user not authenticated") == true -> {
                throw UserNotAuthenticatedException()
              }
              e is javax.crypto.AEADBadTagException -> {
                throw KeychainException(
                  "Decryption failed: Authentication tag verification failed. " +
                  "This usually indicates that the encrypted data was modified, corrupted, " +
                  "or is being decrypted with the wrong key.",
                  e
                )
              }
              else -> throw e
            }
          }

          return String(output.toByteArray(), UTF8)
        }
      }
    } catch (fail: Throwable) {
      Log.w(LOG_TAG, fail.message, fail)
      throw fail
    }
  }

  /** Get the most secured keystore */
  @Throws(GeneralSecurityException::class)
  fun generateKeyAndStoreUnderAlias(alias: String, requiredLevel: SecurityLevel): Key =
    generateKeyAndStoreUnderAlias(alias, requiredLevel, null)

  private fun generateKeyAndStoreUnderAlias(alias: String, requiredLevel: SecurityLevel, selected: KeyForWrite?): Key {
    // Firstly, try to generate the key as safe as possible (strongbox).
    // see https://developer.android.com/training/articles/keystore#HardwareSecurityModule

    var secretKey: Key? = null
    val supportsSecureHardware = DeviceAvailability.isStrongboxAvailable(applicationContext)

    if (supportsSecureHardware) {
      try {
        secretKey = tryGenerateStrongBoxSecurityKey(alias)
      } catch (ex: GeneralSecurityException) {
        Log.w(LOG_TAG, "StrongBox security storage is not available.", ex)
      } catch (ex: ProviderException) {
        Log.w(LOG_TAG, "StrongBox security storage is not available.", ex)
      }
    }

    // If that is not possible, we generate the key in a regular way
    // (it still might be generated in hardware, but not in StrongBox)
    if (secretKey == null || !supportsSecureHardware) {
      try {
        secretKey = tryGenerateRegularSecurityKey(alias)
      } catch (fail: GeneralSecurityException) {
        Log.e(LOG_TAG, "Regular security storage is not available.", fail)
        throw fail
      }
    }

    val generated = requireNotNull(secretKey)
    selected?.generated = true
    if (!validateKeySecurityLevel(requiredLevel, generated)) {
      throw KeychainException("Cannot generate keys with required security guarantees", Errors.E_INVALID_PARAMETERS)
    }
    return generated
  }

  @Throws(GeneralSecurityException::class)
  protected fun isKeyAlgorithmSupported(
    key: Key,
    expectedAlgorithm: String
  ): Boolean {
    if (!key.algorithm.equals(expectedAlgorithm, ignoreCase = true)) {
      return false
    }

    val keyInfo = try {
      getKeyInfo(key)
    } catch (e: GeneralSecurityException) {
      throw KeyStoreAccessException("Could not inspect Keystore key configuration", e)
    }
    if (keyInfo.isUserAuthenticationRequired != isAuthSupported()) return false
    val expectedBlockMode = getEncryptionTransformation().split("/")[1]
    return keyInfo.blockModes.any { it.equals(expectedBlockMode, ignoreCase = true) }
  }


  @Throws(GeneralSecurityException::class)
  protected fun tryGenerateRegularSecurityKey(alias: String): Key {
    val specification = getKeyGenSpecBuilder(alias).build()
    return generateKey(specification)
  }


  @Throws(GeneralSecurityException::class)
  protected fun tryGenerateStrongBoxSecurityKey(alias: String): Key {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
      throw KeyStoreAccessException(
        "Strong box security keystore is only supported on Android 12 (API level 31) or higher. Current API level: ${Build.VERSION.SDK_INT}."
      )
    }

    val specification =
      getKeyGenSpecBuilder(alias).setIsStrongBoxBacked(true).build()
    return generateKey(specification)
  }

  // endregion

  // region Nested declarations

  /** Generic cipher initialization. */
  object Defaults {
    val encrypt = EncryptStringHandler { cipher, key, _ ->
      cipher.init(Cipher.ENCRYPT_MODE, key)
    }
    val decrypt = DecryptBytesHandler { cipher, key, _ ->
      cipher.init(Cipher.DECRYPT_MODE, key)
    }
  }

  /** Handler for storing cipher configuration in output stream. */
  fun interface EncryptStringHandler {
    @Throws(GeneralSecurityException::class, IOException::class)
    fun initialize(cipher: Cipher, key: Key, output: OutputStream)
  }

  /** Handler for configuring cipher by initialization data from input stream. */
  fun interface DecryptBytesHandler {
    @Throws(GeneralSecurityException::class, IOException::class)
    fun initialize(cipher: Cipher, key: Key, input: InputStream)
  }

  // endregion
}
