package id.rakeepsake.shared

import id.rakeepsake.data.Platform
import id.rakeepsake.data.ScheduleWindow
import id.rakeepsake.data.SharedRosterTransfer
import id.rakeepsake.shared.net.AppReleaseParser
import id.rakeepsake.shared.net.CloudVerify
import id.rakeepsake.shared.net.HlsPlaylistParser
import id.rakeepsake.shared.net.HttpRawResponse
import id.rakeepsake.shared.net.ReleaseFetchOutcome
import id.rakeepsake.shared.net.ReleaseInfo
import id.rakeepsake.shared.net.SharedInstagramResolver
import id.rakeepsake.shared.net.SharedInstagramResolver.AuthRejectKind
import id.rakeepsake.shared.net.SharedTiktokResolver
import id.rakeepsake.shared.net.SharedTwitterResolver
import id.rakeepsake.shared.net.VerifyOutcome
import id.rakeepsake.shared.ui.RaNavScrollState
import id.rakeepsake.shared.ui.defaultRaNavTabs
import id.rakeepsake.util.HumanizerCore
import id.rakeepsake.util.MediaType
import id.rakeepsake.util.StorageNaming
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SharedCoreTest {
    @Test
    fun instagramDashManifestAndShortcodeWorkWithoutJvmLibs() {
        val mpd = """
            <?xml version="1.0" encoding="UTF-8"?>
            <MPD type="dynamic">
              <Period>
                <AdaptationSet mimeType="video/mp4" codecs="avc1.64001f">
                  <Representation id="v720" bandwidth="1500000" width="720" height="1280" codecs="avc1.64001f">
                    <SegmentTemplate initialization="init-${'$'}RepresentationID${'$'}.mp4?t=1&amp;x=2" media="seg-${'$'}RepresentationID${'$'}-${'$'}Time${'$'}.m4v?t=1&amp;x=2">
                      <SegmentTimeline>
                        <S t="100" d="2000" r="1"/>
                      </SegmentTimeline>
                    </SegmentTemplate>
                  </Representation>
                </AdaptationSet>
                <AdaptationSet mimeType="audio/mp4" codecs="mp4a.40.2">
                  <Representation id="a128" bandwidth="128000" codecs="mp4a.40.2">
                    <SegmentTemplate initialization="init-a.mp4" media="seg-a-${'$'}Time${'$'}.m4a">
                      <SegmentTimeline>
                        <S t="100" d="2000"/>
                      </SegmentTimeline>
                    </SegmentTemplate>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        val plan = SharedInstagramResolver.parseDashManifest(mpd, "https://scontent.cdninstagram.com/live/stream.mpd", "720")
        assertTrue(plan.isDynamic)
        assertNotNull(plan.video)
        assertEquals("https://scontent.cdninstagram.com/live/init-v720.mp4?t=1&x=2", plan.video?.initializationUrl)
        assertEquals(2, plan.video?.segments?.size)
        assertEquals("https://scontent.cdninstagram.com/live/seg-v720-2100.m4v?t=1&x=2", plan.video?.segments?.get(1)?.url)
        assertEquals(1, plan.audio?.segments?.size)

        assertEquals("1", SharedInstagramResolver.shortcodeToMediaId("B"))
        assertEquals("64", SharedInstagramResolver.shortcodeToMediaId("BA"))
        assertEquals("1318963006142925426", SharedInstagramResolver.shortcodeToMediaId("BJN5d2tB8py"))
    }

    @Test
    fun twitterRssXmlParserHandlesCdataAndEnclosures() {
        val rss = """
            <?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0">
              <channel>
                <title>Christy JKT48 (@A_ChristyJKT48)</title>
                <link>https://x.com/A_ChristyJKT48</link>
                <image><url>https://pbs.twimg.com/profile_images/1/pic_normal.jpg</url></image>
                <item>
                  <title><![CDATA[Halo semuanya!]]></title>
                  <link>https://x.com/A_ChristyJKT48/status/1899999999999999999</link>
                  <pubDate>Mon, 25 Nov 2026 10:15:30 +0000</pubDate>
                  <enclosure url="https://video.twimg.com/ext_tw_video/1/pu/vid/hd.mp4" type="video/mp4"/>
                  <description><![CDATA[<img src="https://pbs.twimg.com/media/abc.jpg"/>]]></description>
                </item>
              </channel>
            </rss>
        """.trimIndent()
        val user = SharedTwitterResolver.parseFxTwitterChannelUser(rss, "A_ChristyJKT48")
        assertNotNull(user)
        assertEquals("Christy JKT48", user.displayName)
        assertEquals("https://pbs.twimg.com/profile_images/1/pic_400x400.jpg", user.avatarUrl)

        val posts = SharedTwitterResolver.parseFxTwitterMediaRss(rss, "A_ChristyJKT48")
        assertEquals(1, posts.size)
        assertEquals("1899999999999999999", posts[0].id)
        assertFalse(posts[0].isPhoto)
        assertTrue(posts[0].mediaUrls.contains("https://video.twimg.com/ext_tw_video/1/pu/vid/hd.mp4"))
        assertTrue(posts[0].mediaUrls.contains("https://pbs.twimg.com/media/abc.jpg"))
    }

    @Test
    fun humanizerAndStorageNamingAndScheduleWorkCrossPlatform() {
        assertTrue(ScheduleWindow.contains(21 * 60, 2 * 60, 23 * 60))
        assertTrue(ScheduleWindow.contains(21 * 60, 2 * 60, 1 * 60))
        assertFalse(ScheduleWindow.contains(21 * 60, 2 * 60, 12 * 60))

        val file = StorageNaming.buildFileName(Platform.INSTAGRAM.name, "LIVE", "@jkt48.anindya_", 1764000000000L, "mp4")
        assertTrue(file.startsWith("ig_live_jkt48.anindya_"))
        val info = HumanizerCore.humanizeRaw(file, "Movies/RaKeepsake/Rekaman", 1764000L, "video/mp4", "LIVE", mapOf("jkt48.anindya_" to "Anindya"))
        assertEquals(MediaType.LIVE, info.mediaType)
        assertEquals("Instagram", info.platformLabel)
        assertTrue(info.title.contains("Anindya"))
    }

    @Test
    fun appReleaseParserPicksApkOrIpaPerPlatform() {
        val jsonText = """
            {
              "tag_name": "v0.3.0+10",
              "name": "RaKeepsake v0.3.0",
              "body": "Tambah IG & iOS",
              "html_url": "https://github.com/G1ts-3/RaKeepsake/releases/tag/v0.3.0",
              "assets": [
                {"name": "RaKeepsake-v0.3.0-release.apk", "browser_download_url": "https://example.com/app.apk", "size": 25000000},
                {"name": "RaKeepsake-v0.3.0-ios-unsigned.ipa", "browser_download_url": "https://example.com/app.ipa", "size": 30000000}
              ]
            }
        """.trimIndent()
        val obj = Json.parseToJsonElement(jsonText).jsonObject
        val apkRes = AppReleaseParser.parseGitHubReleaseObject(obj, ".apk") as ReleaseFetchOutcome.Found
        assertEquals("RaKeepsake-v0.3.0-release.apk", apkRes.info.apkFileName)

        val ipaRes = AppReleaseParser.parseGitHubReleaseObject(obj, ".ipa") as ReleaseFetchOutcome.Found
        assertEquals("RaKeepsake-v0.3.0-ios-unsigned.ipa", ipaRes.info.apkFileName)
        assertTrue(AppReleaseParser.isRemoteNewer(ipaRes.info, 9, "0.2.7"))
    }

    @Test
    fun hlsCloudVerifyRosterAndTiktokHelpersWork() {
        val m3u8 = "#EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720\nhd.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=854x480\nsd.m3u8"
        assertEquals("hd.m3u8", HlsPlaylistParser.pickVariant(m3u8, "720"))
        assertEquals(
            VerifyOutcome.VERIFIED,
            CloudVerify.classifyVerifyResponse(200, """{"id":"123","size":"500","trashed":false}""", 500L),
        )
        val members = SharedRosterTransfer.parseJson("""{"members":[{"nama_panggilan":"Christy","media_tiktok":"jkt48.christy","media_instagram":"jkt48.christy"}]}""")
        assertEquals(2, SharedRosterTransfer.toSharedAccounts(members).size)
        assertEquals("7400000000000000001", SharedTiktokResolver.videoIdFrom("https://www.tiktok.com/@a/video/7400000000000000001"))
    }

    @Test
    fun instagramSessionNormalizationAndAuthClassifierWorkAcrossEdgeCases() {
        val multiline = "csrftoken=realCsrf32\nsessionid=63367504599%3AtokXYZ%3A28; ds_user_id=63367504599"
        val parsedMulti = SharedInstagramResolver.parseSession(multiline)
        assertNotNull(parsedMulti)
        assertEquals("63367504599%3AtokXYZ%3A28", parsedMulti.sessionId)
        assertEquals("realCsrf32", parsedMulti.csrfToken)

        val tsvDevTools = "csrftoken\tcsrfDev99\t.instagram.com\t/?a=1\nsessionid\t77123456%3AtokDev%3A12\t.instagram.com\t/?b=2"
        val parsedTsv = SharedInstagramResolver.parseSession(tsvDevTools)
        assertNotNull(parsedTsv)
        assertEquals("77123456%3AtokDev%3A12", parsedTsv.sessionId)
        assertEquals("csrfDev99", parsedTsv.csrfToken)

        assertEquals(
            "77123456%3AtokDev%3A12",
            SharedInstagramResolver.normalizeSessionInput("  \"Cookie: sessionid=77123456%3AtokDev%3A12;\"  "),
        )
        assertEquals(null, SharedInstagramResolver.parseSession("V4DTou63X9qXcntHgM6awvtqAm0fcjNV"))

        val cooldown401 = HttpRawResponse(
            statusCode = 401,
            body = """{"message":"Harap tunggu beberapa menit sebelum mencoba lagi.","require_login":true,"status":"fail"}""",
            finalUrl = "https://www.instagram.com/api/v1/accounts/current_user/?edit=true",
            setCookies = listOf("sessionid=\"\"; Max-Age=0"),
        )
        assertEquals(AuthRejectKind.RATE_LIMIT, SharedInstagramResolver.classifyAuthResponse(cooldown401))

        val deleted302 = HttpRawResponse(
            statusCode = 302,
            body = "",
            finalUrl = "https://www.instagram.com/accounts/edit/",
            setCookies = listOf("sessionid=deleted; Max-Age=0"),
            location = "https://www.instagram.com/accounts/login/?next=%2Faccounts%2Fedit%2F",
        )
        assertEquals(AuthRejectKind.EXPIRED, SharedInstagramResolver.classifyAuthResponse(deleted302))

        val csrf403 = HttpRawResponse(
            statusCode = 403,
            body = """{"message":"CSRF token missing or incorrect","status":"fail"}""",
            finalUrl = "https://www.instagram.com/api/v1/feed/reels_tray/",
            setCookies = emptyList(),
        )
        assertEquals(AuthRejectKind.CSRF_ERROR, SharedInstagramResolver.classifyAuthResponse(csrf403))
    }

    @Test
    fun navScrollStateAndDefaultTabs_followCollapseExpandHysteresis() {
        val state = RaNavScrollState(collapseThresholdPx = 40f, expandThresholdPx = 20f)
        assertFalse(state.isCollapsed)

        // Gerakan kecil di bawah ambang atau overscroll tanpa konsumsi tidak menyusutkan bar
        state.onScrollDelta(consumedY = 0f, availableY = -60f)
        assertFalse(state.isCollapsed)
        state.onScrollDelta(consumedY = -20f, availableY = 0f)
        assertFalse(state.isCollapsed)

        // Melewati ambang gulir turun -> menyusut
        state.onScrollDelta(consumedY = -25f, availableY = 0f)
        assertTrue(state.isCollapsed)

        // Gulir naik kecil di bawah ambang tidak membuat berkedip
        state.onScrollDelta(consumedY = 8f, availableY = 0f)
        assertTrue(state.isCollapsed)

        // Gulir naik melewati ambang (atau tarik di paling atas) -> melebar lagi
        state.onScrollDelta(consumedY = 14f, availableY = 0f)
        assertFalse(state.isCollapsed)

        // Fling cepat ke atas membuka bar penuh kembali
        state.onScrollDelta(consumedY = -50f, availableY = 0f)
        assertTrue(state.isCollapsed)
        state.onFlingEnd(velocityY = 500f)
        assertFalse(state.isCollapsed)

        // Daftar pendek tanpa konsumsi (velocity sepenuhnya tersisa di available, consumed == 0) tidak boleh menyusut
        state.onFlingEnd(velocityY = -2000f, consumedVelocityY = 0f)
        assertFalse(state.isCollapsed)

        // Fling SideEffect / parent-consumed scroll saat header collapsible turun melewati threshold
        state.onScrollConsumedByParent(-45f)
        assertTrue(state.isCollapsed)
        state.onScrollConsumedByParent(25f)
        assertFalse(state.isCollapsed)

        // Fling cepat turun yang benar-benar dikonsumsi daftar menyusutkan navbar
        state.onFlingEnd(velocityY = -900f, consumedVelocityY = -900f)
        assertTrue(state.isCollapsed)

        // Tarik ke atas menyentuh puncak (kombinasi consumed + available) membuka navbar
        state.onScrollDelta(consumedY = 8f, availableY = 14f)
        assertFalse(state.isCollapsed)

        // Expand eksplisit
        state.onScrollDelta(consumedY = -50f, availableY = 0f)
        assertTrue(state.isCollapsed)
        state.expand()
        assertFalse(state.isCollapsed)

        val tabsLive = defaultRaNavTabs(hasActiveLive = true)
        assertEquals(5, tabsLive.size)
        assertTrue(tabsLive.first { it.label == "Live" }.showDot)
        assertFalse(tabsLive.first { it.label == "Setelan" }.showDot)
        tabsLive.forEach { tab ->
            assertEquals(24f, tab.activeIcon.viewportWidth)
            assertEquals(24f, tab.activeIcon.viewportHeight)
            assertEquals(24f, tab.inactiveIcon.viewportWidth)
            assertEquals(24f, tab.inactiveIcon.viewportHeight)
            assertEquals(tab.activeIcon.name, tab.inactiveIcon.name)
        }
    }
}
