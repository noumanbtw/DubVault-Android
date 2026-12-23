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

    /**
     * Schema version of the stored file. A missing file is a fresh install
     * (current version, nothing to migrate); an unreadable/versionless file
     * counts as v1 so the one-time identity prompt can still fire.
     */
    fun loadSchemaVersion(): Int {
        if (!file.exists()) return SCHEMA_VERSION
        val text = runCatching { file.readText() }.getOrNull() ?: return 1
        return schemaVersionOf(text)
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
        // v2 (0.2.1): one-time prompt to reset Desktop-identity accounts to
        // Mobile — desktop layouts render blank at phone width, and a stored
        // DESKTOP from v<=0.2.0 cannot be told apart from an accidental tap
        // on the ⋮ menu's first item ("Desktop site"), so the owner is asked
        // once instead of being silently overridden or left broken.
        const val SCHEMA_VERSION = 2

        fun schemaVersionOf(text: String): Int {
            val root = runCatching { JsonLite.parse(text) }.getOrNull() as? Map<*, *>
                ?: return 1
            return (root["version"] as? Number)?.toInt() ?: 1
        }

        /** True when upgrading a pre-v2 store that holds Desktop accounts. */
        fun needsIdentityPrompt(schemaVersion: Int, accounts: List<Account>): Boolean =
            schemaVersion < SCHEMA_VERSION && accounts.any { it.uaMode == UaMode.DESKTOP }

        /** DESKTOP -> MOBILE for every account; other modes untouched. */
        fun resetDesktopToMobile(accounts: List<Account>): List<Account> =
            accounts.map {
                if (it.uaMode == UaMode.DESKTOP) it.copy(uaMode = UaMode.MOBILE) else it
            }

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
