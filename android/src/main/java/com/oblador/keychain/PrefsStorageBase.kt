package com.oblador.keychain

import com.oblador.keychain.KeychainModule.KnownCiphers
import com.oblador.keychain.cipherStorage.CipherStorage.CipherResult
import com.oblador.keychain.cipherStorage.CipherStorage.EncryptionResult

interface PrefsStorageBase {
  data class KeyReference(@param:KnownCiphers val cipherStorageName: String, val keyAlias: String?)

  /** The empty alias denotes the original cipher's default key. */
  data class RetiredKey(@param:KnownCiphers val cipherStorageName: String, val alias: String, val retiredAt: Long)

  /** Pending deletions and live references from the same committed transaction. */
  class KeyCleanup(val pending: Set<RetiredKey>, val references: Map<String, KeyReference>)

  class ResultSet(
    @JvmField @field:KnownCiphers @param:KnownCiphers val cipherStorageName: String,
    usernameBytes: ByteArray?,
    passwordBytes: ByteArray?,
    val authenticators: Int? = null,
    val keyAlias: String? = null,
  ) : CipherResult<ByteArray?>(usernameBytes, passwordBytes)

  fun getEncryptedEntry(service: String): ResultSet?

  fun getKeyReference(service: String): KeyReference?

  fun getAllServices(): Set<String>

  fun getInternetServers(includeLegacy: Boolean): Set<String>

  fun forgetRetiredKeys(keys: Set<RetiredKey>)

  fun removeEntry(service: String): KeyCleanup?

  fun storeEncryptedEntry(
    service: String,
    encryptionResult: EncryptionResult,
    authenticators: Int? = null,
    credentialKind: String? = null,
    keyAlias: String? = null,
  ): KeyCleanup?

  /**
   * List all types of cipher which are involved in en/decryption of the data stored herein.
   *
   * A cipher type is stored together with the datum upon encryption so the datum can later be
   * decrypted using correct cipher. This way, a [PrefsStorageBase] can involve different ciphers
   * for different data. This method returns all ciphers involved with this storage.
   *
   * @return set of cipher names
   */
  val usedCipherNames: Set<String?>

  companion object {
    const val KEYCHAIN_DATA = "RN_KEYCHAIN"

    fun getKeyForUsername(service: String): String {
      return "$service:u"
    }

    fun getKeyForPassword(service: String): String {
      return "$service:p"
    }

    fun getKeyForCipherStorage(service: String): String {
      return "$service:c"
    }

    fun isKeyForCipherStorage(key: String): Boolean {
      return key.endsWith(":c")
    }
  }
}
