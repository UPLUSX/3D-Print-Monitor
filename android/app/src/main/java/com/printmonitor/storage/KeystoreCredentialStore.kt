package com.printmonitor.storage

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.printmonitor.model.CredentialStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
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

/**
 * 凭证存储（Android 版），对应 C# 的 `DpapiCredentialStore`。
 *
 * ## 与 DPAPI 的对应关系
 *
 * C# 版用 Windows DPAPI（`ProtectedData.Protect(..., CurrentUser)`）把 `deviceId -> 访问码` 的 JSON
 * 整体加密成 `credentials.bin`：密钥由 Windows 按当前用户托管，程序不接触明文密钥，换用户/换机器无法解密。
 * Android 没有 DPAPI，这里用等价思路：
 *
 * - **密钥托管**：在 Android Keystore 里生成一把不可导出的 AES-256 密钥（别名 [KEY_ALIAS]）。
 *   密钥材料只存在于 Keystore/TEE 中，应用进程拿不到原始字节，等同 DPAPI 的"当前用户/设备绑定"；
 *   卸载应用或清除应用数据时密钥一并销毁，旧密文随之失效。
 * - **加密算法**：AES-256-GCM（`AES/GCM/NoPadding`，128 位认证标签）。每次加密由 Keystore 生成随机 12 字节 IV，
 *   与密文一起保存；GCM 同时提供机密性与完整性（密文被篡改会解密失败），对应 DPAPI 的完整性保护。
 * - **附加认证数据（AAD）**：把设备主键的 UTF-8 字节作为 AAD，密文与设备条目绑定，
 *   不能把 A 设备的密文挪到 B 设备条目下复用（DPAPI 版是整包加密 + 附加熵，无逐条 AAD）。
 * - **附加熵**：C# 用固定附加熵 `"PrintMonitor.Credentials.v1"`；这里用"Keystore 密钥 + 逐条 AAD"承担同等作用，
 *   不再需要额外的固定字符串。
 * - **落盘**：C# 是整包 DPAPI 密文 `credentials.bin`；Android 版是与 JSON 存储同目录的 `credentials.json`，
 *   结构见 [CredentialFileDto]：`version`/`algorithm` + `entries: deviceId -> { iv, ciphertext }`，
 *   全部是 Base64 密文/IV，**任何位置都不出现明文访问码**。
 * - **失败处理**：与 C# 一致——文件损坏/版本不认识/解密失败（密钥失效、密文被篡改）时，把文件备份成
 *   `credentials.json.bak` 并当空处理，不向外抛异常，也不在异常消息或日志里带出任何明文；
 *   读取 IO 失败（被占用/无权限）当空但不备份。
 * - **异常消息**：只含异常类型名，不含设备访问码。设备主键为空时抛 [IllegalArgumentException]。
 *
 * ## 与 C# 的差异
 *
 * - C# 每次保存会整体重新加密整个字典；Android 版逐条独立加密，更新/删除某台设备时其余条目的密文保持不变
 *   （仍只存密文，不改明文语义）。
 * - C# 用 `deviceId -> 凭证` 的 OrdinalIgnoreCase 字典；Android 版同样按大小写不敏感查找/覆盖设备主键，
 *   但 AAD 使用条目里实际保存的键字符串，保证加密与解密一致。
 * - Keystore 密钥在设备恢复/密钥失效后不可恢复：旧密文无法解密，会按上面的"失败处理"备份并置空，
 *   需要用户重新录入访问码（DPAPI 在换用户/换机器时同理）。
 *
 * ## 测试说明（重要）
 *
 * 本类依赖 Android Keystore（`AndroidKeyStore` provider）与 `android.content.Context`，在本地 JVM 单元测试中不可用，
 * 因此**不写 JUnit4 单元测试**；JSON 存储的纯逻辑由 `src/test` 下的测试覆盖。凭证部分需要**仪器测试
 * （`androidTest`，真机或模拟器）**覆盖：首次写入生成密钥、重建实例/重启后仍可解密、落盘文件不含明文且
 * 不是明文字节、篡改密文后返回 null 并生成 `.bak`、密钥失效/无密钥时返回 null、删除/传 null 等于删除、
 * 大小写不敏感、并发写入、异常消息不含明文等。
 *
 * @param context 任何 Context（内部只保留 `applicationContext`，不会泄漏 Activity）。
 */
class KeystoreCredentialStore(context: Context) : CredentialStore {
    private val appContext: Context = context.applicationContext ?: context
    private val dataFile: File = File(
        StorageDirectories.defaultDirectory(appContext),
        StorageDefaults.CREDENTIALS_FILE_NAME,
    )
    private val gate = Mutex()

    /**
     * Keystore 懒加载：`load(null)` 会访问 Android Keystore 服务，放到首次 IO 操作（已在 [Dispatchers.IO] 上）里做，
     * 避免构造对象时在主线程触发 binder/磁盘 IO。
     */
    private val keyStore: KeyStore by lazy {
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
    }

    /** 实际使用的密文文件路径（诊断用）；与四个 JSON 存储同目录：`filesDir/printmonitor/credentials.json`。 */
    val filePath: String get() = dataFile.path

    override suspend fun get(deviceId: String): String? {
        requireDeviceId(deviceId)
        return gate.withLock {
            withContext(Dispatchers.IO) {
                val entries = loadEntries()
                val storedId = entries.keyIgnoreCase(deviceId) ?: return@withContext null
                val entry = entries.getValue(storedId)
                try {
                    val key = loadKeyOrNull()
                    if (key == null) {
                        // 密钥不存在或已永久失效（例如系统恢复后仅密文被还原）：无法解密，按损坏处理。
                        StorageDefaults.backupCorrupt(dataFile)
                        return@withContext null
                    }
                    decrypt(storedId, entry, key)
                } catch (e: Exception) {
                    // 解密失败（密钥失效、密文被篡改或内容损坏）：备份后当空处理，不向外抛，也不带出任何明文。
                    StorageDefaults.backupCorrupt(dataFile)
                    null
                }
            }
        }
    }

    override suspend fun set(deviceId: String, secret: String?) {
        requireDeviceId(deviceId)
        if (secret == null) {
            // 传 null 等于删除（与 C# DpapiCredentialStore.SetAsync 一致）。
            delete(deviceId)
            return
        }
        val plainSecret: String = secret

        gate.withLock {
            withContext(Dispatchers.IO) {
                val entries = loadEntries()
                val key = try {
                    getOrCreateKey()
                } catch (e: GeneralSecurityException) {
                    throw cryptoFailure(e)
                } catch (e: ProviderException) {
                    throw cryptoFailure(e)
                }

                // 与 C# 的"整包解密后才能保存"语义对齐：已有条目必须能被当前密钥解开。
                // 若密钥已失效/被重建、或旧密文损坏，则整份旧密文视为损坏：备份成 .bak 后丢弃，
                // 只写入本次要保存的新条目，避免留下永远解不开的条目。
                val survivingEntries = try {
                    for ((id, entry) in entries) {
                        decrypt(id, entry, key)
                    }
                    entries
                } catch (_: Exception) {
                    StorageDefaults.backupCorrupt(dataFile)
                    LinkedHashMap()
                }

                val encrypted = try {
                    encrypt(deviceId, plainSecret, key)
                } catch (e: GeneralSecurityException) {
                    throw cryptoFailure(e)
                } catch (e: ProviderException) {
                    throw cryptoFailure(e)
                }
                survivingEntries.putKeyIgnoreCase(deviceId, encrypted)
                writeEntries(survivingEntries)
            }
        }
    }

    override suspend fun delete(deviceId: String) {
        requireDeviceId(deviceId)
        gate.withLock {
            withContext(Dispatchers.IO) {
                val entries = loadEntries()
                val storedId = entries.keyIgnoreCase(deviceId) ?: return@withContext
                entries.remove(storedId)
                writeEntries(entries)
            }
        }
    }

    // ---------------------------------------------------------------- 文件读写（仅在 IO 线程调用）

    /**
     * 读取密文封装并做结构校验；文件不存在/为空/读失败返回空 map；
     * 文件损坏/版本不认识时备份成 `.bak` 并返回空 map，不抛异常。
     */
    private suspend fun loadEntries(): LinkedHashMap<String, EncryptedSecretDto> {
        val empty = LinkedHashMap<String, EncryptedSecretDto>()
        val text = StorageDefaults.readTextOrNull(dataFile) ?: return empty
        try {
            val envelope = StorageJson.decode(CredentialFileDto.serializer(), text)
            if (envelope.version != CREDENTIAL_FORMAT_VERSION || envelope.algorithm != CREDENTIAL_ALGORITHM) {
                throw IllegalArgumentException("不支持的凭证文件版本或算法。")
            }
            val entries = LinkedHashMap<String, EncryptedSecretDto>()
            for ((id, entry) in envelope.entries) {
                entries.putKeyIgnoreCase(id, entry)
            }
            return entries
        } catch (e: Exception) {
            if (!e.isCorruptData()) throw e
            StorageDefaults.backupCorrupt(dataFile)
            return empty
        }
    }

    private suspend fun writeEntries(entries: Map<String, EncryptedSecretDto>) {
        val envelope = CredentialFileDto(
            version = CREDENTIAL_FORMAT_VERSION,
            algorithm = CREDENTIAL_ALGORITHM,
            entries = entries,
        )
        StorageDefaults.writeTextAtomic(dataFile, StorageJson.encode(CredentialFileDto.serializer(), envelope))
    }

    // ---------------------------------------------------------------- Android Keystore

    /** 取已有密钥；不存在或已永久失效时返回 null（失效的别名会被清理）。KeyStore 其他错误向上抛给调用方。 */
    private fun loadKeyOrNull(): SecretKey? {
        return try {
            keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        } catch (_: UnrecoverableKeyException) {
            // 密钥永久不可用（例如设备恢复后 Keystore 里的密钥失效）：删除别名，后续写入时重新生成。
            try {
                keyStore.deleteEntry(KEY_ALIAS)
            } catch (_: GeneralSecurityException) {
                // 删除失败无所谓：下次 getOrCreateKey 仍会尝试重建。
            }
            null
        }
    }

    /**
     * 取已有 AES-256-GCM 密钥，不存在则生成。
     * 密钥不可导出、`setUserAuthenticationRequired(false)`（访问码用于后台重连，不能要求用户认证），
     * `setRandomizedEncryptionRequired(true)`（IV 由 Keystore 生成）。
     */
    private fun getOrCreateKey(): SecretKey {
        try {
            val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) return existing
        } catch (_: UnrecoverableKeyException) {
            // 已有密钥永久不可用：删除别名后重建。旧密文随之不可解密，读取路径会按损坏备份并置空。
            try {
                keyStore.deleteEntry(KEY_ALIAS)
            } catch (_: GeneralSecurityException) {
                // 删除失败无所谓：下面的重建会覆盖失败原因。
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

    /**
     * 加密：`init(ENCRYPT_MODE, key)` 后由 Keystore 生成随机 IV（通过 `cipher.iv` 取出），设备主键作为 AAD。
     * 明文只在内存里短暂存在，`doFinal` 后立即清零字节数组（对应 C# `CryptographicOperations.ZeroMemory`）。
     */
    private fun encrypt(deviceId: String, plaintext: String, key: SecretKey): EncryptedSecretDto {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        // 注意：不要向 ENCRYPT_MODE 传 GCMParameterSpec——Keystore 在 randomized encryption required 下自行生成 IV。
        val iv = cipher.iv ?: throw IllegalStateException("AES-GCM 未生成 IV。")
        // 设备主键作为 AAD：密文与设备条目绑定，不能被挪到别的设备条目下复用。
        cipher.updateAAD(deviceId.toByteArray(Charsets.UTF_8))
        val plainBytes = plaintext.toByteArray(Charsets.UTF_8)
        val cipherBytes = try {
            cipher.doFinal(plainBytes)
        } finally {
            plainBytes.fill(0)
        }
        return EncryptedSecretDto(
            iv = Base64.getEncoder().encodeToString(iv),
            ciphertext = Base64.getEncoder().encodeToString(cipherBytes),
        )
    }

    /** 解密：用保存的 IV 与设备主键 AAD 还原明文；密文被篡改/密钥不匹配时 GCM 校验失败抛异常。 */
    private fun decrypt(deviceId: String, entry: EncryptedSecretDto, key: SecretKey): String {
        val iv = Base64.getDecoder().decode(entry.iv)
        val cipherBytes = Base64.getDecoder().decode(entry.ciphertext)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(deviceId.toByteArray(Charsets.UTF_8))
        val plainBytes = cipher.doFinal(cipherBytes)
        return try {
            String(plainBytes, Charsets.UTF_8)
        } finally {
            plainBytes.fill(0)
        }
    }

    // ---------------------------------------------------------------- 校验与异常

    private fun requireDeviceId(deviceId: String) {
        // 注意：这里只引用 deviceId，绝不能把凭证内容放进异常消息。
        if (deviceId.isBlank()) {
            throw IllegalArgumentException("设备主键不能为空。")
        }
    }

    /** 只保留异常类型名，绝不带任何数据（尤其访问码）。 */
    private fun cryptoFailure(error: Exception): IllegalStateException =
        IllegalStateException("凭证加密失败（${error.javaClass.simpleName}），请确认 Android Keystore 可用。")

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "printmonitor.credentials.v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
        const val KEY_SIZE_BITS = 256
    }
}

/** 凭证文件版本号与算法标识（写进密文封装，便于将来升级/识别）。 */
private const val CREDENTIAL_FORMAT_VERSION = 1
private const val CREDENTIAL_ALGORITHM = "AES-256-GCM"

/**
 * `credentials.json` 的封装结构：只有版本、算法名与逐条密文，不含任何明文访问码。
 * 对应 C# `credentials.bin`（DPAPI 整包加密的 `deviceId -> 访问码` JSON）。
 */
@Serializable
internal data class CredentialFileDto(
    val version: Int = CREDENTIAL_FORMAT_VERSION,
    val algorithm: String = CREDENTIAL_ALGORITHM,
    val entries: Map<String, EncryptedSecretDto> = emptyMap(),
)

/** 单条凭证密文：IV 是 Keystore 每次加密生成的随机 12 字节 GCM nonce（Base64），ciphertext 含 128 位认证标签（Base64）。 */
@Serializable
internal data class EncryptedSecretDto(
    val iv: String,
    val ciphertext: String,
)
