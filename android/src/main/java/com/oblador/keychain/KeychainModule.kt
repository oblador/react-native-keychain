package com.oblador.keychain

import android.os.Build
import android.text.TextUtils
import android.util.Log
import androidx.annotation.StringDef
import androidx.annotation.VisibleForTesting
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt.PromptInfo
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.bridge.ReadableMap
import com.facebook.react.module.annotations.ReactModule
import com.oblador.keychain.cipherStorage.CipherCache
import com.oblador.keychain.cipherStorage.CipherStorage
import com.oblador.keychain.cipherStorage.CipherStorage.DecryptionResult
import com.oblador.keychain.cipherStorage.CipherStorage.KeyForWrite
import com.oblador.keychain.cipherStorage.CipherStorageKeystoreAesCbc
import com.oblador.keychain.cipherStorage.CipherStorageKeystoreAesGcm
import com.oblador.keychain.cipherStorage.CipherStorageKeystoreRsaEcb
import com.oblador.keychain.resultHandler.ResultHandler
import com.oblador.keychain.resultHandler.ResultHandlerProvider
import com.oblador.keychain.exceptions.KeychainException
import com.oblador.keychain.exceptions.EmptyParameterException
import com.oblador.keychain.exceptions.KeyStoreAccessException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@ReactModule(name = KeychainModule.KEYCHAIN_MODULE)
@Suppress("unused")
class KeychainModule(reactContext: ReactApplicationContext) :
  NativeKeychainManagerSpec(reactContext) {
  @StringDef(
    AccessControl.NONE,
    AccessControl.USER_PRESENCE,
    AccessControl.BIOMETRY_ANY,
    AccessControl.BIOMETRY_CURRENT_SET,
    AccessControl.DEVICE_PASSCODE,
    AccessControl.APPLICATION_PASSWORD,
    AccessControl.BIOMETRY_ANY_OR_DEVICE_PASSCODE,
    AccessControl.BIOMETRY_CURRENT_SET_OR_DEVICE_PASSCODE
  )
  internal annotation class AccessControl {
    companion object {
      const val NONE = "None"
      const val USER_PRESENCE = "UserPresence"
      const val BIOMETRY_ANY = "BiometryAny"
      const val BIOMETRY_CURRENT_SET = "BiometryCurrentSet"
      const val DEVICE_PASSCODE = "DevicePasscode"
      const val APPLICATION_PASSWORD = "ApplicationPassword"
      const val BIOMETRY_ANY_OR_DEVICE_PASSCODE = "BiometryAnyOrDevicePasscode"
      const val BIOMETRY_CURRENT_SET_OR_DEVICE_PASSCODE = "BiometryCurrentSetOrDevicePasscode"
    }
  }

  internal annotation class AuthPromptOptions {
    companion object {
      const val TITLE = "title"
      const val SUBTITLE = "subtitle"
      const val DESCRIPTION = "description"
      const val CANCEL = "cancel"
    }
  }

  /** Options mapping keys. */
  internal annotation class Maps {
    companion object {
      const val ACCESS_CONTROL = "accessControl"
      const val ACCESS_GROUP = "accessGroup"
      const val ACCESSIBLE = "accessible"
      const val AUTH_PROMPT = "authenticationPrompt"
      const val AUTH_TYPE = "authenticationType"
      const val AUTH_FRESHNESS = "authenticationFreshness"
      const val SERVICE = "service"
      const val SERVER = "server"
      const val SECURITY_LEVEL = "securityLevel"
      const val RULES = "rules"
      const val USERNAME = "username"
      const val PASSWORD = "password"
      const val STORAGE = "storage"
    }
  }

  /** `authenticationFreshness` option values (see AUTHENTICATION_FRESHNESS). */
  internal annotation class AuthFreshness {
    companion object {
      const val ALLOW_REUSE = "AllowReuse"
      const val REQUIRE_FRESH = "RequireFresh"
    }
  }

  /** Known error codes. */
  internal annotation class Errors {
    companion object {
      // Authentication errors
      const val E_PASSCODE_NOT_SET = "E_PASSCODE_NOT_SET"
      const val E_BIOMETRIC_NOT_ENROLLED = "E_BIOMETRIC_NOT_ENROLLED"
      const val E_BIOMETRIC_TIMEOUT = "E_BIOMETRIC_TIMEOUT"
      const val E_BIOMETRIC_LOCKOUT = "E_BIOMETRIC_LOCKOUT"
      const val E_BIOMETRIC_LOCKOUT_PERMANENT = "E_BIOMETRIC_LOCKOUT_PERMANENT"
      const val E_BIOMETRIC_TEMPORARILY_UNAVAILABLE = "E_BIOMETRIC_TEMPORARILY_UNAVAILABLE"
      const val E_BIOMETRIC_UNAVAILABLE = "E_BIOMETRIC_UNAVAILABLE"
      const val E_BIOMETRIC_VENDOR_ERROR = "E_BIOMETRIC_VENDOR_ERROR"
      const val E_AUTH_INVALIDATED = "E_AUTH_INVALIDATED"
      const val E_AUTH_CANCELED = "E_AUTH_CANCELED"
      const val E_AUTH_ERROR = "E_AUTH_ERROR"

      // Misc errors
      const val E_INVALID_PARAMETERS = "E_INVALID_PARAMETERS"
      const val E_STORAGE_ACCESS_ERROR = "E_STORAGE_ACCESS_ERROR"
      const val E_INTERNAL_ERROR = "E_INTERNAL_ERROR"
    }
  }

  /** Supported ciphers. */
  @StringDef(KnownCiphers.AES_CBC, KnownCiphers.AES_GCM, KnownCiphers.RSA)
  annotation class KnownCiphers {
    companion object {
      /** AES CBC encryption. */
      const val AES_CBC = "KeystoreAESCBC"

      /** Auth + AES GCM encryption. */
      const val AES_GCM = "KeystoreAESGCM"

      /** AES GCM encryption. */
      const val AES_GCM_NO_AUTH = "KeystoreAESGCM_NoAuth"

      /** Biometric Auth + RSA ECB encryption */
      const val RSA = "KeystoreRSAECB"
    }
  }

  // endregion
  // region Members
  /** Name-to-instance lookup map. */
  private val cipherStorageMap: MutableMap<String, CipherStorage> = HashMap()

  /** Shared preferences storage. */
  private val prefsStorage: PrefsStorageBase

  /** Launches a coroutine to perform non-blocking UI operations */
  private val coroutineScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

  /** Mutex to prevent concurrent calls to Cipher, which doesn't support multi-threading */
  private val mutex = Mutex()

  // endregion
  // region Initialization
  /** Default constructor. */
  init {
    prefsStorage = DataStorePrefsStorage(reactContext, coroutineScope)
    addCipherStorageToMap(CipherStorageKeystoreAesCbc(reactContext))
    addCipherStorageToMap(CipherStorageKeystoreAesGcm(reactContext, false))
    addCipherStorageToMap(CipherStorageKeystoreAesGcm(reactContext, true))
    addCipherStorageToMap(CipherStorageKeystoreRsaEcb(reactContext))
  }

  // endregion
  // region Overrides
  /** {@inheritDoc} */
  override fun getName(): String {
    return KEYCHAIN_MODULE
  }

  override fun invalidate() {
    super.invalidate()
    if (coroutineScope.isActive) {
      coroutineScope.cancel("$KEYCHAIN_MODULE has been destroyed.")
    }
    // Clean up cipher cache
    CipherCache.clearCache()
  }

  /** {@inheritDoc} */
  override fun getConstants(): Map<String, Any> {
    val constants: MutableMap<String, Any> = HashMap()
    constants[SecurityLevel.ANY.jsName()] = SecurityLevel.ANY.name
    constants[SecurityLevel.SECURE_SOFTWARE.jsName()] = SecurityLevel.SECURE_SOFTWARE.name
    constants[SecurityLevel.SECURE_HARDWARE.jsName()] = SecurityLevel.SECURE_HARDWARE.name
    return constants
  }
  // endregion

  // region React Methods
  private fun setGenericPassword(
    alias: String,
    username: String,
    password: String,
    options: ReadableMap?,
    promise: Promise,
    credentialKind: String = CredentialMetadata.GENERIC
  ) {
    coroutineScope.launch {
      mutex.withLock {
        try {
          throwIfEmptyLoginPassword(username, password)
          val level = getSecurityLevelOrDefault(options)
          val storage = getSelectedStorage(options)
          throwIfInsufficientLevel(storage, level)
          val accessControl = getAccessControlOrDefault(options)
          val authenticators = AuthenticationPolicy.forWrite(
            accessControl, storage.isAuthSupported(), Build.VERSION.SDK_INT
          )
          val promptInfo = getPromptInfo(options, authenticators)
          storeCredentials(alias, storage, username, password, level, promptInfo, authenticators, credentialKind)
          val results = Arguments.createMap()
          results.putString(Maps.SERVICE, alias)
          results.putString(Maps.STORAGE, storage.getCipherStorageName())
          promise.resolve(results)
        } catch (e: KeyStoreAccessException) {
          promise.reject(Errors.E_STORAGE_ACCESS_ERROR, e)
        } catch (e: EmptyParameterException) {
          Log.e(KEYCHAIN_MODULE, e.message, e)
          promise.reject(Errors.E_INVALID_PARAMETERS, e)
        } catch (e: KeychainException) {
          Log.e(KEYCHAIN_MODULE, e.message, e)
          promise.reject(e.errorCode, e)
        } catch (fail: Throwable) {
          Log.e(KEYCHAIN_MODULE, fail.message, fail)
          promise.reject(Errors.E_INTERNAL_ERROR, fail)
        }
      }
    }
  }

  private suspend fun storeCredentials(
    service: String,
    storage: CipherStorage,
    username: String,
    password: String,
    level: SecurityLevel,
    promptInfo: PromptInfo,
    authenticators: Int?,
    credentialKind: String,
  ) {
    val previous = prefsStorage.getKeyReference(service)
    val existingAlias = previous?.keyAlias ?: service
    var key = storage.selectKeyForWrite(existingAlias, previous?.cipherStorageName, level)
    suspend fun encrypt(selected: KeyForWrite): CipherStorage.EncryptionResult {
      try {
        return encryptToResult(selected, storage, username, password, level, promptInfo)
      } catch (e: Throwable) {
        if (selected.generated) storage.discardKey(selected.alias)
        throw e
      }
    }

    val result = try {
      encrypt(key)
    } catch (e: KeychainException) {
      // Some providers report permanent invalidation only when the cipher first uses the key.
      if (key.existing == null || e.errorCode != Errors.E_AUTH_INVALIDATED) throw e
      key = KeyForWrite.replacement()
      encrypt(key)
    }

    val replacing = key.alias != existingAlias
    val keyAlias = if (replacing) key.alias else previous?.keyAlias
    try {
      prefsStorage.storeEncryptedEntry(service, result, authenticators, credentialKind, keyAlias)
    } catch (e: IOException) {
      // DataStore aborts the edit on an I/O failure. Cancellation can race with commit.
      if (key.generated) storage.discardKey(key.alias)
      throw e
    }
    if (replacing && previous != null) {
      try {
        removeCredentialKey(service, previous)
      } catch (e: Exception) {
        Log.w(KEYCHAIN_MODULE, "Could not remove the previous Keystore key after replacement", e)
      }
    }
  }

  private fun CipherStorage.discardKey(alias: String) {
    try {
      removeKey(alias)
    } catch (e: Exception) {
      // Cleanup must not mask a failed write or report failure after a successful commit.
      Log.w(KEYCHAIN_MODULE, "Could not remove unused Keystore key", e)
    }
  }

  private fun keyAlias(service: String, entry: PrefsStorageBase.KeyReference): String? =
    entry.keyAlias ?: service.ifEmpty { getCipherStorageByName(entry.cipherStorageName)?.getDefaultAliasServiceName() }

  private fun removeCredentialKey(service: String, entry: PrefsStorageBase.KeyReference) {
    val alias = keyAlias(service, entry) ?: return
    // The empty service and a service named after a cipher's default alias can share a legacy key.
    if (entry.keyAlias == null && cipherStorageMap.values.any { it.getDefaultAliasServiceName() == alias }) {
      val otherService = if (service.isEmpty()) alias else ""
      val other = prefsStorage.getKeyReference(otherService)
      if (other != null && keyAlias(otherService, other) == alias) return
    }
    getCipherStorageByName(entry.cipherStorageName)?.removeKey(alias)
  }

  @ReactMethod
  override fun setGenericPasswordForOptions(
    options: ReadableMap?,
    username: String,
    password: String,
    promise: Promise
  ) {
    val service = getServiceOrDefault(options)
    setGenericPassword(service, username, password, options, promise)
  }

  /** Get Cipher storage instance based on user provided options. */
  @Throws(KeychainException::class)
  private fun getSelectedStorage(options: ReadableMap?): CipherStorage {
    val accessControl = getAccessControlOrDefault(options)
    val useBiometry = getUseBiometry(accessControl)
    val usePasscode = getUsePasscode(accessControl)
    val cipherName = getSpecificStorageOrDefault(options)
    var result: CipherStorage? = null
    if (null != cipherName) {
      result = getCipherStorageByName(cipherName)
    }

    // attempt to access none existing storage will force fallback logic.
    if (null == result) {
      result = getCipherStorageForCurrentAPILevel(useBiometry, usePasscode)
    }
    return result
  }

  private fun getGenericPassword(alias: String, options: ReadableMap?, promise: Promise) {
    coroutineScope.launch {
      mutex.withLock {
        try {
          val resultSet = prefsStorage.getEncryptedEntry(alias)
          if (resultSet == null) {
            Log.e(KEYCHAIN_MODULE, "No entry found for service: $alias")
            promise.resolve(false)
            return@launch
          }
          val storageName = resultSet.cipherStorageName
          val cipher = getCipherStorageByName(storageName)
            ?: throw KeyStoreAccessException("Unknown cipher storage: $storageName")
          val authenticators = AuthenticationPolicy.forRead(
            getAccessControlOrDefault(options), resultSet.authenticators,
            cipher.isAuthSupported(), Build.VERSION.SDK_INT
          )
          val promptInfo = getPromptInfo(options, authenticators)
          val requireFreshAuth = getRequireFreshAuth(options)
          val decryptionResult =
            decryptToResult(resultSet.keyAlias ?: alias, cipher, resultSet, promptInfo, requireFreshAuth)
          val credentials = Arguments.createMap()
          credentials.putString(Maps.SERVICE, alias)
          credentials.putString(Maps.USERNAME, decryptionResult.username)
          credentials.putString(Maps.PASSWORD, decryptionResult.password)
          credentials.putString(Maps.STORAGE, cipher.getCipherStorageName())
          promise.resolve(credentials)
        } catch (e: KeyStoreAccessException) {
          Log.e(KEYCHAIN_MODULE, e.message ?: e.javaClass.simpleName)
          promise.reject(Errors.E_STORAGE_ACCESS_ERROR, e)
        } catch (e: KeychainException) {
          Log.e(KEYCHAIN_MODULE, e.message ?: e.javaClass.simpleName)
          promise.reject(e.errorCode, e)
        } catch (fail: Throwable) {
          Log.e(KEYCHAIN_MODULE, fail.message, fail)
          promise.reject(Errors.E_INTERNAL_ERROR, fail)
        }
      }
    }
  }

  @ReactMethod
  override fun getAllGenericPasswordServices(options: ReadableMap?, promise: Promise) {
    coroutineScope.launch {
      mutex.withLock {
        try {
          promise.resolve(Arguments.makeNativeArray(prefsStorage.getAllServices().toList()))
        } catch (e: Throwable) {
          promise.reject(Errors.E_STORAGE_ACCESS_ERROR, e)
        }
      }
    }
  }

  @ReactMethod
  override fun getAllInternetCredentialServers(options: ReadableMap?, promise: Promise) {
    coroutineScope.launch {
      mutex.withLock {
        try {
          val includeLegacy = options?.hasKey("includeLegacy") == true &&
            !options.isNull("includeLegacy") && options.getBoolean("includeLegacy")
          val servers = prefsStorage.getInternetServers(includeLegacy)
          promise.resolve(Arguments.makeNativeArray(servers.toList()))
        } catch (e: Throwable) {
          promise.reject(Errors.E_STORAGE_ACCESS_ERROR, e)
        }
      }
    }
  }

  @ReactMethod
  override fun getGenericPasswordForOptions(options: ReadableMap?, promise: Promise) {
    val service = getServiceOrDefault(options)
    getGenericPassword(service, options, promise)
  }

  private fun resetGenericPassword(alias: String, promise: Promise) {
    coroutineScope.launch {
      mutex.withLock {
        try {
          val entry = prefsStorage.getKeyReference(alias)
          if (entry != null) removeCredentialKey(alias, entry)
          prefsStorage.removeEntry(alias)
          promise.resolve(true)
        } catch (e: KeyStoreAccessException) {
          Log.e(KEYCHAIN_MODULE, e.message ?: e.javaClass.simpleName)
          promise.reject(Errors.E_STORAGE_ACCESS_ERROR, e)
        } catch (fail: Throwable) {
          Log.e(KEYCHAIN_MODULE, fail.message, fail)
          promise.reject(Errors.E_INTERNAL_ERROR, fail)
        }
      }
    }
  }

  @ReactMethod
  override fun resetGenericPasswordForOptions(options: ReadableMap?, promise: Promise) {
    val service = getServiceOrDefault(options)
    resetGenericPassword(service, promise)
  }

  @ReactMethod
  override fun hasInternetCredentialsForOptions(options: ReadableMap, promise: Promise) {
    val server = options.getString(Maps.SERVER)
    val alias = getAliasOrDefault(server)
    if (prefsStorage.getKeyReference(alias) == null) {
      Log.e(KEYCHAIN_MODULE, "No entry found for service: $alias")
      promise.resolve(false)
      return
    }
    promise.resolve(true)
  }

  @ReactMethod
  override fun hasGenericPasswordForOptions(options: ReadableMap?, promise: Promise) {
    val service = getServiceOrDefault(options)
    if (prefsStorage.getKeyReference(service) == null) {
      Log.e(KEYCHAIN_MODULE, "No entry found for service: $service")
      promise.resolve(false)
      return
    }
    promise.resolve(true)
  }

  @ReactMethod
  override fun setInternetCredentialsForServer(
    server: String,
    username: String,
    password: String,
    options: ReadableMap?,
    promise: Promise
  ) {
    setGenericPassword(server, username, password, options, promise, CredentialMetadata.INTERNET)
  }

  @ReactMethod
  override fun getInternetCredentialsForServer(server: String, options: ReadableMap?, promise: Promise) {
    getGenericPassword(server, options, promise)
  }

  @ReactMethod
  override fun resetInternetCredentialsForOptions(options: ReadableMap, promise: Promise) {
    val server = options.getString(Maps.SERVER)
    val alias = getAliasOrDefault(server)
    resetGenericPassword(alias, promise)
  }

  @ReactMethod
  override fun isPasscodeAuthAvailable(promise: Promise) {
    try {
      val reply: Boolean = DeviceAvailability.isDevicePasscodeAvailable(reactApplicationContext)
      promise.resolve(reply)
    } catch (fail: Throwable) {
      Log.e(KEYCHAIN_MODULE, fail.message, fail)
      promise.reject(Errors.E_INTERNAL_ERROR, fail)
    }
  }

  @ReactMethod
  override fun getSupportedBiometryType(promise: Promise) {
    try {
      var reply: String? = null
      if (!DeviceAvailability.isStrongBiometricAuthAvailable(reactApplicationContext)) {
        reply = null
      } else {
        if (isFingerprintAuthAvailable) {
          reply = FINGERPRINT_SUPPORTED_NAME
        } else if (isFaceAuthAvailable) {
          reply = FACE_SUPPORTED_NAME
        } else if (isIrisAuthAvailable) {
          reply = IRIS_SUPPORTED_NAME
        }
      }
      promise.resolve(reply)
    } catch (fail: Throwable) {
      Log.e(KEYCHAIN_MODULE, fail.message, fail)
      promise.reject(Errors.E_INTERNAL_ERROR, fail)
    }
  }

  @ReactMethod
  override fun getSecurityLevel(options: ReadableMap?, promise: Promise) {
    val accessControl = getAccessControlOrDefault(options)
    val useBiometry = getUseBiometry(accessControl)
    val usePasscode = getUsePasscode(accessControl)
    promise.resolve(getSecurityLevel(useBiometry, usePasscode).name)
  }

  @VisibleForTesting
  internal fun addCipherStorageToMap(cipherStorage: CipherStorage) {
    cipherStorageMap[cipherStorage.getCipherStorageName()] = cipherStorage
  }

  /** Try to decrypt with provided storage. */
  @Throws(KeychainException::class)
  private suspend fun decryptToResult(
    alias: String,
    storage: CipherStorage,
    resultSet: PrefsStorageBase.ResultSet,
    promptInfo: PromptInfo,
    requireFreshAuth: Boolean = false
  ): DecryptionResult {
    val handler = getInteractiveHandler(storage, promptInfo, requireFreshAuth)
    storage.decrypt(
      handler,
      alias,
      resultSet.username!!,
      resultSet.password!!,
      SecurityLevel.ANY
    )
    val error = handler.error
    if (error != null) {
      throw KeychainException(error.message, error)
    }
    if (handler.decryptionResult == null) {
      throw KeychainException("No decryption results and no error. Something deeply wrong!")
    }
    return handler.decryptionResult!!
  }

  /** Try to encrypt with provided storage. */
  @Throws(KeychainException::class)
  private suspend fun encryptToResult(
    key: KeyForWrite,
    storage: CipherStorage,
    username: String,
    password: String,
    securityLevel: SecurityLevel,
    promptInfo: PromptInfo,
  ): CipherStorage.EncryptionResult {
    val handler = getInteractiveHandler(storage, promptInfo)
    storage.encrypt(handler, key, username, password, securityLevel)
    val error = handler.error
    if (error != null) {
      throw KeychainException(error.message, error)
    }
    if (handler.encryptionResult == null) {
      throw KeychainException("No encryption results and no error. Something deeply wrong!")
    }
    return handler.encryptionResult!!
  }

  /** Get instance of handler that resolves access to the keystore on system request. */
  private fun getInteractiveHandler(
    current: CipherStorage,
    promptInfo: PromptInfo,
    requireFreshAuth: Boolean = false
  ): ResultHandler {
    val reactContext = reactApplicationContext
    return ResultHandlerProvider.getHandler(reactContext, current, promptInfo, requireFreshAuth)
  }

  /**
   * Whether the caller asked to force a fresh authentication prompt on this read
   * (`authenticationFreshness: RequireFresh`), bypassing the ~5s post-auth key
   * validity window. Defaults to false (reuse allowed) when the option is absent.
   */
  private fun getRequireFreshAuth(options: ReadableMap?): Boolean =
    options?.takeIf { it.hasKey(Maps.AUTH_FRESHNESS) }?.getString(Maps.AUTH_FRESHNESS) ==
      AuthFreshness.REQUIRE_FRESH

  /**
   * The "Current" CipherStorage is the cipherStorage with the highest API level that is lower than
   * or equal to the current API level. Parameter allow to reduce level.
   */
  @Throws(KeychainException::class)
  fun getCipherStorageForCurrentAPILevel(
    useBiometry: Boolean,
    usePasscode: Boolean
  ): CipherStorage {
    val currentApiLevel = Build.VERSION.SDK_INT
    val isBiometry =
      useBiometry && (isFingerprintAuthAvailable || isFaceAuthAvailable || isIrisAuthAvailable)
    val isPasscode = usePasscode && isPasscodeAvailable
    var foundCipher: CipherStorage? = null
    for (variant in cipherStorageMap.values) {
      Log.d(KEYCHAIN_MODULE, "Probe cipher storage: " + variant.getCipherStorageName())

      // Is the cipherStorage supported on the current API level?
      val minApiLevel = variant.getMinSupportedApiLevel()
      val capabilityLevel = variant.getCapabilityLevel()
      val isSupportedApi = minApiLevel <= currentApiLevel

      // API not supported
      if (!isSupportedApi) continue

      // Is the API level better than the one we previously selected (if any)?
      if (foundCipher != null && capabilityLevel < foundCipher.getCapabilityLevel()) continue

      // if biometric supported but not configured properly than skip
      if (variant.isAuthSupported() && !isBiometry && !isPasscode) continue

      // remember storage with the best capabilities
      foundCipher = variant
    }
    if (foundCipher == null) {
      throw KeychainException("Unsupported Android SDK " + Build.VERSION.SDK_INT, Errors.E_INVALID_PARAMETERS)
    }
    Log.d(KEYCHAIN_MODULE, "Selected storage: " + foundCipher.getCipherStorageName())
    return foundCipher
  }

  /** Extract cipher by it unique name. [CipherStorage.getCipherStorageName]. */
  fun getCipherStorageByName(@KnownCiphers knownName: String): CipherStorage? {
    return cipherStorageMap[knownName]
  }

  val isFingerprintAuthAvailable: Boolean
    /** True - if fingerprint hardware available and configured, otherwise false. */
    get() =
      DeviceAvailability.isStrongBiometricAuthAvailable(reactApplicationContext) &&
        DeviceAvailability.isFingerprintAuthAvailable(reactApplicationContext)

  val isFaceAuthAvailable: Boolean
    /** True - if face recognition hardware available and configured, otherwise false. */
    get() =
      DeviceAvailability.isStrongBiometricAuthAvailable(reactApplicationContext) &&
        DeviceAvailability.isFaceAuthAvailable(reactApplicationContext)

  val isIrisAuthAvailable: Boolean
    /** True - if iris recognition hardware available and configured, otherwise false. */
    get() =
      DeviceAvailability.isStrongBiometricAuthAvailable(reactApplicationContext) &&
        DeviceAvailability.isIrisAuthAvailable(reactApplicationContext)

  val isSecureHardwareAvailable: Boolean
    /** Is secured hardware a part of current storage or not. */
    get() = DeviceAvailability.isStrongboxAvailable(reactApplicationContext)

  val isPasscodeAvailable: Boolean
    /** Is secured hardware a part of current storage or not. */
    get() = DeviceAvailability.isDevicePasscodeAvailable(reactApplicationContext)

  /** Resolve storage to security level it provides. */
  private fun getSecurityLevel(useBiometry: Boolean, usePasscode: Boolean): SecurityLevel {
    return try {
      val storage = getCipherStorageForCurrentAPILevel(useBiometry, usePasscode)
      if (!storage.securityLevel().satisfiesSafetyThreshold(SecurityLevel.SECURE_SOFTWARE)) {
        return SecurityLevel.ANY
      }
      if (isSecureHardwareAvailable) {
        SecurityLevel.SECURE_HARDWARE
      } else SecurityLevel.SECURE_SOFTWARE
    } catch (e: KeychainException) {
      Log.w(KEYCHAIN_MODULE, "Security Level Exception: " + e.message, e)
      SecurityLevel.ANY
    }
  }
  // endregion

  companion object {
    // region Constants
    const val KEYCHAIN_MODULE = "RNKeychainManager"
    const val FINGERPRINT_SUPPORTED_NAME = "Fingerprint"
    const val FACE_SUPPORTED_NAME = "Face"
    const val IRIS_SUPPORTED_NAME = "Iris"
    const val EMPTY_STRING = ""
    private val LOG_TAG = KeychainModule::class.java.simpleName


    // endregion
    // region Helpers
    /** Get service value from options. */
    private fun getServiceOrDefault(options: ReadableMap?): String {
      var service: String? = null
      if (null != options && options.hasKey(Maps.SERVICE)) {
        service = options.getString(Maps.SERVICE)
      }
      return getAliasOrDefault(service)
    }

    /** Extract user specified storage from options. */
    @KnownCiphers
    private fun getSpecificStorageOrDefault(options: ReadableMap?): String? {
      var storageName: String? = null
      if (null != options && options.hasKey(Maps.STORAGE)) {
        storageName = options.getString(Maps.STORAGE)
      }
      return storageName
    }

    /** Get access control value from options or fallback to [AccessControl.NONE]. */
    @AccessControl
    private fun getAccessControlOrDefault(options: ReadableMap?): String {
      return getAccessControlOrDefault(options, AccessControl.NONE)
    }

    /** Get access control value from options or fallback to default. */
    @AccessControl
    private fun getAccessControlOrDefault(
      options: ReadableMap?,
      @AccessControl fallback: String
    ): String {
      var accessControl: String? = null
      if (null != options && options.hasKey(Maps.ACCESS_CONTROL)) {
        accessControl = options.getString(Maps.ACCESS_CONTROL)
      }
      return accessControl ?: fallback
    }

    /** Get security level from options or fallback [SecurityLevel.ANY] value. */
    private fun getSecurityLevelOrDefault(options: ReadableMap?): SecurityLevel {
      return getSecurityLevelOrDefault(options, SecurityLevel.ANY.name)
    }

    /** Get security level from options or fallback to default value. */
    private fun getSecurityLevelOrDefault(
      options: ReadableMap?,
      fallback: String
    ): SecurityLevel {
      var minimalSecurityLevel: String? = null
      if (null != options && options.hasKey(Maps.SECURITY_LEVEL)) {
        minimalSecurityLevel = options.getString(Maps.SECURITY_LEVEL)
      }
      if (null == minimalSecurityLevel) minimalSecurityLevel = fallback
      return SecurityLevel.valueOf(minimalSecurityLevel)
    }

    // endregion
    // region Implementation

    /** Is provided access control string matching biometry use request? */
    fun getUseBiometry(@AccessControl accessControl: String?): Boolean {
      return accessControl in setOf(
        AccessControl.BIOMETRY_ANY,
        AccessControl.BIOMETRY_CURRENT_SET,
        AccessControl.BIOMETRY_ANY_OR_DEVICE_PASSCODE,
        AccessControl.BIOMETRY_CURRENT_SET_OR_DEVICE_PASSCODE
      )
    }

    /** Is provided access control string matching passcode use request? */
    fun getUsePasscode(@AccessControl accessControl: String?): Boolean {
      return accessControl in setOf(
        AccessControl.DEVICE_PASSCODE,
        AccessControl.BIOMETRY_ANY_OR_DEVICE_PASSCODE,
        AccessControl.BIOMETRY_CURRENT_SET_OR_DEVICE_PASSCODE
      )
    }

    /** Extract user specified prompt info from options. */
    internal fun getPromptInfo(
      options: ReadableMap?,
      authenticators: Int?
    ): PromptInfo {
      val promptInfoOptionsMap =
        if (options != null && options.hasKey(Maps.AUTH_PROMPT)) options.getMap(Maps.AUTH_PROMPT)
        else null

      val promptInfoBuilder = PromptInfo.Builder()
      promptInfoBuilder.setTitle(
        promptInfoOptionsMap?.getString(AuthPromptOptions.TITLE) ?: "Authenticate to retrieve secret"
      )
      promptInfoOptionsMap?.getString(AuthPromptOptions.SUBTITLE)?.let {
        promptInfoBuilder.setSubtitle(it)
      }
      promptInfoOptionsMap?.getString(AuthPromptOptions.DESCRIPTION)?.let {
        promptInfoBuilder.setDescription(it)
      }

      if (authenticators != null) {
        promptInfoBuilder.setAllowedAuthenticators(authenticators)
      }
      val allowsPasscode = authenticators != null &&
        authenticators and BiometricManager.Authenticators.DEVICE_CREDENTIAL != 0
      if (!allowsPasscode) {
        promptInfoBuilder.setNegativeButtonText(
          promptInfoOptionsMap?.getString(AuthPromptOptions.CANCEL) ?: "Cancel"
        )
      }

      /* Bypass confirmation to avoid KeyStore unlock timeout being exceeded when using passive biometrics */
      promptInfoBuilder.setConfirmationRequired(false)
      return promptInfoBuilder.build()
    }

    /** Throw exception in case of empty credentials providing. */
    @Throws(EmptyParameterException::class)
    fun throwIfEmptyLoginPassword(username: String?, password: String?) {
      if (TextUtils.isEmpty(username) || TextUtils.isEmpty(password)) {
        throw EmptyParameterException("you passed empty or null username/password")
      }
    }

    /**
     * Throw exception if required security level does not match storage provided security level.
     */
    @Throws(KeychainException::class)
    fun throwIfInsufficientLevel(storage: CipherStorage, level: SecurityLevel) {
      if (storage.securityLevel().satisfiesSafetyThreshold(level)) {
        return
      }
      throw KeychainException(
        String.format(
          "Cipher Storage is too weak. Required security level is: %s, but only %s is provided",
          level.name,
          storage.securityLevel().name
        ),
        Errors.E_INVALID_PARAMETERS
      )
    }

    private fun getAliasOrDefault(alias: String?): String {
      return alias ?: EMPTY_STRING
    } // endregion
  }
}
