package id.rakeepsake.shared

import id.rakeepsake.data.Platform
import id.rakeepsake.data.ScheduleWindow
import id.rakeepsake.data.SharedRosterTransfer
import id.rakeepsake.data.SharedSettings
import id.rakeepsake.shared.net.AppReleaseParser
import id.rakeepsake.shared.net.CloudVerify
import id.rakeepsake.shared.net.HlsPlaylistParser
import id.rakeepsake.shared.net.HttpRawResponse
import id.rakeepsake.shared.net.ReleaseFetchOutcome
import id.rakeepsake.shared.net.ReleaseInfo
import id.rakeepsake.shared.net.SharedInstagramResolver
import id.rakeepsake.shared.net.SharedInstagramResolver.AuthRejectKind
import id.rakeepsake.shared.net.SharedPlatformApi
import id.rakeepsake.shared.net.SharedTiktokResolver
import id.rakeepsake.shared.net.SharedTwitterResolver
import id.rakeepsake.shared.net.VerifyOutcome
import id.rakeepsake.shared.ui.AndroidTabVisualOrder
import id.rakeepsake.shared.ui.LAUNCH_SPLASH_TIMELINE_MS
import id.rakeepsake.shared.ui.RaNavScrollState
import id.rakeepsake.shared.ui.RaTabSwipeState
import id.rakeepsake.shared.ui.SharedTabVisualOrder
import id.rakeepsake.shared.ui.computeLaunchSplashPose
import id.rakeepsake.shared.ui.defaultRaNavTabs
import id.rakeepsake.shared.util.MediaUrlUtil
import id.rakeepsake.util.HumanizerCore
import id.rakeepsake.util.MediaType
import id.rakeepsake.util.StorageNaming
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
            assertTrue(tab.activeIcon != tab.inactiveIcon)
            assertTrue(tab.activeIcon.name.endsWith("Active"))
            assertTrue(tab.inactiveIcon.name.endsWith("Inactive"))
        }
    }

    @Test
    fun tabSwipeState_mapsVisualOrderAndResolvesDragAndFlingCleanly() {
        val androidSwipe = RaTabSwipeState(tabOrder = AndroidTabVisualOrder, initialTabId = 0)
        // Di Android: ID 0 (Postingan) berada di slot visual indeks 1 (antara Live=2 dan Pustaka=1)
        assertEquals(1, androidSwipe.slotForTabId(0))
        assertEquals(0, androidSwipe.slotForTabId(2))
        assertEquals(2, androidSwipe.tabIdForSlot(0))
        assertEquals(1, androidSwipe.tabIdForSlot(2))
        assertEquals(1f, androidSwipe.currentPageOffset)

        val sharedSwipe = RaTabSwipeState(tabOrder = SharedTabVisualOrder, initialTabId = 0)
        assertEquals(0, sharedSwipe.slotForTabId(0))
        assertEquals(null, sharedSwipe.adjacentPreviewSlot(anchorSlot = 0, offset = -0.05f))
        assertEquals(1, sharedSwipe.adjacentPreviewSlot(anchorSlot = 0, offset = 0.04f))
        assertEquals(1, sharedSwipe.adjacentPreviewSlot(anchorSlot = 2, offset = 1.92f))

        // Tarik jari ke kiri (totalDx < 0) menggeser offset naik ke tab berikutnya
        val dragForward = RaTabSwipeState.computeDragPageOffset(
            anchorSlot = 1,
            startOffset = 1f,
            totalDxPx = -400f,
            containerWidthPx = 1000f,
            maxSlotIndex = 4,
        )
        assertEquals(1.4f, dragForward)

        // Di tepi kiri slot 0, tarik ke kanan memberi efek karet ringan maksimal -0.10f
        val edgeResistance = RaTabSwipeState.computeDragPageOffset(
            anchorSlot = 0,
            startOffset = 0f,
            totalDxPx = 800f,
            containerWidthPx = 1000f,
            maxSlotIndex = 4,
        )
        assertEquals(-0.10f, edgeResistance)

        // Drag lambat melewati ambang 0.30f berpindah ke slot tetangga
        assertEquals(
            2,
            RaTabSwipeState.computeSnapTargetSlot(
                currentOffset = 1.35f,
                startSlot = 1,
                velocityXPxPerSec = 0f,
                flingVelocityThresholdPx = 900f,
                maxSlotIndex = 4,
            ),
        )
        // Drag kecil di bawah ambang kembali ke slot awal
        assertEquals(
            1,
            RaTabSwipeState.computeSnapTargetSlot(
                currentOffset = 1.18f,
                startSlot = 1,
                velocityXPxPerSec = -100f,
                flingVelocityThresholdPx = 900f,
                maxSlotIndex = 4,
            ),
        )
        // Sentakan cepat ke kiri meski jarak pendek langsung pindah ke slot berikutnya
        assertEquals(
            2,
            RaTabSwipeState.computeSnapTargetSlot(
                currentOffset = 1.08f,
                startSlot = 1,
                velocityXPxPerSec = -1400f,
                flingVelocityThresholdPx = 900f,
                maxSlotIndex = 4,
            ),
        )
        // Sentakan cepat ke kanan kembali ke slot sebelumnya
        assertEquals(
            0,
            RaTabSwipeState.computeSnapTargetSlot(
                currentOffset = 0.92f,
                startSlot = 1,
                velocityXPxPerSec = 1350f,
                flingVelocityThresholdPx = 900f,
                maxSlotIndex = 4,
            ),
        )
    }

    @Test
    fun mediaUrlUtil_canonicalizesAndDedupesCdnMirrorsWithoutDroppingSlides() {
        val raw1 = "https://www.tiktok.com/@jkt48.official/video/7699458342968003861/?is_from_webapp=1&sender_device=pc"
        val raw2 = "https://www.tiktok.com/@jkt48.official/video/7699458342968003861"
        assertEquals(MediaUrlUtil.canonicalizePostUrl(raw1), MediaUrlUtil.canonicalizePostUrl(raw2))
        assertEquals("tt:7699458342968003861", MediaUrlUtil.extractCanonicalPostKey(raw1))
        assertEquals(
            "ig:C8AbCdEf123",
            MediaUrlUtil.extractCanonicalPostKey("https://www.instagram.com/reel/C8AbCdEf123/?igsh=abc"),
        )
        assertEquals(
            "ig_story:341234567890",
            MediaUrlUtil.extractCanonicalPostKey("https://www.instagram.com/stories/jkt48.nala/341234567890/?r=1"),
        )
        assertEquals(
            "tw:2130519867489206421",
            MediaUrlUtil.extractCanonicalPostKey("https://twitter.com/user/status/2130519867489206421?s=20&t=xyz"),
        )

        val mirrorsAndSlides = listOf(
            "https://p16-sign-sg.tiktokcdn.com/obj/tos-alisg-i/photo_slide_0001~tplv.jpeg?x-expires=1&sig=a",
            "https://p77-sign-sg.tiktokcdn.com/obj/tos-alisg-i/photo_slide_0001~tplv.jpeg?x-expires=2&sig=b",
            "https://p16-sign-sg.tiktokcdn.com/obj/tos-alisg-i/photo_slide_0002~tplv.jpeg?x-expires=1&sig=c",
        )
        val deduped = MediaUrlUtil.dedupeMediaUrls(mirrorsAndSlides)
        assertEquals(2, deduped.size)
        assertTrue(deduped[0].contains("photo_slide_0001"))
        assertTrue(deduped[1].contains("photo_slide_0002"))
    }

    @Test
    fun tiktokResolver_mobileFeedDoesNotDuplicateCdnMirrorsAndExtractsShortlinks() {
        assertTrue(SharedTiktokResolver.isTiktokUrl("Lihat video! https://vt.tiktok.com/ZSY5n8kQ/"))
        assertTrue(SharedTiktokResolver.isTiktokUrl("lite.tiktok.com/t/abc"))
        assertEquals(
            "https://vt.tiktok.com/ZSY5n8kQ/",
            SharedTiktokResolver.extractUrl("Bagikan video!\u200B https://vt.tiktok.com/ZSY5n8kQ/!"),
        )
        assertEquals(
            "https://vt.tiktok.com/ZSY5n8kQ/",
            SharedTiktokResolver.extractUrl("vt.tiktok.com/ZSY5n8kQ/"),
        )

        val feedJson = """
            {
              "status_code": 0,
              "aweme_list": [{
                "desc": "Carousel test",
                "author": { "unique_id": "jkt48.official" },
                "image_post_info": {
                  "images": [
                    { "display_image": { "url_list": [
                      "https://p16-sign.tiktokcdn.com/obj/img_one_123456.jpg?a=1",
                      "https://p77-sign.tiktokcdn.com/obj/img_one_123456.jpg?a=2",
                      "https://p19-sign.tiktokcdn.com/obj/img_one_123456.jpg?a=3"
                    ] } },
                    { "display_image": { "url_list": [
                      "https://p16-sign.tiktokcdn.com/obj/img_two_789012.jpg?b=1",
                      "https://p77-sign.tiktokcdn.com/obj/img_two_789012.jpg?b=2"
                    ] } }
                  ]
                }
              }]
            }
        """.trimIndent()
        val resolved = SharedTiktokResolver.parseMobileFeed(feedJson, "7699458342968003861")
        assertEquals(2, resolved.mediaUrls.size)
        assertTrue(resolved.mediaUrls[0].contains("img_one_123456"))
        assertTrue(resolved.mediaUrls[1].contains("img_two_789012"))
    }

    @Test
    fun instagramDashNumberTemplateWithoutTimeline_generatesLiveEdgeWindowAndDetectsGqlRateLimit() {
        val mpdNumber = """
            <?xml version="1.0" encoding="UTF-8"?>
            <MPD type="dynamic" availabilityStartTime="1970-01-01T00:00:00Z">
              <Period>
                <AdaptationSet mimeType="video/mp4" codecs="avc1.64001f">
                  <Representation id="v" bandwidth="1200000" width="720" height="1280">
                    <SegmentTemplate timescale="1000" duration="2000" startNumber="1" initialization="init.mp4" media="seg-${'$'}Number${'$'}.m4v"/>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()
        val plan = SharedInstagramResolver.parseDashManifest(mpdNumber, "https://scontent.cdninstagram.com/live/s.mpd")
        assertTrue(plan.isDynamic)
        assertNotNull(plan.video)
        assertEquals(4, plan.video!!.segments.size)

        val gqlRl = HttpRawResponse(
            statusCode = 200,
            body = """{"errors":[{"message":"Rate limit exceeded","severity":"CRITICAL","code":1675004}]}""",
            finalUrl = "https://www.instagram.com/api/graphql",
            setCookies = emptyList(),
        )
        assertEquals(AuthRejectKind.RATE_LIMIT, SharedInstagramResolver.classifyAuthResponse(gqlRl))
    }

    @Test
    fun tiktokVideoIdFrom_ignoresUserIdInQueryParamsAndExtractsVideoOrStoryId() {
        assertEquals(
            null,
            SharedTiktokResolver.videoIdFrom("https://www.tiktok.com/@jkt48.official?user_id=6940509177513477122&_r=1"),
        )
        assertEquals(
            "7716926365173353735",
            SharedTiktokResolver.videoIdFrom("https://www.tiktok.com/@jkt48.official/video/7716926365173353735?user_id=6940509177513477122"),
        )
        assertEquals(
            "7716926365173353735",
            SharedTiktokResolver.videoIdFrom("https://www.tiktok.com/@jkt48.official/story/7716926365173353735"),
        )
        assertEquals(
            "7716926365173353735",
            SharedTiktokResolver.videoIdFrom("https://m.tiktok.com/share/item?share_item_id=7716926365173353735&user_id=6940509177513477122"),
        )
    }

    @Test
    fun twitterArchivePageParserExtractsPhotoVideoAndCursorAndFiltersReservedHandles() {
        val fxPageJson = """
            {
              "code": 200,
              "results": [
                {
                  "id": "2001",
                  "text": "Foto",
                  "created_timestamp": 1797400000,
                  "author": { "screen_name": "Delynn_JKT48" },
                  "media": { "all": [ { "type": "photo", "url": "https://pbs.twimg.com/media/pic_x.jpg" } ] }
                },
                {
                  "id": "2002",
                  "text": "GIF",
                  "created_timestamp": 1797390000,
                  "author": { "screen_name": "Delynn_JKT48" },
                  "media": {
                    "all": [
                      { "type": "gif", "formats": [ { "container": "mp4", "bitrate": 0, "url": "https://video.twimg.com/tweet_video/g.mp4" } ] }
                    ]
                  }
                }
              ],
              "cursor": { "top": "T1", "bottom": "B2" }
            }
        """.trimIndent()
        val parsed = SharedTwitterResolver.parseFxTwitterMediaPage(fxPageJson, "delynn_jkt48")
        assertNotNull(parsed)
        assertTrue(parsed.hasMore)
        assertEquals("B2", parsed.nextCursor)
        assertEquals(2, parsed.posts.size)
        assertTrue(parsed.posts[0].isPhoto)
        assertFalse(parsed.posts[1].isPhoto)
        assertEquals("Delynn_JKT48", SharedTwitterResolver.extractAuthorHandle("https://x.com/Delynn_JKT48/media"))
        assertNull(SharedTwitterResolver.extractAuthorHandle("https://x.com/following"))
    }

    @Test
    fun tiktokCreatorAndTikWmArchiveParsersExtractMediaAudioAndCursors() {
        val creatorJson = """
            {
              "statusCode": 0,
              "hasMorePrevious": true,
              "itemList": [
                {
                  "id": "7410000000000000001",
                  "desc": "Foto slide",
                  "createTime": 1797500000,
                  "author": { "uniqueId": "jkt48.official" },
                  "imagePost": {
                    "images": [
                      { "imageURL": { "urlList": ["https://p16-sign.tiktokcdn.com/s1.jpg"] } },
                      { "imageURL": { "urlList": ["https://p16-sign.tiktokcdn.com/s2.jpg"] } }
                    ]
                  },
                  "music": { "playUrl": "https://sf16-ies-music.tiktokcdn.com/a.mp3" }
                },
                {
                  "id": "7410000000000000002",
                  "desc": "Video baru",
                  "createTime": 1797400000,
                  "author": { "uniqueId": "jkt48.official" },
                  "video": { "playAddr": "https://v16.tiktokcdn.com/vid.mp4" },
                  "music": { "playUrl": "https://sf16-ies-music.tiktokcdn.com/b.mp3" }
                },
                {
                  "id": "7410000000000000003",
                  "desc": "Akun lain",
                  "createTime": 1797399999,
                  "author": { "uniqueId": "other_user" },
                  "video": { "playAddr": "https://v16.tiktokcdn.com/skip.mp4" }
                }
              ]
            }
        """.trimIndent()
        val creatorPage = SharedPlatformApi.parseTikTokCreatorItemListPage(creatorJson, "jkt48.official")
        assertNotNull(creatorPage)
        assertTrue(creatorPage.hasMore)
        assertEquals("1797399998000", creatorPage.nextCursor)
        assertEquals(2, creatorPage.posts.size)
        assertTrue(creatorPage.posts[0].isPhoto)
        assertEquals(2, creatorPage.posts[0].mediaUrls.size)
        assertEquals("https://sf16-ies-music.tiktokcdn.com/a.mp3", creatorPage.posts[0].audioUrl)
        assertFalse(creatorPage.posts[1].isPhoto)
        assertEquals(listOf("https://v16.tiktokcdn.com/vid.mp4"), creatorPage.posts[1].mediaUrls)

        val tikWmJson = """
            {
              "code": 0,
              "data": {
                "hasMore": true,
                "cursor": "1797300000000",
                "videos": [
                  {
                    "video_id": "7410000000000000010",
                    "title": "Rekap",
                    "create_time": 1797350000,
                    "author": { "unique_id": "jkt48.official" },
                    "play": "https://tikwm.example/v10.mp4",
                    "music": "https://tikwm.example/m10.mp3"
                  }
                ]
              }
            }
        """.trimIndent()
        val tikWmPage = SharedPlatformApi.parseTikWmUserPostsPage(tikWmJson, "jkt48.official")
        assertNotNull(tikWmPage)
        assertTrue(tikWmPage.hasMore)
        assertEquals("1797300000000", tikWmPage.nextCursor)
        assertEquals(1, tikWmPage.posts.size)
        assertEquals("https://tikwm.example/m10.mp3", tikWmPage.posts[0].audioUrl)
    }

    @Test
    fun detectBulkProfileTargetAcceptsProfileUrlsAndRejectsSinglePostsAndLive() {
        assertEquals(Platform.TWITTER to "officialJKT48", SharedPlatformApi.detectBulkProfileTarget("https://x.com/officialJKT48"))
        assertEquals(Platform.TIKTOK to "jkt48.official", SharedPlatformApi.detectBulkProfileTarget("https://www.tiktok.com/@jkt48.official?lang=id"))
        assertEquals(Platform.INSTAGRAM to "jkt48.nala", SharedPlatformApi.detectBulkProfileTarget("https://www.instagram.com/jkt48.nala/"))

        assertNull(SharedPlatformApi.detectBulkProfileTarget("https://x.com/officialJKT48/status/2001234567890123456"))
        assertNull(SharedPlatformApi.detectBulkProfileTarget("https://t.co/abcd"))
        assertNull(SharedPlatformApi.detectBulkProfileTarget("https://www.tiktok.com/@jkt48.official/video/7410000000000000001"))
        assertNull(SharedPlatformApi.detectBulkProfileTarget("https://www.tiktok.com/@jkt48.official/live"))
        assertNull(SharedPlatformApi.detectBulkProfileTarget("https://vt.tiktok.com/ZSYabc123/"))
        assertNull(SharedPlatformApi.detectBulkProfileTarget("https://www.instagram.com/p/C8AbCdEf123/"))
        assertNull(SharedPlatformApi.detectBulkProfileTarget("https://www.instagram.com/reel/C8AbCdEf123/"))
        assertNull(SharedPlatformApi.detectBulkProfileTarget("https://www.instagram.com/stories/jkt48.nala/"))
        assertNull(SharedPlatformApi.detectBulkProfileTarget("https://www.instagram.com/stories/jkt48.nala/341234567890/"))
        assertNull(SharedPlatformApi.detectBulkProfileTarget("https://www.instagram.com/explore/"))
    }

    @Test
    fun instagramFeedItemsPageExtractsGraphQlAndRestPaginationCursors() {
        val gqlFeed = """
            {
              "data": {
                "xdt_api__v1__feed__user_timeline_graphql_connection": {
                  "page_info": { "has_next_page": true, "end_cursor": "CUR_GQL_2" },
                  "edges": [
                    {
                      "node": {
                        "pk": "1001",
                        "code": "C8Post1",
                        "media_type": 1,
                        "taken_at": 1797500000,
                        "user": { "username": "jkt48.nala" },
                        "image_versions2": {
                          "candidates": [ { "url": "https://scontent.cdninstagram.com/p1.jpg", "width": 1080, "height": 1080 } ]
                        }
                      }
                    }
                  ]
                }
              }
            }
        """.trimIndent()
        val page1 = SharedInstagramResolver.parseFeedItemsPage(gqlFeed, "jkt48.nala")
        assertTrue(page1.hasMore)
        assertEquals("CUR_GQL_2", page1.nextCursor)
        assertEquals(listOf("C8Post1"), page1.posts.map { it.id })

        val restFeed = """
            {
              "more_available": true,
              "next_max_id": "MAX_999",
              "items": [
                {
                  "pk": "1002",
                  "code": "C8Reel2",
                  "media_type": 2,
                  "taken_at": 1797400000,
                  "user": { "username": "jkt48.nala" },
                  "video_versions": [ { "url": "https://scontent.cdninstagram.com/v2.mp4", "width": 1080, "height": 1920 } ]
                }
              ]
            }
        """.trimIndent()
        val page2 = SharedInstagramResolver.parseFeedItemsPage(restFeed, "jkt48.nala")
        assertTrue(page2.hasMore)
        assertEquals("MAX_999", page2.nextCursor)
        assertEquals(1, page2.posts.size)
        assertFalse(page2.posts[0].isPhoto)
    }

    @Test
    fun instagramGooglebotScriptAndHtmlFallbackHandleGtAndModernVersions() {
        val htmlWithGt = """
            <html><head><title>IG</title></head><body>
            <script type="application/json">{"require":[["ScheduledServerJS","handle",null,[{"pre":"a > b -> c","xdt_api__v1__media__shortcode__web_info":{"items":[{"pk":"9001","code":"DgSKOUDk4lh","media_type":2,"taken_at":1797400000,"caption":{"text":"Mantap > banget"},"user":{"username":"jkt48.official"},"video_versions":[{"url":"https://scontent.cdninstagram.com/v/reel_hd.mp4","width":1080,"height":1920}]}]}}]]]}</script>
            </body></html>
        """.trimIndent()
        val parsedXdt = SharedInstagramResolver.parseGooglebotShortcodeHtml(htmlWithGt, "DgSKOUDk4lh")
        assertNotNull(parsedXdt)
        assertEquals("jkt48.official", parsedXdt.author)
        assertEquals(listOf("https://scontent.cdninstagram.com/v/reel_hd.mp4"), parsedXdt.mediaUrls)
        assertEquals("mp4", parsedXdt.extension)

        val fallbackVersionsHtml = """
            <html><head>
            <meta property="og:image" content="https://static.cdninstagram.com/rsrc.php/v4/yx/r/login_icon.png" />
            </head><body><script>
            var d = {"username":"jkt48.nala","video_versions":[{"width":480,"height":854,"url":"https:\/\/scontent.cdninstagram.com\/v\/sd.mp4"},{"width":1080,"height":1920,"url":"https:\/\/scontent.cdninstagram.com\/v\/hd.mp4"}]};
            </script></body></html>
        """.trimIndent()
        val parsedVideo = SharedInstagramResolver.parsePostHtmlFallback(fallbackVersionsHtml, "DhIr8keymZO")
        assertNotNull(parsedVideo)
        assertEquals("jkt48.nala", parsedVideo.author)
        assertEquals("mp4", parsedVideo.extension)
        assertEquals(listOf("https://scontent.cdninstagram.com/v/hd.mp4"), parsedVideo.mediaUrls)

        val loginWallIconOnlyHtml = """
            <html><head>
            <meta property="og:image" content="https://static.cdninstagram.com/rsrc.php/v4/yx/r/login_icon.png" />
            </head><body>Login wall</body></html>
        """.trimIndent()
        assertNull(SharedInstagramResolver.parsePostHtmlFallback(loginWallIconOnlyHtml, "NoMedia123"))

        val photoCandidatesHtml = """
            <html><body><script>
            var d = {"username":"jkt48.gita","image_versions2":{"candidates":[{"width":320,"height":320,"url":"https:\/\/scontent.cdninstagram.com\/p\/low.jpg"},{"width":1080,"height":1350,"url":"https:\/\/scontent.cdninstagram.com\/p\/hi.jpg"}]}};
            </script></body></html>
        """.trimIndent()
        val parsedPhoto = SharedInstagramResolver.parsePostHtmlFallback(photoCandidatesHtml, "PhotoCode1")
        assertNotNull(parsedPhoto)
        assertEquals("jpg", parsedPhoto.extension)
        assertEquals(listOf("https://scontent.cdninstagram.com/p/hi.jpg"), parsedPhoto.mediaUrls)
    }

    @Test
    fun instagramShareAndLoginNextHelpersExtractPostTargets() {
        assertEquals(
            "https://www.instagram.com/p/DgSKOUDk4lh/",
            SharedInstagramResolver.extractRedirectTargetFromLoginUrl(
                "https://www.instagram.com/accounts/login/?next=%2Fp%2FDgSKOUDk4lh%2F%3Figsh%3Dxyz123",
            ),
        )
        assertEquals(
            "https://www.instagram.com/reel/DhIr8keymZO/",
            SharedInstagramResolver.extractRedirectTargetFromLoginUrl(
                "https://www.instagram.com/accounts/login/?next=https%253A%252F%252Fwww.instagram.com%252Freel%252FDhIr8keymZO%252F%253Figsh%253Dabc",
            ),
        )
        assertNull(
            SharedInstagramResolver.extractRedirectTargetFromLoginUrl(
                "https://www.instagram.com/accounts/login/?next=%2Fexplore%2F",
            ),
        )
        assertEquals(
            "https://www.instagram.com/reel/DhIr8keymZO/",
            SharedInstagramResolver.extractCanonicalPostUrlFromHtml(
                """<html><head><link href="/accounts/login/" rel="canonical"></head><body>{"canonical_url":"https:\/\/www.instagram.com\/reel\/DhIr8keymZO\/?igsh=123"}</body></html>""",
            ),
        )
    }

    @Test
    fun directVideoResolverExtractsJsVarsBalancedMediaAndNaming() {
        val hostSample = buildString {
            for (c in intArrayOf(119, 119, 119, 46, 112, 111, 114, 110, 104, 117, 98, 46, 99, 111, 109)) {
                append(c.toChar())
            }
        }
        val urlSample = "https://$hostSample/view_video.php?viewkey=ph65abc999"
        assertTrue(id.rakeepsake.shared.net.SharedDirectVideoResolver.isSupportedUrl(urlSample))
        assertEquals(
            "ph65abc999",
            id.rakeepsake.shared.net.SharedDirectVideoResolver.extractVideoKey(urlSample),
        )
        assertEquals(
            "ext:ph65abc999",
            MediaUrlUtil.extractCanonicalPostKey(urlSample, "EXTERNAL"),
        )

        val obfuscatedHtml = """
            <html><head>
            <meta property="og:title" content="Sample Clip - Site.com" />
            </head><body>
            <a href="/model/creator-one">Creator One</a>
            <script>
            var p1 = "https:\/\/cdn.example.invalid\/";
            var p2 = "v\/clip_720.mp4?t=1";
            var media_0 = p1 /* noop */ + p2;
            var flashvars_101 = {
                "video_title": "Sample Clip Title",
                "mediaDefinitions": [
                    {"defaultQuality":false,"format":"hls","videoUrl":"https:\/\/cdn.example.invalid\/hls\/master.m3u8","quality":[1080,720,480]},
                    {"defaultQuality":true,"format":"mp4","videoUrl":media_0,"quality":"720"},
                    {"defaultQuality":false,"format":"mp4","videoUrl":"/video/get_media?s=abc","quality":[],"remote":true}
                ]
            };
            </script>
            </body></html>
        """.trimIndent()
        val parsed = id.rakeepsake.shared.net.SharedDirectVideoResolver.parsePageCandidates(
            obfuscatedHtml,
            "https://example.invalid/view_video.php?viewkey=vid123",
        )
        assertEquals("Sample Clip Title", parsed.title)
        assertEquals("creator-one", parsed.author)
        assertEquals(3, parsed.candidates.size)

        val bestDefault = id.rakeepsake.shared.net.SharedDirectVideoResolver.pickBestCandidate(parsed.candidates, "ASLI")
        assertNotNull(bestDefault)
        assertEquals("https://cdn.example.invalid/v/clip_720.mp4?t=1", bestDefault.url)

        val hlsOnlyBest = id.rakeepsake.shared.net.SharedDirectVideoResolver.pickBestCandidate(
            parsed.candidates.filter { it.format == "hls" },
            "ASLI",
        )
        assertNotNull(hlsOnlyBest)
        assertEquals("https://cdn.example.invalid/hls/master.m3u8", hlsOnlyBest.url)

        val best720 = id.rakeepsake.shared.net.SharedDirectVideoResolver.pickBestCandidate(parsed.candidates, "720")
        assertNotNull(best720)
        assertEquals("https://cdn.example.invalid/v/clip_720.mp4?t=1", best720.url)

        val fname = StorageNaming.buildFileName("EXTERNAL", "POST", "creator_one", 1734700000000L, "mp4")
        assertTrue(fname.startsWith("ext_post_creator_one_"))
        val info = HumanizerCore.humanizeRaw(fname, "Movies/RaKeepsake/Postingan/creator_one", 1734700000L, "video/mp4", "POSTINGAN", emptyMap())
        assertEquals("Video", info.platformLabel)

        assertTrue(
            id.rakeepsake.shared.net.SharedDirectVideoResolver.isDnsOrCertBlockedError(
                "Unable to resolve host \"example.invalid\": No address associated with hostname",
            ),
        )
        assertTrue(
            id.rakeepsake.shared.net.SharedDirectVideoResolver.isDnsOrCertBlockedError(
                "java.security.cert.CertPathValidatorException: Trust anchor for certification path not found.",
            ),
        )
        assertFalse(
            id.rakeepsake.shared.net.SharedDirectVideoResolver.isDnsOrCertBlockedError("HTTP 404"),
        )
    }

    @Test
    fun formatChangelogStripsInstallBoilerplateAndFormatsBullets() {
        val rawWithBoilerplate = """
            ## RaKeepsake (Android + iPhone / iOS)

            ### Ditambahkan
            - Auto-retry otomatis setiap **30 detik**
            - Layanan unduhan latar depan (`DATA_SYNC`)

            ### Diubah & Diperbaiki
            * Menstabilkan unduhan saat berpindah jaringan

            ### Cara Pasang di Android
            - Unduh berkas *.apk, lalu pasang langsung di perangkat Android.
            > **Catatan Google Drive:** OAuth Android hanya berfungsi bila SHA-1 terdaftar.

            ### Cara Pasang di iPhone / iPad (Tanpa Akun Developer Berbayar)
            1. Jika berkas `*-ios-unsigned.ipa` tersedia di Assets, unduh berkas tersebut.

            **Full Changelog**: https://github.com/G1ts-3/RaKeepsake/compare/v0.3.11...v0.3.12
        """.trimIndent()

        val formatted = AppReleaseParser.formatChangelog(rawWithBoilerplate, "0.3.12")
        assertTrue(formatted.contains("Ditambahkan:"))
        assertTrue(formatted.contains("• Auto-retry otomatis setiap 30 detik"))
        assertTrue(formatted.contains("• Layanan unduhan latar depan (DATA_SYNC)"))
        assertTrue(formatted.contains("Diubah & Diperbaiki:"))
        assertTrue(formatted.contains("• Menstabilkan unduhan saat berpindah jaringan"))
        assertFalse(formatted.contains("Cara Pasang"))
        assertFalse(formatted.contains("Sideloadly"))
        assertFalse(formatted.contains("Full Changelog"))
        assertFalse(formatted.contains("Catatan Google Drive"))

        val installOnlyBody = """
            ## RaKeepsake (Android + iPhone / iOS)
            ### Cara Pasang di Android
            - Unduh APK.
            **Full Changelog**: https://github.com/G1ts-3/RaKeepsake/compare/v0.3.10...v0.3.11
        """.trimIndent()
        assertEquals("Pembaruan versi 0.3.11 tersedia.", AppReleaseParser.formatChangelog(installOnlyBody, "0.3.11"))
    }

    @Test
    fun storageNamingAppendsSanitizedCaptionAndHumanizerHandlesTrailingCaption() {
        val ts = 1764000000000L

        val withCaption = StorageNaming.buildFileName(
            platform = Platform.TIKTOK.name,
            type = "POST",
            handle = "@jkt48.aralie",
            timestampMs = ts,
            ext = "mp4",
            caption = "Latihan hari ini seru banget!\nhttps://vt.tiktok.com/abc #JKT48_26",
        )
        assertTrue(withCaption.endsWith("_Latihan hari ini seru banget! JKT48 26.mp4"), "got=$withCaption")

        val audioVideoWithWordAudio = HumanizerCore.humanizeRaw(
            name = withCaption.replace("_Latihan", "_Cek audio baru 26"),
            relativeDir = "Movies/RaKeepsake/Postingan",
            dateModified = ts / 1000L,
            mime = "video/mp4",
            kind = "POSTINGAN",
            displayNameByHandle = mapOf("jkt48.aralie" to "Aralie"),
        )
        assertEquals(MediaType.POST, audioVideoWithWordAudio.mediaType)
        assertTrue(audioVideoWithWordAudio.title.startsWith("Postingan Aralie"))
        assertEquals(null, audioVideoWithWordAudio.versionTag)

        val slideWithCaption = StorageNaming.buildFileName(
            platform = Platform.INSTAGRAM.name,
            type = "POST",
            handle = "jkt48.aralie",
            timestampMs = ts,
            ext = "jpg",
            index = 2,
            caption = "Kenangan sore 26",
        )
        assertTrue(slideWithCaption.endsWith("_02_Kenangan sore 26.jpg"), "got=$slideWithCaption")
        val slideInfo = HumanizerCore.humanizeRaw(
            name = slideWithCaption,
            relativeDir = "Pictures/RaKeepsake/Postingan",
            dateModified = ts / 1000L,
            mime = "image/jpeg",
            kind = "POSTINGAN",
            displayNameByHandle = mapOf("jkt48.aralie" to "Aralie"),
        )
        assertEquals("Foto #2", slideInfo.versionTag)

        val audioTrackWithCaption = StorageNaming.buildFileName(
            platform = Platform.TIKTOK.name,
            type = "POST",
            handle = "jkt48.aralie",
            timestampMs = ts,
            ext = "m4a",
            suffix = "audio",
            caption = "Musik latar malam",
        )
        assertTrue(audioTrackWithCaption.endsWith("_audio_Musik latar malam.m4a"), "got=$audioTrackWithCaption")
        val audioInfo = HumanizerCore.humanizeRaw(
            name = audioTrackWithCaption,
            relativeDir = "Music/RaKeepsake/Postingan",
            dateModified = ts / 1000L,
            mime = "audio/mp4",
            kind = "POSTINGAN",
            displayNameByHandle = emptyMap(),
        )
        assertTrue(audioInfo.title.startsWith("Audio Postingan"))

        val placeholderName = StorageNaming.buildFileName(
            platform = Platform.TWITTER.name,
            type = "POST",
            handle = "creator",
            timestampMs = ts,
            ext = "mp4",
            caption = "Postingan @creator",
        )
        assertFalse(placeholderName.contains("Postingan"))

        val urlOnlyName = StorageNaming.buildFileName(
            platform = Platform.INSTAGRAM.name,
            type = "STORY",
            handle = "creator",
            timestampMs = ts,
            ext = "mp4",
            caption = "https://www.instagram.com/stories/creator/123456/",
        )
        assertFalse(urlOnlyName.contains("https"))

        val longCaption = "Ini adalah kalimat caption yang sangat panjang sekali untuk memastikan pemotongan batas nama berkas berjalan aman ${"panjang ".repeat(15)} 😊😊😊"
        val longName = StorageNaming.buildFileName(
            platform = Platform.TIKTOK.name,
            type = "POST",
            handle = "creator",
            timestampMs = ts,
            ext = "mp4",
            caption = longCaption,
        )
        assertTrue(longName.length <= 120)
        assertTrue(longName.endsWith(".mp4"))
    }

    @Test
    fun launchSplashPose_interpolatesTapeLiftFanOutTitleAndRelockCleanly() {
        val start = computeLaunchSplashPose(0f)
        assertEquals(1f, start.playScale)
        assertEquals(0f, start.starScale)
        assertEquals(0f, start.titleAlpha)
        assertTrue(start.recLit)
        assertTrue(start.leftXFactor > -0.25f && start.rightXFactor < 0.25f)

        val fanned = computeLaunchSplashPose(400f)
        assertTrue(fanned.leftXFactor < -0.9f)
        assertTrue(fanned.rightXFactor > 0.9f)
        assertTrue(fanned.tapeOffsetYDp < start.tapeOffsetYDp - 10f)
        assertTrue(fanned.starScale > 0.9f)
        assertEquals(0f, fanned.playScale)
        assertTrue(fanned.recLit)

        val lockup = computeLaunchSplashPose(LAUNCH_SPLASH_TIMELINE_MS)
        assertEquals(1f, lockup.titleAlpha)
        assertEquals(1f, lockup.titleScale)
        assertTrue(lockup.playScale > 0.9f)
        assertEquals(0f, lockup.starScale)
        assertTrue(lockup.stackOffsetYDp < -20f)
        assertTrue(lockup.leftXFactor > -0.25f && lockup.rightXFactor < 0.25f)
        assertTrue(lockup.recLit)
    }

    @Test
    fun storageNamingAndHumanizerSupportMkvContainer() {
        assertEquals("video/x-matroska", StorageNaming.mimeFor("mkv"))
        val ts = 1764000000000L
        val fileName = StorageNaming.buildFileName(
            platform = "YOUTUBE",
            type = "POST",
            handle = "creatorhandle",
            timestampMs = ts,
            ext = "mkv",
            caption = "Sample Concert Clip",
        )
        assertTrue(fileName.endsWith(".mkv"), "got=$fileName")
        val human = HumanizerCore.humanizeRaw(
            name = fileName,
            relativeDir = "Movies/RaKeepsake/Postingan",
            dateModified = ts / 1000L,
            mime = "video/x-matroska",
            kind = "POSTINGAN",
            displayNameByHandle = emptyMap(),
        )
        assertEquals("YouTube", human.platformLabel)
    }

    @Test
    fun settingsDefaultMemberPresetsOffAndGithubUrlsStrippedFromChangelog() {
        assertFalse(SharedSettings().showMemberPresets)
        val rawBody = """
            ### Ditambahkan
            - Fitur unduhan baru
            Lihat kode di https://github.com/Someone/Repo jika perlu
        """.trimIndent()
        val formatted = AppReleaseParser.formatChangelog(rawBody, "1.0.0")
        assertTrue(formatted.contains("Fitur unduhan baru"))
        assertFalse(formatted.contains("github.com", ignoreCase = true))
    }
}
