package id.rakeepsake.data

import id.rakeepsake.net.Http

/**
 * Adapter Android untuk [SharedRosterTransfer]: menambahkan dukungan Android assets.
 */
object RosterTransfer {
    const val DEFAULT_PRESET_URL = SharedRosterTransfer.DEFAULT_PRESET_URL

    data class MemberEntry(
        val name: String,
        val fullName: String = "",
        val showroomKey: String = "",
        val idnUser: String = "",
        val tiktokUser: String = "",
        val twitterUser: String = "",
        val instagramUser: String = "",
    ) {
        internal fun toShared() = SharedRosterTransfer.MemberEntry(
            name = name,
            fullName = fullName,
            showroomKey = showroomKey,
            idnUser = idnUser,
            tiktokUser = tiktokUser,
            twitterUser = twitterUser,
            instagramUser = instagramUser,
        )

        companion object {
            internal fun fromShared(s: SharedRosterTransfer.MemberEntry) = MemberEntry(
                name = s.name,
                fullName = s.fullName,
                showroomKey = s.showroomKey,
                idnUser = s.idnUser,
                tiktokUser = s.tiktokUser,
                twitterUser = s.twitterUser,
                instagramUser = s.instagramUser,
            )
        }
    }

    fun loadFromAsset(context: android.content.Context): List<MemberEntry> = try {
        context.assets.open("members.json").bufferedReader().use { parseJson(it.readText()) }
    } catch (_: Exception) {
        emptyList()
    }

    fun fetchFromUrl(url: String, context: android.content.Context? = null): List<MemberEntry> {
        return try {
            val jsonStr = Http.getText(url.trim())
            val parsed = parseJson(jsonStr)
            if (parsed.isNotEmpty()) parsed
            else if (context != null) loadFromAsset(context)
            else emptyList()
        } catch (e: Exception) {
            if (context != null) {
                val fallback = loadFromAsset(context)
                if (fallback.isNotEmpty()) return fallback
            }
            throw e
        }
    }

    fun parseJson(jsonStr: String): List<MemberEntry> =
        SharedRosterTransfer.parseJson(jsonStr).map { MemberEntry.fromShared(it) }

    fun toAccounts(entries: List<MemberEntry>): List<Account> =
        SharedRosterTransfer.toSharedAccounts(entries.map { it.toShared() }).map { s ->
            Account(
                platform = s.platform,
                handle = s.handle,
                displayName = s.displayName,
                recordLive = s.recordLive,
                watchPosts = s.watchPosts,
            )
        }

    suspend fun importIntoDb(accountsDao: AccountDao, entries: List<MemberEntry>): Int {
        val existing = accountsDao.allOnce()
        val existingKeys = existing.map { "${it.platform.uppercase()}:${it.handle.lowercase()}" }.toSet()
        val toInsert = toAccounts(entries).filter {
            "${it.platform.uppercase()}:${it.handle.lowercase()}" !in existingKeys
        }
        toInsert.forEach { accountsDao.insert(it) }
        return toInsert.size
    }

    fun exportToJson(accounts: List<Account>): String =
        SharedRosterTransfer.exportToJson(
            accounts.map { a ->
                SharedAccount(
                    id = a.id,
                    platform = a.platform,
                    handle = a.handle,
                    displayName = a.displayName,
                    avatarUrl = a.avatarUrl,
                    recordLive = a.recordLive,
                    watchPosts = a.watchPosts,
                    notifyOnly = a.notifyOnly,
                    deleteAfterUpload = a.deleteAfterUpload,
                    lastPostId = a.lastPostId,
                    lastLiveAt = a.lastLiveAt,
                    createdAt = a.createdAt,
                    isFavorite = a.isFavorite,
                    memberColorHex = a.memberColorHex,
                )
            },
        )
}
