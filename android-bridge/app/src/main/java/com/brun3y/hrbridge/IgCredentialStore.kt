package com.brun3y.hrbridge

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Perfiles de credenciales de Instagram Live (URL RTMPS + clave) con
 * nombre, p. ej. «Cuenta principal».
 *
 * Seguridad:
 * - Todo el archivo va cifrado con AES-GCM; la clave vive en Android
 *   Keystore y nunca sale del hardware/TEE cuando está disponible.
 * - El archivo vive en noBackupFilesDir (excluido de Auto Backup y de
 *   copias en la nube) y además se excluye en las reglas de backup.
 * - La clave de transmisión nunca se escribe en logs, notificaciones ni
 *   mensajes de error; la UI la muestra enmascarada.
 * - La clave de Live Producer se renueva cada vez que se usa: reemplazar
 *   un perfil actualiza URL y clave juntos y aplica al siguiente envío.
 */
object IgCredentialStore {

    data class Profile(
        val id: String,
        val name: String,
        val url: String,
        val key: String
    )

    private const val KEY_ALIAS = "wristwave_ig_credentials"
    private const val FILE_NAME = "ig_profiles.enc"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
    private const val IV_BYTES = 12

    @Synchronized
    fun list(context: Context): List<Profile> = load(context)

    @Synchronized
    fun save(context: Context, profile: Profile): Profile {
        val profiles = load(context).toMutableList()
        val saved = if (profile.id.isEmpty()) {
            profile.copy(id = UUID.randomUUID().toString())
        } else profile
        val idx = profiles.indexOfFirst { it.id == saved.id }
        if (idx >= 0) profiles[idx] = saved else profiles.add(saved)
        persist(context, profiles)
        return saved
    }

    @Synchronized
    fun delete(context: Context, id: String) {
        persist(context, load(context).filterNot { it.id == id })
    }

    /**
     * Normaliza la URL de Live Producer si viene incompleta: al copiarla
     * a mano es fácil perder el final «:443/rtmp/» y pegar solo el host
     * (rtmps://edgetee-upload-….fbcdn.net). Para hosts de Meta sin ruta
     * se completa de forma segura; cualquier otra cosa se deja tal cual
     * para que la validación la rechace con un mensaje claro.
     */
    fun normalizeRtmpsUrl(raw: String): String {
        val url = raw.trim()
        if (!url.startsWith("rtmps://", ignoreCase = true)) return url
        val rest = url.substring("rtmps://".length).trimEnd('/')
        val authority = rest.substringBefore('/')
        val path = rest.substringAfter('/', "")
        val host = authority.substringBefore(':')
        val hasPort = authority.contains(':')
        if (path.isNotEmpty() || !host.endsWith(".fbcdn.net")) return url
        return if (hasPort) "rtmps://$authority/rtmp/"
        else "rtmps://$authority:443/rtmp/"
    }

    /** URL válida para Instagram Live Producer: RTMPS con host y ruta. */
    fun isValidRtmpsUrl(raw: String): Boolean {
        val url = normalizeRtmpsUrl(raw)
        if (!url.startsWith("rtmps://", ignoreCase = true)) return false
        val rest = url.substring("rtmps://".length)
        val host = rest.substringBefore('/').substringBefore(':')
        val path = rest.substringAfter('/', "").trim('/')
        return host.contains('.') && path.isNotEmpty()
    }

    /** Endpoint completo que se pasa al emisor RTMP (URL + clave). */
    fun endpoint(profile: Profile): String {
        val base = normalizeRtmpsUrl(profile.url).trimEnd('/')
        val key = profile.key.trim().trimStart('/')
        return "$base/$key"
    }

    // ------------------------------------------------------------ interno

    private fun file(context: Context): File =
        File(context.noBackupFilesDir, FILE_NAME)

    private fun load(context: Context): List<Profile> {
        val f = file(context)
        if (!f.exists()) return emptyList()
        return try {
            val raw = Base64.decode(f.readText().trim(), Base64.NO_WRAP)
            if (raw.size <= IV_BYTES) return emptyList()
            val iv = raw.copyOfRange(0, IV_BYTES)
            val cipherText = raw.copyOfRange(IV_BYTES, raw.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE, secretKey(),
                GCMParameterSpec(GCM_TAG_BITS, iv)
            )
            val json = String(cipher.doFinal(cipherText), Charsets.UTF_8)
            val array = JSONArray(json)
            buildList {
                for (i in 0 until array.length()) {
                    val o = array.getJSONObject(i)
                    add(
                        Profile(
                            id = o.optString("id"),
                            name = o.optString("name"),
                            url = o.optString("url"),
                            key = o.optString("key")
                        )
                    )
                }
            }
        } catch (_: Exception) {
            // Archivo corrupto o clave invalidada: no crashear; la UI
            // mostrará que no hay perfiles y Bruney puede volver a pegar.
            emptyList()
        }
    }

    private fun persist(context: Context, profiles: List<Profile>) {
        val array = JSONArray()
        profiles.forEach { p ->
            array.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name)
                    .put("url", p.url)
                    .put("key", p.key)
            )
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val cipherText = cipher.doFinal(
            array.toString().toByteArray(Charsets.UTF_8)
        )
        val out = Base64.encodeToString(iv + cipherText, Base64.NO_WRAP)
        val tmp = File(context.noBackupFilesDir, "$FILE_NAME.tmp")
        tmp.writeText(out)
        tmp.renameTo(file(context))
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
        }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)
            ?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"
        )
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }
}
