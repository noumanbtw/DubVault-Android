package com.nouman.musedesk.model

import java.io.File

/**
 * Persists the account list as JSON in app-private storage.
 * Encode/decode are pure functions (unit-tested); file IO is a thin wrapper.
 * Writes go to a temp file first and are renamed into place so a crash
 * mid-write cannot corrupt the list.
 */
class AccountStore(private val file: File) {

    fun load(): List<Account> {
        if (!file.exists()) return emptyList()
        val text = runCatching { file.readText() }.getOrNull() ?: return emptyList()
        return decode(text)
    }

    fun save(accounts: List<Account>) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(encode(accounts))
        if (!tmp.renameTo(file)) {
            // Rename can fail across filesystems; fall back to direct write.
            file.writeText(encode(accounts))
            tmp.delete()
        }
    }

    companion object {
        const val SCHEMA_VERSION = 1

        fun encode(accounts: List<Account>): String = JsonLite.stringify(
            linkedMapOf(
                "version" to SCHEMA_VERSION,
                "accounts" to accounts.map { it.toJson() },
            )
        )

        /** Tolerant decode: corrupt entries are skipped, never fatal. */
        fun decode(text: String): List<Account> {
            val root = runCatching { JsonLite.parse(text) }.getOrNull() as? Map<*, *>
                ?: return emptyList()
            val raw = root["accounts"] as? List<*> ?: return emptyList()
            return raw.mapNotNull { entry ->
                (entry as? Map<*, *>)?.let { Account.fromJson(it) }
            }
        }
    }
}
