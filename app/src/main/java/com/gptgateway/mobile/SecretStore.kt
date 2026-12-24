package com.gptgateway.mobile

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object SecretStore {
    private const val PREFS="gateway_secrets"
    private const val ALIAS="gpt_gateway_local_api_key"
    private const val VALUE="encrypted_api_key"
    fun getOrCreateApiKey(context:Context):String {
        val prefs=context.getSharedPreferences(PREFS,Context.MODE_PRIVATE)
        prefs.getString(VALUE,null)?.let { return decrypt(it) }
        val key=java.util.UUID.randomUUID().toString().replace("-","")+java.util.UUID.randomUUID().toString().replace("-","")
        prefs.edit().putString(VALUE,encrypt(key)).apply()
        return key
    }
    private fun secretKey():SecretKey {
        val ks=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS,null) as? SecretKey)?.let { return it }
        val gen=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true).build())
        return gen.generateKey()
    }
    fun putSecret(context:Context, name:String, value:String) {
        context.getSharedPreferences(PREFS,Context.MODE_PRIVATE).edit()
            .putString("secret_\u0024name", encrypt(value)).apply()
    }
    fun getSecret(context:Context, name:String):String? {
        val value=context.getSharedPreferences(PREFS,Context.MODE_PRIVATE).getString("secret_\u0024name",null) ?: return null
        return decrypt(value)
    }
    fun removeSecret(context:Context, name:String) {
        context.getSharedPreferences(PREFS,Context.MODE_PRIVATE).edit().remove("secret_\u0024name").apply()
    }
    private fun encrypt(s:String):String {
        val c=Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE,secretKey())
        return Base64.encodeToString(c.iv+c.doFinal(s.toByteArray()),Base64.NO_WRAP)
    }
    private fun decrypt(s:String):String {
        val b=Base64.decode(s,Base64.NO_WRAP); val c=Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE,secretKey(),GCMParameterSpec(128,b.copyOfRange(0,12)))
        return String(c.doFinal(b.copyOfRange(12,b.size)))
    }
}
