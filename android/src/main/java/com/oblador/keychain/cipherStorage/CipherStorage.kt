package com.oblador.keychain.cipherStorage

import com.oblador.keychain.SecurityLevel
import com.oblador.keychain.resultHandler.ResultHandler
import com.oblador.keychain.exceptions.KeychainException
import com.oblador.keychain.exceptions.KeyStoreAccessException
import java.security.Key
import java.util.UUID

@Suppress("unused", "MemberVisibilityCanBePrivate")
interface CipherStorage {

  // region Helper classes

  /** Basis for storing credentials in different data type formats. */
  abstract class CipherResult<T>(val username: T, val password: T)

  class KeyForWrite internal constructor(val alias: String, internal val existing: Key? = null) {
    internal var generated = false

    internal companion object {
      private const val PREFIX = "RNKeychain-replacement-"

      fun replacement() = KeyForWrite("$PREFIX${UUID.randomUUID()}")

      fun isReplacement(alias: String): Boolean = alias.startsWith(PREFIX) &&
        runCatching { "$PREFIX${UUID.fromString(alias.removePrefix(PREFIX))}" == alias }.getOrDefault(false)
    }
  }

  /** Credentials in bytes array, often a result of encryption. */
  class EncryptionResult(
    username: ByteArray,
    password: ByteArray,
    /** Name of cipher storage used for encryption. */
    val cipherName: String
  ) : CipherResult<ByteArray>(username, password) {
    /** Helper constructor. Simplifies cipher name extraction. */
    constructor(
      username: ByteArray,
      password: ByteArray,
      cipherStorage: CipherStorage
    ) : this(username, password, cipherStorage.getCipherStorageName())
  }

  /** Credentials in strings, often a result of decryption. */
  class DecryptionResult(
    username: String,
    password: String,
    private val securityLevel: SecurityLevel = SecurityLevel.ANY
  ) : CipherResult<String>(username, password) {
    fun getSecurityLevel(): SecurityLevel = securityLevel
  }

  // endregion

  // region API

  /**
   * Encrypt credentials with provided key (by alias) and required security level.
   *
   * @throws KeychainException If encryption fails.
   */

  @Throws(KeychainException::class)
  fun encrypt(
    handler: ResultHandler,
    alias: String,
    username: String,
    password: String,
    level: SecurityLevel,
  ) = encrypt(handler, KeyForWrite(alias), username, password, level)

  fun encrypt(
    handler: ResultHandler,
    keyForWrite: KeyForWrite,
    username: String,
    password: String,
    level: SecurityLevel,
  )


  /**
   * Decrypt the credentials but redirect results of operation to handler.
   *
   * @throws KeychainException If decryption fails.
   */
  @Throws(KeychainException::class)
  fun decrypt(
    handler: ResultHandler,
    alias: String,
    username: ByteArray,
    password: ByteArray,
    level: SecurityLevel
  )

  /** Select a key without modifying the alias of a committed credential. */
  fun selectKeyForWrite(alias: String, previousCipher: String?, level: SecurityLevel): KeyForWrite

  /** Skip aliases that have been reused since the credential was retired. */
  @Throws(KeyStoreAccessException::class)
  fun removeKey(alias: String, retiredAt: Long? = null)

  /**
   * Return all keys present in this storage.
   *
   * @return Set of key aliases.
   */
  @Throws(KeyStoreAccessException::class)
  fun getAllKeys(): Set<String>

  // endregion

  // region Configuration

  /** Storage name. */
  fun getCipherStorageName(): String

  /** Minimal API level needed for using the storage. */
  fun getMinSupportedApiLevel(): Int

  /** Provided security level. */
  fun securityLevel(): SecurityLevel

  /** True if auth is supported. */
  fun isAuthSupported(): Boolean

  /**
   * The higher value means better capabilities. Formula: = 1000 * isBiometrySupported() + 100 *
   * supportsSecureHardware() + minSupportedApiLevel
   */
  fun getCapabilityLevel(): Int

  /** Get default name for alias/service. */
  fun getDefaultAliasServiceName(): String

  // endregion
}
