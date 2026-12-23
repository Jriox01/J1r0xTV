package tv.j1r0x.app.data.api

import android.content.Context
import android.os.Build
import android.security.keystore.*
import android.util.AtomicFile
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.io.File
import java.security.KeyStore
import javax.crypto.*
import javax.crypto.spec.GCMParameterSpec

class SourceStore(context: Context) : tv.j1r0x.app.data.repository.SourceReader {
    private val file = AtomicFile(File(context.noBackupFilesDir,"sources.v1"))
    private val lock = Mutex()
    private val alias = "j1rox.sources.v1"

    private fun cipher(iv: ByteArray? = null): Cipher {
        check(Build.VERSION.SDK_INT >= 23)
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = store.getKey(alias,null) ?: run {
            check(iv == null)
            KeyGenerator.getInstance("AES","AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build())
            }.generateKey()
        }
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            if (iv == null) init(Cipher.ENCRYPT_MODE,key)
            else init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,iv))
        }
    }

    override suspend fun read() = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!file.baseFile.exists()) return@withLock emptyList<SourceConfiguration>()
            val bytes = file.readFully()
            SourceCodec.decode(bytes, cipher(bytes.copyOf(12)))
        }
    }

    suspend fun save(list: List<SourceConfiguration>) = withContext(Dispatchers.IO) {
        lock.withLock {
            val bytes = SourceCodec.encode(list,cipher())
            val out = file.startWrite()
            try {
                out.write(bytes)
                file.finishWrite(out)
            } catch (e: Exception) {
                file.failWrite(out)
                throw e
            }
        }
    }
}

internal object SourceCodec {
    fun decode(bytes: ByteArray, aes: Cipher): List<SourceConfiguration> {
        val data = aes.doFinal(bytes,12,bytes.size-12)
        return Json.parseToJsonElement(data.decodeToString()).jsonArray.map {
            val o = it.jsonObject
            fun field(k: String) = o.getValue(k).jsonPrimitive.content
            SourceConfiguration(field("id"),field("name"),field("base"),Auth.valueOf(field("auth")),
                field("login"),field("secret"),field("enabled").toBooleanStrict(),
                o["role"]?.let { ApiRole.valueOf(field("role")) } ?: ApiRole.CATALOG,
                o["catalogId"]?.jsonPrimitive?.content.orEmpty())
        }
    }

    fun encode(list: List<SourceConfiguration>, aes: Cipher): ByteArray {
        val data = buildJsonArray {
            list.forEach {
                addJsonObject {
                    put("id",it.id); put("base",it.base); put("name",it.name)
                    put("auth",it.auth.name); put("enabled",it.enabled)
                    put("role",it.role.name); put("catalogId",it.catalogId)
                    put("login",it.login); put("secret",it.secret)
                }
            }
        }
        return aes.iv + aes.doFinal(data.toString().encodeToByteArray())
    }
}
