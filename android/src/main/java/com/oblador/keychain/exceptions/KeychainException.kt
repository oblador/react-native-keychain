package com.oblador.keychain.exceptions

import android.security.keystore.KeyPermanentlyInvalidatedException
import com.oblador.keychain.KeychainModule.Errors
import java.security.GeneralSecurityException

internal fun Throwable.isPermanentlyInvalidated(): Boolean =
  generateSequence(this) { it.cause }.any { it is KeyPermanentlyInvalidatedException }

class KeychainException : GeneralSecurityException {
  val errorCode: String

  constructor(message: String?) : super(message) {
    this.errorCode = Errors.E_INTERNAL_ERROR
  }

  constructor(message: String?, errorCode: String) : super(message) {
    this.errorCode = errorCode
  }

  constructor(message: String?, t: Throwable?) : super(message, t) {
    this.errorCode = when {
      t?.isPermanentlyInvalidated() == true -> Errors.E_AUTH_INVALIDATED
      t is KeyStoreAccessException -> Errors.E_STORAGE_ACCESS_ERROR
      t is KeychainException -> t.errorCode
      else -> Errors.E_INTERNAL_ERROR
    }
  }
}
