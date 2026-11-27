package com.adguard.cryptowallet.biometric_cipher.repositories

import android.content.pm.PackageManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.util.Base64
import com.adguard.cryptowallet.biometric_cipher.errors.ErrorType
import com.adguard.cryptowallet.biometric_cipher.exceptions.CryptographicException
import com.adguard.cryptowallet.biometric_cipher.objects.SecureObjects
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.InvalidAlgorithmParameterException
import java.security.KeyStore
import java.security.NoSuchAlgorithmException
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.IllegalBlockSizeException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@RunWith(RobolectricTestRunner::class)
class SecureRepositoryTest {

    private lateinit var packageManager: PackageManager
    private lateinit var repository: SecureRepositoryImpl

    @Before
    fun setUp() {
        packageManager = mock()
        repository = SecureRepositoryImpl(packageManager, ioDispatcher = Dispatchers.Unconfined)
    }

    // ------------------------------------------------------------------------
    //  buildKeyGenParameterSpec — parameters of the wrapping key
    // ------------------------------------------------------------------------
    @Test
    @Config(sdk = [30])
    fun `buildKeyGenParameterSpec sets a 256-bit AES key size`() {
        val spec = repository.buildKeyGenParameterSpec(TEST_KEY_ALIAS)

        assertEquals(KEY_SIZE, spec.keySize)
    }

    @Test
    @Config(sdk = [30])
    fun `buildKeyGenParameterSpec requires per-use strong biometric authentication on API 30 and above`() {
        val spec = repository.buildKeyGenParameterSpec(TEST_KEY_ALIAS)

        assertTrue(spec.isUserAuthenticationRequired)
        assertEquals(KeyProperties.AUTH_BIOMETRIC_STRONG, spec.userAuthenticationType)
        assertEquals(0, spec.userAuthenticationValidityDurationSeconds)
    }

    @Test
    @Config(sdk = [30])
    fun `buildKeyGenParameterSpec keeps strong biometric authentication when the device reports no biometric hardware`() {
        val spec = repository.buildKeyGenParameterSpec(TEST_KEY_ALIAS)

        assertTrue(spec.isUserAuthenticationRequired)
        assertEquals(KeyProperties.AUTH_BIOMETRIC_STRONG, spec.userAuthenticationType)
        assertEquals(0, spec.userAuthenticationValidityDurationSeconds)
    }

    @Test
    @Config(sdk = [29])
    fun `buildKeyGenParameterSpec requires authentication for every use below API 30`() {
        val spec = repository.buildKeyGenParameterSpec(TEST_KEY_ALIAS)

        assertTrue(spec.isUserAuthenticationRequired)
        assertEquals(-1, spec.userAuthenticationValidityDurationSeconds)
    }

    @Test
    @Config(sdk = [26])
    fun `buildKeyGenParameterSpec builds on API below 28 where StrongBox is unavailable`() {
        val spec = repository.buildKeyGenParameterSpec(TEST_KEY_ALIAS)

        assertEquals(KEY_SIZE, spec.keySize)
        assertEquals(KeyProperties.ENCRYPTION_PADDING_NONE, spec.encryptionPaddings.single())
    }

    @Test
    @Config(sdk = [28])
    fun `buildKeyGenParameterSpec enables StrongBox when the device has it`() {
        whenever(packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE))
            .thenReturn(true)

        val spec = repository.buildKeyGenParameterSpec(TEST_KEY_ALIAS)

        assertTrue(spec.isStrongBoxBacked)
    }

    @Test
    @Config(sdk = [28])
    fun `buildKeyGenParameterSpec leaves StrongBox off when the device lacks it`() {
        whenever(packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE))
            .thenReturn(false)

        val spec = repository.buildKeyGenParameterSpec(TEST_KEY_ALIAS)

        assertFalse(spec.isStrongBoxBacked)
    }

    // ------------------------------------------------------------------------
    //  hasSecureHardwareProtection — the KeyInfo fact to boolean mapping
    // ------------------------------------------------------------------------
    // The `sdkInt` value is passed in rather than pinned through @Config so both the API-31+
    // branch and the API 23–30 branch are exercised explicitly. The class-level SDK only has to
    // provide the KeyProperties.SECURITY_LEVEL_* constants, which API 31+ defines.
    @Test
    @Config(sdk = [33])
    fun `hasSecureHardwareProtection is true for a trusted-environment key on API 31 and above`() {
        val hardwareBacked = repository.hasSecureHardwareProtection(
            sdkInt = 31,
            securityLevel = KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT,
            isInsideSecureHardware = false,
        )

        assertTrue(hardwareBacked)
    }

    @Test
    @Config(sdk = [33])
    fun `hasSecureHardwareProtection is true for a StrongBox key on API 31 and above`() {
        val hardwareBacked = repository.hasSecureHardwareProtection(
            sdkInt = 31,
            securityLevel = KeyProperties.SECURITY_LEVEL_STRONGBOX,
            isInsideSecureHardware = false,
        )

        assertTrue(hardwareBacked)
    }

    @Test
    @Config(sdk = [33])
    fun `hasSecureHardwareProtection is true for an unknown-secure key on API 31 and above`() {
        // Android documents SECURITY_LEVEL_UNKNOWN_SECURE as at least TEE-equivalent; the exact
        // level is hidden by the caller's target-API compatibility.
        val hardwareBacked = repository.hasSecureHardwareProtection(
            sdkInt = 31,
            securityLevel = KeyProperties.SECURITY_LEVEL_UNKNOWN_SECURE,
            isInsideSecureHardware = false,
        )

        assertTrue(hardwareBacked)
    }

    @Test
    @Config(sdk = [33])
    fun `hasSecureHardwareProtection is false for an unknown security level on API 31 and above`() {
        // `isInsideSecureHardware` is true so an inversion to the pre-API-31 path fails.
        val hardwareBacked = repository.hasSecureHardwareProtection(
            sdkInt = 31,
            securityLevel = KeyProperties.SECURITY_LEVEL_UNKNOWN,
            isInsideSecureHardware = true,
        )

        assertFalse(hardwareBacked)
    }

    @Test
    @Config(sdk = [33])
    fun `hasSecureHardwareProtection is false for a software-only key on API 31 and above`() {
        // `isInsideSecureHardware` is true so a branch inversion to the pre-API-31 path fails.
        val hardwareBacked = repository.hasSecureHardwareProtection(
            sdkInt = 31,
            securityLevel = KeyProperties.SECURITY_LEVEL_SOFTWARE,
            isInsideSecureHardware = true,
        )

        assertFalse(hardwareBacked)
    }

    @Test
    @Config(sdk = [33])
    fun `hasSecureHardwareProtection follows isInsideSecureHardware below API 31 when true`() {
        // `securityLevel` names secure hardware so an inverted API-level branch fails.
        val hardwareBacked = repository.hasSecureHardwareProtection(
            sdkInt = 30,
            securityLevel = KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT,
            isInsideSecureHardware = true,
        )

        assertTrue(hardwareBacked)
    }

    @Test
    @Config(sdk = [33])
    fun `hasSecureHardwareProtection follows isInsideSecureHardware below API 31 when false`() {
        // `securityLevel` names secure hardware so an inverted API-level branch fails.
        val hardwareBacked = repository.hasSecureHardwareProtection(
            sdkInt = 30,
            securityLevel = KeyProperties.SECURITY_LEVEL_STRONGBOX,
            isInsideSecureHardware = false,
        )

        assertFalse(hardwareBacked)
    }

    // ------------------------------------------------------------------------
    //  encrypt — doFinal failure wrapping
    // ------------------------------------------------------------------------
    @Test
    fun `encrypt throws EncryptionFailed when cipher doFinal throws AEADBadTagException`() {
        val cipher = mock<Cipher>()
        whenever(cipher.iv).thenReturn(ByteArray(12))
        whenever(cipher.doFinal(PLAINTEXT.toByteArray(Charsets.UTF_8)))
            .thenThrow(AEADBadTagException("tag mismatch"))

        val exception = assertThrows(CryptographicException.EncryptionFailed::class.java) {
            repository.encrypt(cipher, PLAINTEXT)
        }

        assertEquals(ErrorType.ENCRYPTION_ERROR.name, exception.code)
    }

    @Test
    fun `encrypt throws EncryptionFailed when cipher doFinal throws IllegalBlockSizeException`() {
        val cipher = mock<Cipher>()
        whenever(cipher.iv).thenReturn(ByteArray(12))
        whenever(cipher.doFinal(PLAINTEXT.toByteArray(Charsets.UTF_8)))
            .thenThrow(IllegalBlockSizeException("invalid block size"))

        val exception = assertThrows(CryptographicException.EncryptionFailed::class.java) {
            repository.encrypt(cipher, PLAINTEXT)
        }

        assertEquals(ErrorType.ENCRYPTION_ERROR.name, exception.code)
    }

    // ------------------------------------------------------------------------
    //  decrypt — doFinal failure wrapping
    // ------------------------------------------------------------------------
    @Test
    fun `decrypt throws DecryptionFailed when cipher doFinal throws AEADBadTagException`() {
        val iv = ByteArray(12) { 0x01 }
        val fakeCiphertext = ByteArray(16) { 0x02 }
        val encoded = Base64.encodeToString(iv + fakeCiphertext, Base64.NO_WRAP)

        val cipher = mock<Cipher>()
        whenever(cipher.doFinal(fakeCiphertext)).thenThrow(AEADBadTagException("tag mismatch"))

        val exception = assertThrows(CryptographicException.DecryptionFailed::class.java) {
            repository.decrypt(cipher, encoded)
        }

        assertEquals(ErrorType.DECRYPTION_ERROR.name, exception.code)
    }

    @Test
    fun `decrypt throws DecryptionFailed when cipher doFinal throws IllegalBlockSizeException`() {
        val iv = ByteArray(12) { 0x01 }
        val fakeCiphertext = ByteArray(16) { 0x02 }
        val encoded = Base64.encodeToString(iv + fakeCiphertext, Base64.NO_WRAP)

        val cipher = mock<Cipher>()
        whenever(cipher.doFinal(fakeCiphertext)).thenThrow(IllegalBlockSizeException("bad block"))

        val exception = assertThrows(CryptographicException.DecryptionFailed::class.java) {
            repository.decrypt(cipher, encoded)
        }

        assertEquals(ErrorType.DECRYPTION_ERROR.name, exception.code)
    }

    @Test
    fun `decrypt throws DecodeDataSizeInvalid when data is too short`() {
        val tooShort = Base64.encodeToString(ByteArray(5), Base64.NO_WRAP)
        val cipher = mock<Cipher>()

        assertThrows(CryptographicException.DecodeDataSizeInvalid::class.java) {
            repository.decrypt(cipher, tooShort)
        }
    }

    // ------------------------------------------------------------------------
    //  isHardwareBackedKeyStoreAvailable — the throw-away probe key's alias
    // ------------------------------------------------------------------------
    @Test
    fun `hardware probe never deletes an alias that a caller tag can produce`() {
        val keyStore = mock<KeyStore>()
        val keyGenerator = mock<KeyGenerator>()
        whenever(keyGenerator.init(any<KeyGenParameterSpec>()))
            .thenThrow(InvalidAlgorithmParameterException("probe key refused"))

        mockStatic(KeyStore::class.java).use { keyStoreStatic ->
            keyStoreStatic.`when`<KeyStore> { KeyStore.getInstance(SecureObjects.ANDROID_KEYSTORE) }
                .thenReturn(keyStore)

            mockStatic(KeyGenerator::class.java).use { keyGeneratorStatic ->
                keyGeneratorStatic.`when`<KeyGenerator> {
                    KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, SecureObjects.ANDROID_KEYSTORE)
                }.thenReturn(keyGenerator)

                assertFalse(runBlocking { repository.isHardwareBackedKeyStoreAvailable() })
            }
        }

        val deletedAliases = argumentCaptor<String>()
        verify(keyStore, atLeastOnce()).deleteEntry(deletedAliases.capture())
        assertTrue(deletedAliases.allValues.isNotEmpty())
        deletedAliases.allValues.forEach { alias ->
            // getKeyAliasFromTag(tag) is always KEY_PREFIX + tag, so no tag can name this alias.
            assertFalse(
                "probe deleted $alias, which a caller tag can produce",
                alias.startsWith(SecureObjects.KEY_PREFIX),
            )
        }
    }

    @Test
    fun `hardware probe deletes the probe key it generated when the probe fails`() {
        val keyStore = mock<KeyStore>()
        val keyGenerator = mock<KeyGenerator>()
        whenever(keyGenerator.generateKey()).thenReturn(mock<SecretKey>())

        mockStatic(KeyStore::class.java).use { keyStoreStatic ->
            keyStoreStatic.`when`<KeyStore> { KeyStore.getInstance(SecureObjects.ANDROID_KEYSTORE) }
                .thenReturn(keyStore)

            mockStatic(KeyGenerator::class.java).use { keyGeneratorStatic ->
                keyGeneratorStatic.`when`<KeyGenerator> {
                    KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, SecureObjects.ANDROID_KEYSTORE)
                }.thenReturn(keyGenerator)

                mockStatic(SecretKeyFactory::class.java).use { secretKeyFactoryStatic ->
                    secretKeyFactoryStatic.`when`<SecretKeyFactory> {
                        SecretKeyFactory.getInstance(
                            KeyProperties.KEY_ALGORITHM_AES,
                            SecureObjects.ANDROID_KEYSTORE,
                        )
                    }.thenThrow(NoSuchAlgorithmException("no keystore provider"))

                    assertFalse(runBlocking { repository.isHardwareBackedKeyStoreAvailable() })
                }
            }
        }

        val specCaptor = argumentCaptor<KeyGenParameterSpec>()
        verify(keyGenerator).init(specCaptor.capture())
        val probeAlias = specCaptor.firstValue.keystoreAlias
        verify(keyStore, atLeastOnce()).deleteEntry(probeAlias)
    }

    @Test
    fun `hardware probe alias lies outside the namespace a caller tag names`() {
        val probeAlias = repository.buildHardwareProbeKeyAlias()

        assertFalse(probeAlias.startsWith(SecureObjects.KEY_PREFIX))
    }

    @Test
    fun `hardware probe alias is unique for every probe`() {
        assertNotEquals(repository.buildHardwareProbeKeyAlias(), repository.buildHardwareProbeKeyAlias())
    }

    // ------------------------------------------------------------------------
    //  isHardwareBackedKeyStoreAvailable — a failed probe stays retryable
    // ------------------------------------------------------------------------
    @Test
    @Config(sdk = [31])
    fun `a failed hardware probe is retried and the next probe observes secure hardware`() {
        val keyStore = mock<KeyStore>()
        val keyGenerator = mock<KeyGenerator>()
        val secretKeyFactory = mock<SecretKeyFactory>()
        val probeKey = mock<SecretKey>()
        val hardwareKeyInfo = mock<KeyInfo>()
        whenever(keyGenerator.generateKey()).thenReturn(probeKey)
        whenever(secretKeyFactory.getKeySpec(probeKey, KeyInfo::class.java)).thenReturn(hardwareKeyInfo)
        whenever(hardwareKeyInfo.securityLevel)
            .thenReturn(KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT)

        mockStatic(KeyStore::class.java).use { keyStoreStatic ->
            keyStoreStatic.`when`<KeyStore> { KeyStore.getInstance(SecureObjects.ANDROID_KEYSTORE) }
                .thenReturn(keyStore)

            mockStatic(KeyGenerator::class.java).use { keyGeneratorStatic ->
                keyGeneratorStatic.`when`<KeyGenerator> {
                    KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, SecureObjects.ANDROID_KEYSTORE)
                }.thenReturn(keyGenerator)

                mockStatic(SecretKeyFactory::class.java).use { secretKeyFactoryStatic ->
                    // The first probe hits a transient keystore failure; the second succeeds.
                    secretKeyFactoryStatic.`when`<SecretKeyFactory> {
                        SecretKeyFactory.getInstance(
                            KeyProperties.KEY_ALGORITHM_AES,
                            SecureObjects.ANDROID_KEYSTORE,
                        )
                    }
                        .thenThrow(NoSuchAlgorithmException("keystore temporarily unavailable"))
                        .thenReturn(secretKeyFactory)

                    assertFalse(runBlocking { repository.isHardwareBackedKeyStoreAvailable() })
                    assertTrue(runBlocking { repository.isHardwareBackedKeyStoreAvailable() })
                    // The observed answer is memoised, so a third call probes nothing.
                    assertTrue(runBlocking { repository.isHardwareBackedKeyStoreAvailable() })
                }
            }
        }

        verify(keyGenerator, times(2)).generateKey()
        val probeSpecs = argumentCaptor<KeyGenParameterSpec>()
        verify(keyGenerator, times(2)).init(probeSpecs.capture())
        probeSpecs.allValues.forEach { spec ->
            verify(keyStore, atLeastOnce()).deleteEntry(spec.keystoreAlias)
        }
    }

    // ------------------------------------------------------------------------
    //  isHardwareBackedKeyStoreAvailable — one probe per instance
    // ------------------------------------------------------------------------
    @Test
    @Config(sdk = [31])
    fun `an observed software-only answer is computed once and later calls generate no probe key`() {
        val keyStore = mock<KeyStore>()
        val keyGenerator = mock<KeyGenerator>()
        val secretKeyFactory = mock<SecretKeyFactory>()
        val probeKey = mock<SecretKey>()
        val softwareKeyInfo = mock<KeyInfo>()
        whenever(keyGenerator.generateKey()).thenReturn(probeKey)
        whenever(secretKeyFactory.getKeySpec(probeKey, KeyInfo::class.java))
            .thenReturn(softwareKeyInfo)
        whenever(softwareKeyInfo.securityLevel).thenReturn(KeyProperties.SECURITY_LEVEL_SOFTWARE)

        mockStatic(KeyStore::class.java).use { keyStoreStatic ->
            keyStoreStatic.`when`<KeyStore> { KeyStore.getInstance(SecureObjects.ANDROID_KEYSTORE) }
                .thenReturn(keyStore)

            mockStatic(KeyGenerator::class.java).use { keyGeneratorStatic ->
                keyGeneratorStatic.`when`<KeyGenerator> {
                    KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, SecureObjects.ANDROID_KEYSTORE)
                }.thenReturn(keyGenerator)

                mockStatic(SecretKeyFactory::class.java).use { secretKeyFactoryStatic ->
                    secretKeyFactoryStatic.`when`<SecretKeyFactory> {
                        SecretKeyFactory.getInstance(
                            KeyProperties.KEY_ALGORITHM_AES,
                            SecureObjects.ANDROID_KEYSTORE,
                        )
                    }.thenReturn(secretKeyFactory)

                    // A successfully inspected software-only key is a completed answer, so it is
                    // cached and later calls must not generate another probe key.
                    assertFalse(runBlocking { repository.isHardwareBackedKeyStoreAvailable() })
                    assertFalse(runBlocking { repository.isHardwareBackedKeyStoreAvailable() })
                    assertFalse(runBlocking { repository.isHardwareBackedKeyStoreAvailable() })
                }
            }
        }

        verify(keyGenerator, times(1)).generateKey()
    }

    @Test
    @Config(sdk = [31])
    fun `an unknown-secure probe result is supported on every call with one probe`() {
        val keyStore = mock<KeyStore>()
        val keyGenerator = mock<KeyGenerator>()
        val secretKeyFactory = mock<SecretKeyFactory>()
        val probeKey = mock<SecretKey>()
        val unknownSecureKeyInfo = mock<KeyInfo>()
        whenever(keyGenerator.generateKey()).thenReturn(probeKey)
        whenever(secretKeyFactory.getKeySpec(probeKey, KeyInfo::class.java))
            .thenReturn(unknownSecureKeyInfo)
        whenever(unknownSecureKeyInfo.securityLevel)
            .thenReturn(KeyProperties.SECURITY_LEVEL_UNKNOWN_SECURE)

        mockStatic(KeyStore::class.java).use { keyStoreStatic ->
            keyStoreStatic.`when`<KeyStore> { KeyStore.getInstance(SecureObjects.ANDROID_KEYSTORE) }
                .thenReturn(keyStore)

            mockStatic(KeyGenerator::class.java).use { keyGeneratorStatic ->
                keyGeneratorStatic.`when`<KeyGenerator> {
                    KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, SecureObjects.ANDROID_KEYSTORE)
                }.thenReturn(keyGenerator)

                mockStatic(SecretKeyFactory::class.java).use { secretKeyFactoryStatic ->
                    secretKeyFactoryStatic.`when`<SecretKeyFactory> {
                        SecretKeyFactory.getInstance(
                            KeyProperties.KEY_ALGORITHM_AES,
                            SecureObjects.ANDROID_KEYSTORE,
                        )
                    }.thenReturn(secretKeyFactory)

                    // A documented secure sentinel is a completed answer: supported, and cached.
                    assertTrue(runBlocking { repository.isHardwareBackedKeyStoreAvailable() })
                    assertTrue(runBlocking { repository.isHardwareBackedKeyStoreAvailable() })
                    assertTrue(runBlocking { repository.isHardwareBackedKeyStoreAvailable() })
                }
            }
        }

        verify(keyGenerator, times(1)).generateKey()
    }

    // ------------------------------------------------------------------------
    //  isHardwareBackedKeyStoreAvailable — concurrent callers share one probe
    // ------------------------------------------------------------------------
    @Test
    fun `concurrent capability calls share a single probe`() = runTest {
        val probes = AtomicInteger(0)
        val release = CompletableDeferred<Unit>()
        val concurrentRepository = SecureRepositoryImpl(
            packageManager = mock(),
            ioDispatcher = Dispatchers.Unconfined,
        )
        concurrentRepository.useCapabilityProbe {
            probes.incrementAndGet()
            release.await()
            true
        }

        val callers = List(8) {
            async { concurrentRepository.isHardwareBackedKeyStoreAvailable() }
        }

        // Every caller is in flight: one inside the probe, the rest waiting on the lock.
        runCurrent()
        release.complete(Unit)
        advanceUntilIdle()

        assertTrue(callers.awaitAll().all { it })
        assertEquals("the probe must run once for concurrent callers", 1, probes.get())
    }

    // ------------------------------------------------------------------------
    //  isHardwareBackedKeyStoreAvailable — a cancelled caller is not an answer
    // ------------------------------------------------------------------------
    @Test
    fun `a cancelled probe propagates cancellation instead of answering unsupported`() = runTest {
        val cancelledRepository = SecureRepositoryImpl(
            packageManager = mock(),
            ioDispatcher = Dispatchers.Unconfined,
        )
        cancelledRepository.useCapabilityProbe { throw CancellationException("handler scope cancelled") }

        var answered: Boolean? = null
        var cancellation: CancellationException? = null
        try {
            answered = cancelledRepository.isHardwareBackedKeyStoreAvailable()
        } catch (e: CancellationException) {
            cancellation = e
        }

        assertNull("a cancelled caller must not be answered", answered)
        assertNotNull("cancellation must reach the caller", cancellation)
    }

    companion object {
        private const val PLAINTEXT = "test data"
        private const val TEST_KEY_ALIAS = "test_key_alias"
        private const val KEY_SIZE = 256
    }
}
