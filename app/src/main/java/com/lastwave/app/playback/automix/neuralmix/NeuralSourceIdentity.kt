package com.lastwave.app.playback.automix.neuralmix

import java.security.MessageDigest

/** Provider keys identify renditions; a title/artist-derived local key does not. */
object NeuralSourceIdentity {
    fun key(scheme: String?, providerKey: String?, uri: String?, mediaId: String,
        fileLength: Long? = null, fileModifiedMs: Long? = null): String {
        val remote = scheme == "http" || scheme == "https"
        val identity = if (remote && !providerKey.isNullOrBlank()) "provider|$providerKey"
            else "source|$scheme|${uri ?: mediaId}|$fileLength|$fileModifiedMs"
        // Do not persist or log direct URLs containing access tokens.
        val digest = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
        return buildString(17 + digest.size * 2) {
            append("neural-source-v2:")
            val hex = "0123456789abcdef"
            for (byte in digest) {
                val value = byte.toInt() and 0xff
                append(hex[value ushr 4]); append(hex[value and 15])
            }
        }
    }
}
