package com.adguard.cryptowallet.biometric_cipher.services

import com.adguard.cryptowallet.biometric_cipher.enums.BiometricStatus
import com.adguard.cryptowallet.biometric_cipher.enums.TPMStatus
import com.adguard.cryptowallet.biometric_cipher.exceptions.BiometricException
import com.adguard.cryptowallet.biometric_cipher.repositories.SecureRepository
import javax.crypto.Cipher

class SecureServiceImpl(
    private val secureRepository: SecureRepository,
    private val authenticateService: AuthenticateService
) : SecureService {
    override suspend fun getTPMStatus(): TPMStatus =
        if (secureRepository.isHardwareBackedKeyStoreAvailable()) {
            TPMStatus.SUPPORTED
        } else {
            TPMStatus.UNSUPPORTED
        }

    @Throws(Exception::class)
    override suspend fun generateKey(tag: String) {
        if (!checkCryptoStatus()) {
            throw BiometricException.BiometricNotSupported()
        }

        secureRepository.generateKey(tag)
    }

    @Throws(Exception::class)
    override suspend fun encrypt(tag: String, data: String): String {
        if (!checkCryptoStatus()) {
            throw BiometricException.BiometricNotSupported()
        }

        val secretKey = secureRepository.getSecretKey(tag)
        val cipher = secureRepository.getCipher(secretKey, Cipher.ENCRYPT_MODE)
        val authCipher = authenticateService.authenticateUser(cipher)
        val encryptedData = secureRepository.encrypt(authCipher, data)

        return encryptedData
    }

    @Throws(Exception::class)
    override suspend fun decrypt(tag: String, data: String): String {
        if (!checkCryptoStatus()) {
            throw BiometricException.BiometricNotSupported()
        }

        val secretKey = secureRepository.getSecretKey(tag)
        val spec = secureRepository.getGCMParameterSpec(data)
        val cipher = secureRepository.getCipher(secretKey, Cipher.DECRYPT_MODE, spec)
        val authCipher = authenticateService.authenticateUser(cipher)
        val decryptedData = secureRepository.decrypt(authCipher, data)

        return decryptedData
    }

    @Throws(Exception::class)
    override fun deleteKey(tag: String) {
        // Deletion needs neither biometrics nor secure hardware, and gating it strands a key this
        // device can no longer use. isKeyValid is ungated for the same reason.
        secureRepository.deleteKey(tag)
    }

    override fun isKeyValid(tag: String): Boolean = secureRepository.isKeyValid(tag)

    private suspend fun checkCryptoStatus(): Boolean =
        getTPMStatus() == TPMStatus.SUPPORTED
                && authenticateService.getBiometryStatus() == BiometricStatus.SUPPORTED

}
