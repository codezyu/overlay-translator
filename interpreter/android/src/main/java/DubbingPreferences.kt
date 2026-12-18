package app.interpreter.bili

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import java.util.Base64
import org.json.JSONObject

data class ServiceProfile(val model: String, val key: String) {
    override fun toString() = "ServiceProfile(<redacted>)"
}

object OptionsCodec {
    private val aad = "app.interpreter.bili/dubbing/settings/1".toByteArray()

    fun encode(value: DubbingOptions, key: SecretKey): String {
        val profiles = JSONObject()
        for ((service, profile) in value.profiles + (value.service to ServiceProfile(value.model,value.textKey))) {
            profiles.put(service.name,JSONObject().put("model",profile.model).put("token",profile.key))
        }
        val json = JSONObject().put("asr",value.recognition.name).put("service",value.service.name)
            .put("profiles",profiles).put("endpoint",value.endpoint).put("workspace",value.workspace)
            .put("polish",value.polish).put("waitAll",value.waitAll).put("audioKey",value.audioKey)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,key)
        cipher.updateAAD(aad)
        val data = cipher.doFinal(json.toString().toByteArray())
        check(cipher.iv.size == 12)
        return Base64.getEncoder().encodeToString(cipher.iv + data)
    }

    fun decode(encoded: String, key: SecretKey): DubbingOptions {
        val data = Base64.getDecoder().decode(encoded)
        require(data.size > 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,data,0,12))
        cipher.updateAAD(aad)
        val json = JSONObject(cipher.doFinal(data,12,data.size-12).decodeToString())
        val service = TextService.valueOf(json.getString("service"))
        val stored = json.getJSONObject("profiles")
        val profiles = TextService.values().filter { stored.has(it.name) }.associateWith {
            val profile = stored.getJSONObject(it.name)
            ServiceProfile(profile.getString("model"),profile.getString("token"))
        }
        val active = profiles.getValue(service)
        return DubbingOptions(Recognition.valueOf(json.getString("asr")),service,active.model,
            json.getString("endpoint"),json.getString("workspace"),json.getBoolean("polish"),
            json.getBoolean("waitAll"),json.getString("audioKey"),active.key,profiles)
    }
}

class DubbingPreferences(context: Context) {
    private val prefs = context.getSharedPreferences("dubbing-settings",Context.MODE_PRIVATE)
    private val alias = "app.interpreter.bili.dubbing.v1"
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias,null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build())
        return generator.generateKey()
    }
    fun read(): DubbingOptions {
        val encoded = prefs.getString("encrypted-v1",null) ?: return DubbingOptions()
        return OptionsCodec.decode(encoded,key())
    }
    fun save(options: DubbingOptions) {
        val editor = prefs.edit()
        if (options == DubbingOptions()) editor.clear()
        else editor.putString("encrypted-v1",OptionsCodec.encode(options,key()))
        check(editor.commit())
    }
}
