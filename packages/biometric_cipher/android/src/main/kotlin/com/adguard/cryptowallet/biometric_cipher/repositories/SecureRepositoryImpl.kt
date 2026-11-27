package com.adguard.cryptowallet.biometric_cipher.repositories

import android.content.pm.PackageManager
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import com.adguard.cryptowallet.biometric_cipher.exceptions.CryptographicException
import com.adguard.cryptowallet.biometric_cipher.objects.SecureObjects
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class SecureRepositoryImpl(
    private val packageManager: PackageManager,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : SecureRepository {
    private var probeCapability: suspend () -> Boolean = { probeHardwareBackedKeyStore() }

    /** Test seam: production always probes the real keystore. */
    internal fun useCapabilityProbe(probe: suspend () -> Boolean) {
        probeCapability = probe
    }

    private val capabilityLock = Mutex()

    @Volatile
    private var hardwareBackedKeyStoreAvailable: Boolean? = null

    override fun generateKey(tag: String) {
        val keyStore = KeyStore.getInstance(SecureObjects.ANDROID_KEYSTORE)
        keyStore.load(null)

        val keyAlias = getKeyAliasFromTag(tag)
        if (keyStore.containsAlias(keyAlias)) {
            throw CryptographicException.KeyAlreadyExists()
        }


        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, SecureObjects.ANDROID_KEYSTORE
        )

        keyGenerator.init(buildKeyGenParameterSpec(keyAlias))

        keyGenerator.generateKey()

        return
    }

    /**
     * Builds the parameters of the wrapping key generated under [keyAlias].
     *
     * Kept separate from [generateKey] so a JVM test can inspect them without an `AndroidKeyStore`.
     */
    internal fun buildKeyGenParameterSpec(keyAlias: String): KeyGenParameterSpec {
        val keyGenParameterSpecBuilder = KeyGenParameterSpec.Builder(
            keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .setKeySize(KEY_SIZE)

        // setIsStrongBoxBacked is API 28: calling it on an older platform cannot link at runtime.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            keyGenParameterSpecBuilder.setIsStrongBoxBacked(isStrongBoxAvailable())
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            keyGenParameterSpecBuilder.setUserAuthenticationParameters(
                AUTHENTICATION_TIMEOUT, KeyProperties.AUTH_BIOMETRIC_STRONG
            )
        } else {
            @Suppress("DEPRECATION")
            keyGenParameterSpecBuilder.setUserAuthenticationValidityDurationSeconds(
                AUTHENTICATION_VALIDITY_DURATION_SECONDS
            )
        }
        keyGenParameterSpecBuilder.setUserAuthenticationRequired(true)

        return keyGenParameterSpecBuilder.build()
    }

    @Throws(Exception::class)
    override fun getSecretKey(tag: String): SecretKey {
        val keyStore = KeyStore.getInstance(SecureObjects.ANDROID_KEYSTORE)
        keyStore.load(null)

        val keyAlias = getKeyAliasFromTag(tag)
        if (!keyStore.containsAlias(keyAlias)) {
            throw CryptographicException.KeyNotFound()
        }

        val secretKeyEntry = keyStore.getEntry(
            keyAlias, null
        ) as KeyStore.SecretKeyEntry

        return secretKeyEntry.secretKey
    }

    override fun getCipher(secretKey: SecretKey, optMode: Int, spec: GCMParameterSpec?): Cipher =
        Cipher.getInstance(SecureObjects.TRANSFORMATION).apply {
            try {
                if (spec != null) {
                    init(optMode, secretKey, spec)
                } else {
                    init(optMode, secretKey)
                }
            } catch (e: KeyPermanentlyInvalidatedException) {
                throw CryptographicException.KeyPermanentlyInvalidated(e)
            }
        }

    override fun encrypt(cipher: Cipher, data: String): String {
        val iv = cipher.iv
        val encryptedData = try {
            cipher.doFinal(data.toByteArray(Charsets.UTF_8))
        } catch (e: Exception) {
            throw CryptographicException.EncryptionFailed(e)
        }
        val encryptedDataWithIv = iv + encryptedData
        val encodedData = Base64.encodeToString(encryptedDataWithIv, Base64.NO_WRAP)

        return encodedData
    }

    @Throws(Exception::class)
    override fun getGCMParameterSpec(data: String): GCMParameterSpec {
        val decodedData = Base64.decode(data, Base64.NO_WRAP)
        if (decodedData.size <= IV_LENGTH) {
            throw CryptographicException.DecodeDataSizeInvalid()
        }

        val iv = decodedData.sliceArray(0 until IV_LENGTH)
        val spec = GCMParameterSpec(AUTHENTICATION_TAG_LENGTH, iv)

        return spec
    }

    @Throws(Exception::class)
    override fun decrypt(cipher: Cipher, data: String): String {
        val decodedData = Base64.decode(data, Base64.NO_WRAP)
        if (decodedData.size <= IV_LENGTH) {
            throw CryptographicException.DecodeDataSizeInvalid()
        }
        val cipherText = decodedData.sliceArray(IV_LENGTH until decodedData.size)
        val decryptedData = try {
            cipher.doFinal(cipherText)
        } catch (e: Exception) {
            throw CryptographicException.DecryptionFailed(e)
        }

        return String(decryptedData, Charsets.UTF_8)
    }

    override fun deleteKey(tag: String) {
        val keyStore = KeyStore.getInstance(SecureObjects.ANDROID_KEYSTORE)
        keyStore.load(null)

        keyStore.deleteEntry(getKeyAliasFromTag(tag))
    }

    override fun isKeyValid(tag: String): Boolean {
        val keyStore = KeyStore.getInstance(SecureObjects.ANDROID_KEYSTORE)
        keyStore.load(null)

        val key = keyStore.getKey(getKeyAliasFromTag(tag), null) ?: return false

        return try {
            val cipher = Cipher.getInstance(SecureObjects.TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            true
        } catch (e: KeyPermanentlyInvalidatedException) {
            false
        }
    }

    /**
     * Answers whether keys generated in the `AndroidKeyStore` are protected by secure hardware.
     *
     * A completed probe is cached in [hardwareBackedKeyStoreAvailable]; one that could not be
     * completed fails closed for this call only, so a transient keystore failure is retried.
     */
    override suspend fun isHardwareBackedKeyStoreAvailable(): Boolean {
        hardwareBackedKeyStoreAvailable?.let { return it }

        return try {
            capabilityLock.withLock {
                hardwareBackedKeyStoreAvailable?.let { return@withLock it }
                withContext(ioDispatcher) { probeCapability() }
                    .also { hardwareBackedKeyStoreAvailable = it }
            }
        } catch (e: CancellationException) {
            // A cancelled caller is not a capability answer: let the cancellation through.
            throw e
        } catch (e: Exception) {
            // Unknown, not unsupported: report "no" now, retry the probe next time.
            false
        }
    }

    /**
     * Probes the keystore for secure-hardware protection.
     *
     * `KeyInfo` can only be read from an existing key, so this probes with a throw-away
     * unauthenticated AES key and inspects its protection level. It throws when the probe cannot be
     * completed, so the caller can keep that result retryable.
     */
    private fun probeHardwareBackedKeyStore(): Boolean {
        val keyStore = KeyStore.getInstance(SecureObjects.ANDROID_KEYSTORE).apply { load(null) }

        val probeAlias = buildHardwareProbeKeyAlias()

        return try {
            val keyGenerator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, SecureObjects.ANDROID_KEYSTORE
            )
            keyGenerator.init(buildHardwareProbeKeyGenParameterSpec(probeAlias))
            val probeKey = keyGenerator.generateKey()

            val secretKeyFactory = SecretKeyFactory.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, SecureObjects.ANDROID_KEYSTORE
            )
            val keyInfo = secretKeyFactory.getKeySpec(probeKey, KeyInfo::class.java) as KeyInfo

            hasSecureHardwareProtection(keyInfo)
        } finally {
            try {
                keyStore.deleteEntry(probeAlias)
            } catch (e: Exception) {
                // A leftover probe key must never fail the availability check.
            }
        }
    }

    /**
     * Builds the alias of the throw-away key [isHardwareBackedKeyStoreAvailable] probes.
     *
     * The prefix stays outside [getKeyAliasFromTag]'s namespace and the UUID keeps concurrent
     * probes apart, so cleanup can only delete this probe's own key.
     */
    internal fun buildHardwareProbeKeyAlias(): String =
        "$HARDWARE_PROBE_KEY_ALIAS_PREFIX${UUID.randomUUID()}"

    /**
     * Builds the parameters of the throw-away key [isHardwareBackedKeyStoreAvailable] probes.
     *
     * It must stay unauthenticated: the check runs before any user interaction, so it cannot depend
     * on a configured secure lock screen.
     */
    private fun buildHardwareProbeKeyGenParameterSpec(keyAlias: String): KeyGenParameterSpec =
        KeyGenParameterSpec.Builder(
            keyAlias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(KEY_SIZE)
            .build()

    /**
     * Reads the platform facts describing a probed [KeyInfo] and maps them through
     * [hasSecureHardwareProtection]. `securityLevel` exists only from API 31; below it the
     * platform reports the same fact as `isInsideSecureHardware`.
     */
    @Suppress("DEPRECATION")
    private fun hasSecureHardwareProtection(keyInfo: KeyInfo): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return hasSecureHardwareProtection(
                sdkInt = Build.VERSION.SDK_INT,
                securityLevel = keyInfo.securityLevel,
                isInsideSecureHardware = false,
            )
        }
        return hasSecureHardwareProtection(
            sdkInt = Build.VERSION.SDK_INT,
            securityLevel = SECURITY_LEVEL_NOT_READ_BELOW_S,
            isInsideSecureHardware = keyInfo.isInsideSecureHardware,
        )
    }

    /**
     * Maps a probed security level (API 31+) or `isInsideSecureHardware` (API 23–30) to "protected
     * by secure hardware".
     *
     * `SECURITY_LEVEL_UNKNOWN_SECURE` counts as hardware-backed: the platform documents it as at
     * least `TRUSTED_ENVIRONMENT`-equivalent, with the exact level hidden by the caller's target-API
     * compatibility. `SECURITY_LEVEL_UNKNOWN` and `SECURITY_LEVEL_SOFTWARE` stay unsupported.
     *
     * Kept pure and API-level-parameterised so the branch cannot be inverted without a failing test.
     */
    internal fun hasSecureHardwareProtection(
        sdkInt: Int,
        securityLevel: Int,
        isInsideSecureHardware: Boolean,
    ): Boolean =
        if (sdkInt >= Build.VERSION_CODES.S) {
            securityLevel == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT ||
                    securityLevel == KeyProperties.SECURITY_LEVEL_STRONGBOX ||
                    securityLevel == KeyProperties.SECURITY_LEVEL_UNKNOWN_SECURE
        } else {
            isInsideSecureHardware
        }

    private fun isStrongBoxAvailable(): Boolean =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            false
        } else {
            packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
        }

    private fun getKeyAliasFromTag(tag: String): String = "${SecureObjects.KEY_PREFIX}$tag"

    companion object {
        // 0 = require fresh biometric authentication for every cryptographic operation (no time-based grace period).
        // This is intentional: paired with AUTH_BIOMETRIC_STRONG, every encrypt/decrypt requires a new biometric prompt.
        private const val AUTHENTICATION_TIMEOUT = 0

        // -1 = authentication must happen for every use of the key; the platform documents it as the
        // per-use value for the pre-API-30 builder, where a 0-length validity window is not equivalent.
        private const val AUTHENTICATION_VALIDITY_DURATION_SECONDS = -1
        private const val KEY_SIZE = 256
        // Outside SecureObjects.KEY_PREFIX on purpose: no caller tag can produce this alias
        // through getKeyAliasFromTag(), so the probe's cleanup never deletes a caller's key.
        private const val HARDWARE_PROBE_KEY_ALIAS_PREFIX = "hardware_probe_"
        // Read only on API 31+; Int.MIN_VALUE cannot match a real level, so an inverted branch cannot pass.
        private const val SECURITY_LEVEL_NOT_READ_BELOW_S = Int.MIN_VALUE
        private const val IV_LENGTH = 12
        private const val AUTHENTICATION_TAG_LENGTH = 128
    }
}
