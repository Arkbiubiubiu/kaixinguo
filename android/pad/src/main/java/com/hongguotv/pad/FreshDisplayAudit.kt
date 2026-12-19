package com.hongguotv.pad

import java.security.MessageDigest

object FreshDisplayAudit {
    fun idsHash(ids: Collection<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        ids.forEach { id ->
            digest.update(id.toByteArray(Charsets.UTF_8))
            digest.update(0)
        }
        return digest.digest().take(6).joinToString("") { "%02x".format(it) }
    }

    fun log(
        tag: String,
        responseIds: Collection<String>,
        displayedIds: Collection<String>,
        ageSec: Double = 0.0,
    ) {
        val responseHash = idsHash(responseIds)
        val displayedHash = idsHash(displayedIds)
        val responseSet = responseIds.toSet()
        val stale = displayedIds.count { it !in responseSet }
        Log.d(
            "FreshAudit",
            "$tag response=${responseIds.size}:$responseHash displayed=${displayedIds.size}:$displayedHash " +
                "stale=$stale age=${ageSec}s",
        )
    }
}
