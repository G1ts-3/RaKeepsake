package id.rakeepsake.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RosterTransferTest {

    @Test
    fun parseJson_parsesMembersObjectAndCrstlnzArray() {
        val bundled = """
            {
              "members": [
                {
                  "nama_panggilan": "Ella",
                  "nama_lengkap": "Gabriela Abigail Mewengkang",
                  "media_showroom": "JKT48_Ella",
                  "media_idn": "jkt48_ella",
                  "media_tiktok": "jkt48.ella.a",
                  "media_twitter": "AM_EllaJKT48",
                  "media_instagram": "jkt48.ella.a"
                }
              ]
            }
        """.trimIndent()
        val parsedBundled = RosterTransfer.parseJson(bundled)
        assertEquals(1, parsedBundled.size)
        assertEquals("Ella", parsedBundled[0].name)
        assertEquals("JKT48_Ella", parsedBundled[0].showroomKey)
        assertEquals("jkt48_ella", parsedBundled[0].idnUser)
        assertEquals("jkt48.ella.a", parsedBundled[0].tiktokUser)
        assertEquals("AM_EllaJKT48", parsedBundled[0].twitterUser)
        assertEquals("jkt48.ella.a", parsedBundled[0].instagramUser)

        val apiArray = """
            [
              {
                "name": "Abigail Rachel",
                "nicknames": ["Aralie"],
                "is_graduate": false,
                "idn_username": "jkt48_aralie",
                "socials": [
                  {"title": "TikTok", "url": "https://www.tiktok.com/@jkt48.aralie/"},
                  {"title": "X", "url": "https://twitter.com/Aralie_JKT48"},
                  {"title": "Instagram", "url": "https://www.instagram.com/jkt48.aralie/"},
                  {"title": "SHOWROOM", "url": "https://www.showroom-live.com/JKT48_Aralie"}
                ]
              },
              {
                "name": "Graduated Member",
                "nicknames": ["Old"],
                "is_graduate": true,
                "idn_username": "old_idn",
                "socials": []
              }
            ]
        """.trimIndent()
        val parsedApi = RosterTransfer.parseJson(apiArray)
        assertEquals(1, parsedApi.size)
        assertEquals("Aralie", parsedApi[0].name)
        assertEquals("Abigail Rachel", parsedApi[0].fullName)
        assertEquals("jkt48_aralie", parsedApi[0].idnUser)
        assertEquals("JKT48_Aralie", parsedApi[0].showroomKey)
        assertEquals("jkt48.aralie", parsedApi[0].tiktokUser)
        assertEquals("Aralie_JKT48", parsedApi[0].twitterUser)
        assertEquals("jkt48.aralie", parsedApi[0].instagramUser)
        assertTrue(parsedApi.none { it.name == "Old" })

        val accounts = RosterTransfer.toAccounts(parsedApi)
        val twitterAcc = accounts.first { it.platform == Platform.TWITTER.name }
        assertEquals("Aralie_JKT48", twitterAcc.handle)
        assertTrue(!twitterAcc.recordLive)
        assertTrue(twitterAcc.watchPosts)

        val igAcc = accounts.first { it.platform == Platform.INSTAGRAM.name }
        assertEquals("jkt48.aralie", igAcc.handle)
        assertTrue(igAcc.recordLive)
        assertTrue(igAcc.watchPosts)

        val exported = RosterTransfer.exportToJson(listOf(twitterAcc, igAcc))
        assertTrue(exported.contains("media_twitter"))
        assertTrue(exported.contains("Aralie_JKT48"))
        assertTrue(exported.contains("media_instagram"))
        assertTrue(exported.contains("jkt48.aralie"))
    }

    @Test
    fun bundledMembersJson_includesValidJkt48TwitterHandles() {
        val candidates = listOf(
            File("src/main/assets/members.json"),
            File("app/src/main/assets/members.json"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Bundled members.json not found in test working dir: ${File(".").absolutePath}")

        val entries = RosterTransfer.parseJson(file.readText())
        assertTrue("Expected >= 50 JKT48 roster entries", entries.size >= 50)

        val twitterEntries = entries.filter { it.twitterUser.isNotBlank() }
        assertTrue("Expected >= 45 members with Twitter/X handles, got ${twitterEntries.size}", twitterEntries.size >= 45)
        for (m in twitterEntries) {
            assertFalse("Handle must not keep @: ${m.twitterUser}", m.twitterUser.startsWith("@"))
            assertTrue("Invalid X handle for ${m.name}: ${m.twitterUser}", m.twitterUser.matches(Regex("[A-Za-z0-9_]{1,30}")))
        }

        val freya = entries.first { it.name.equals("Freya", ignoreCase = true) }
        assertEquals("Freya_JKT48", freya.twitterUser)
        assertEquals("jkt48.freya", freya.instagramUser)
        val jkt48 = entries.first { it.name.equals("JKT48", ignoreCase = true) }
        assertEquals("officialJKT48", jkt48.twitterUser)
        assertEquals("jkt48", jkt48.instagramUser)

        val igEntries = entries.filter { it.instagramUser.isNotBlank() }
        assertEquals("All bundled entries should have Instagram handles", entries.size, igEntries.size)
        for (m in igEntries) {
            assertFalse("IG handle must not keep @: ${m.instagramUser}", m.instagramUser.startsWith("@"))
            assertTrue("Invalid IG handle for ${m.name}: ${m.instagramUser}", m.instagramUser.matches(Regex("[A-Za-z0-9_.]{1,35}")))
        }
    }
}
