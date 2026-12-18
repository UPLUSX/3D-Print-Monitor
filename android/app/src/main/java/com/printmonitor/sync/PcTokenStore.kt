// PC 配对会话（PC 地址 + 长期令牌 + 本地 deviceId + PC 名称）的持久化。
//
// §8 安全：令牌与地址都用 Android Keystore 加密后落盘，**不写明文**；加密思路与
// storage/KeystoreCredentialStore.kt 一致（AES-256-GCM、Keystore 托管不可导出密钥、随机 IV、
// 密文含 128 位认证标签、原子写入、损坏备份为 .bak），只是独立密钥别名与独立文件。
//
// 访问码**不**存放在这里：访问码只走 CredentialStore（KeystoreCredentialStore）。
//
// 说明：Keystore / Context 在本地 JVM 单测不可用，因此本文件不写 JUnit 测试；
// 会话逻辑由 [PcTokenStore] 接口的假实现覆盖，Keystore 行为由真机/模拟器验证。
package com.printmonitor.sync

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.printmonitor.storage.StorageDefaults
import com.printmonitor.storage.StorageDirectories
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 一次成功的配对会话。toString() 已脱敏，绝不输出 token。 */
data class PcSyncSession(
    val pcHost: String,
    val pcPort: Int = SyncProtocol.DEFAULT_PORT,
    val token: String,
    val deviceId: String,
    val pcName: String = "",
) {
    /** 永远不要把 token 写进日志 / 异常 / UI。 */
    override fun toString(): String =
        "PcSyncSession(pcHost=$pcHost, pcPort=$pcPort, pcName=$pcName, deviceId=$deviceId, token=<redacted>)"
}

/** 配对会话存储接口（真实实现 [KeystorePcTokenStore]；测试用内存假实现）。 */
interface PcTokenStore {
    suspend fun load(): PcSyncSession?

    suspend fun save(session: PcSyncSession)

    suspend fun clear()
}

/**
 * Android Keystore 加密的会话存储：`filesDir/printmonitor/pc_sync_session.json` 里只有
 * `version` / `algorithm` / `iv` / `ciphertext`，没有明文 token 或地址。
 */
class KeystorePcTokenStore(context: Context) : PcTokenStore {
    private val appContext: Context = context.applicationContext ?: context
    private val dataFile: File = File(
        StorageDirectories.defaultDirectory(appContext),
        PC_SYNC_SESSION_FILE_NAME,
    )
    private val gate = Mutex()

    private val keyStore: KeyStore by lazy {
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    }

    /** 密文文件路径（诊断用；不含任何密钥内容）。 */
    val filePath: String get() = dataFile.path

    override suspend fun load(): PcSyncSession? = gate.withLock {
        withContext(Dispatchers.IO) {
            val text = StorageDefaults.readTextOrNull(dataFile) ?: return@withContext null
            try {
                val envelope = SyncJson.decodeFromString(PcSessionEnvelopeDto.serializer(), text)
                if (envelope.version != SESSION_FORMAT_VERSION || envelope.algorithm != SESSION_ALGORITHM) {
                    throw IllegalArgumentException("不支持的同步会话文件版本或算法。")
                }
                val key = loadKeyOrNull()
                if (key == null) {
                    StorageDefaults.backupCorrupt(dataFile)
                    return@withContext null
                }
                val plain = decrypt(envelope, key)
                val dto = SyncJson.decodeFromString(PcSessionPlainDto.serializer(), plain)
                if (dto.pcHost.isBlank() || dto.token.isBlank() || dto.pcPort !in 1..65535) {
                    throw IllegalArgumentException("同步会话内容不完整。")
                }
                PcSyncSession(
                    pcHost = dto.pcHost,
                    pcPort = dto.pcPort,
                    token = dto.token,
                    deviceId = dto.deviceId,
                    pcName = dto.pcName,
                )
            } catch (_: Exception) {
                // 文件损坏 / 密钥失效 / 密文被篡改：备份后当未配对处理；绝不把内容写进日志或异常。
                StorageDefaults.backupCorrupt(dataFile)
                null
            }
        }
    }

    override suspend fun save(session: PcSyncSession) {
        require(session.pcHost.isNotBlank() && session.token.isNotBlank()) { "同步会话缺少 PC 地址或令牌。" }
        gate.withLock {
            withContext(Dispatchers.IO) {
                val key = try {
                    getOrCreateKey()
                } catch (e: GeneralSecurityException) {
                    throw cryptoFailure(e)
                } catch (e: ProviderException) {
                    throw cryptoFailure(e)
                }
                val plain = SyncJson.encodeToString(
                    PcSessionPlainDto.serializer(),
                    PcSessionPlainDto(
                        pcHost = session.pcHost,
                        pcPort = session.pcPort,
                        token = session.token,
                        deviceId = session.deviceId,
                        pcName = session.pcName,
                    ),
                )
                val envelope = try {
                    encrypt(plain, key)
                } catch (e: GeneralSecurityException) {
                    throw cryptoFailure(e)
                } catch (e: ProviderException) {
                    throw cryptoFailure(e)
                }
                StorageDefaults.writeTextAtomic(
                    dataFile,
                    SyncJson.encodeToString(PcSessionEnvelopeDto.serializer(), envelope),
                )
            }
        }
    }

    override suspend fun clear() {
        gate.withLock {
            withContext(Dispatchers.IO) {
                try {
                    if (dataFile.exists()) {
                        if (!dataFile.delete()) {
                            // 删除失败退而求其次：覆写成空文件（load 会当作未配对），不留下旧密文。
                            StorageDefaults.writeTextAtomic(dataFile, "")
                        }
                    }
                } catch (_: Exception) {
                    // 清理失败不抛出（下一次 load 失败也会按损坏处理）。
                }
            }
        }
    }

    // ---------------------------------------------------------------- Android Keystore

    private fun loadKeyOrNull(): SecretKey? {
        return try {
            keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        } catch (_: UnrecoverableKeyException) {
            try {
                keyStore.deleteEntry(KEY_ALIAS)
            } catch (_: GeneralSecurityException) {
                // 下次写入时重建。
            }
            null
        }
    }

    private fun getOrCreateKey(): SecretKey {
        try {
            val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return existing
        } catch (_: UnrecoverableKeyException) {
            try {
                keyStore.deleteEntry(KEY_ALIAS)
            } catch (_: GeneralSecurityException) {
                // 下面的重建会覆盖失败原因。
            }
        }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(KEY_SIZE_BITS)
                .setRandomizedEncryptionRequired(true)
                .setUserAuthenticationRequired(false)
                .build(),
        )
        return generator.generateKey()
    }

    // ---------------------------------------------------------------- AES-GCM

    private fun encrypt(plaintext: String, key: SecretKey): PcSessionEnvelopeDto {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv ?: throw IllegalStateException("AES-GCM 未生成 IV。")
        cipher.updateAAD(AAD.toByteArray(Charsets.UTF_8))
        val plainBytes = plaintext.toByteArray(Charsets.UTF_8)
        val cipherBytes = try {
            cipher.doFinal(plainBytes)
        } finally {
            plainBytes.fill(0)
        }
        return PcSessionEnvelopeDto(
            iv = Base64.getEncoder().encodeToString(iv),
            ciphertext = Base64.getEncoder().encodeToString(cipherBytes),
        )
    }

    private fun decrypt(envelope: PcSessionEnvelopeDto, key: SecretKey): String {
        val iv = Base64.getDecoder().decode(envelope.iv)
        val cipherBytes = Base64.getDecoder().decode(envelope.ciphertext)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(AAD.toByteArray(Charsets.UTF_8))
        val plainBytes = cipher.doFinal(cipherBytes)
        return try {
            String(plainBytes, Charsets.UTF_8)
        } finally {
            plainBytes.fill(0)
        }
    }

    /** 只保留异常类型名，绝不带出令牌 / 地址。 */
    private fun cryptoFailure(error: Exception): IllegalStateException =
        IllegalStateException("同步会话加密失败（${error.javaClass.simpleName}），请确认 Android Keystore 可用。")

    private companion object {
        const val PC_SYNC_SESSION_FILE_NAME = "pc_sync_session.json"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "printmonitor.pc_sync.v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
        const val KEY_SIZE_BITS = 256
        const val AAD = "printmonitor.pc-sync.session.v1"
        const val SESSION_FORMAT_VERSION = 1
        const val SESSION_ALGORITHM = "AES-256-GCM"
    }
}

/** 会话明文（只存在于内存与加密前的短暂明文缓冲区，不直接落盘）。 */
@Serializable
internal data class PcSessionPlainDto(
    val pcHost: String,
    val pcPort: Int,
    val token: String,
    val deviceId: String,
    val pcName: String = "",
)

/** 落盘封装：只有版本、算法名、IV 与密文，不含明文 token / 地址。 */
@Serializable
internal data class PcSessionEnvelopeDto(
    val version: Int = 1,
    val algorithm: String = "AES-256-GCM",
    val iv: String,
    val ciphertext: String,
)
