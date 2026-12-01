package id.rakeepsake.net

import id.rakeepsake.data.Account
import id.rakeepsake.data.Platform
import id.rakeepsake.util.Humanizer
import id.rakeepsake.util.MediaType
import id.rakeepsake.util.Storage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InstagramResolverTest {

    @Test
    fun urlAndShortcodeHelpers_parseAllInstagramFormats() {
        val share = "Lihat ini https://www.instagram.com/reel/C8AbCdEf123/?igsh=xyz bagus!"
        assertTrue(InstagramResolver.isInstagramUrl(share))
        val extracted = InstagramResolver.extractUrl(share)
        assertEquals("https://www.instagram.com/reel/C8AbCdEf123/?igsh=xyz", extracted)
        assertEquals("C8AbCdEf123", InstagramResolver.shortcodeFrom(extracted))

        val storyUrl = "https://www.instagram.com/stories/jkt48.ella.a/3412345678901234567/"
        assertEquals("jkt48.ella.a", InstagramResolver.extractAuthorHandle(storyUrl))
        assertEquals("3412345678901234567", InstagramResolver.storyIdFrom(storyUrl))

        assertEquals("jkt48", InstagramResolver.extractAuthorHandle("https://www.instagram.com/jkt48/"))
        assertNull(InstagramResolver.extractAuthorHandle("https://www.instagram.com/p/C8AbCdEf123/"))
        assertNull(InstagramResolver.extractAuthorHandle("https://www.instagram.com/reel/C8AbCdEf123/"))

        // Shortcode Base64 URL -> numeric media_id
        assertEquals("1", InstagramResolver.shortcodeToMediaId("B"))
        assertEquals("64", InstagramResolver.shortcodeToMediaId("BA"))
        assertNotNull(InstagramResolver.shortcodeToMediaId("C8AbCdEf123"))

        assertFalse(InstagramResolver.isInstagramUrl("https://x.com/officialJKT48/status/123"))
    }

    @Test
    fun parseSession_supportsRawSessionIdAndFullCookieHeader() {
        val rawSess = InstagramResolver.parseSession("77123456%3AsecretToken99%3A12")
        assertNotNull(rawSess)
        assertEquals("77123456%3AsecretToken99%3A12", rawSess!!.sessionId)
        assertEquals("77123456", rawSess.dsUserId)
        assertTrue(rawSess.cookieHeader().contains("sessionid=77123456%3AsecretToken99%3A12"))
        assertTrue(rawSess.cookieHeader().contains("ds_user_id=77123456"))

        val full = InstagramResolver.parseSession("csrftoken=abcXYZ; ds_user_id=9988; sessionid=9988:tok; mid=M1")
        assertNotNull(full)
        assertEquals("abcXYZ", full!!.csrfToken)
        assertEquals("9988", full.dsUserId)
        val headers = InstagramResolver.buildApiHeaders(full)
        assertEquals("abcXYZ", headers["X-CSRFToken"])
        assertEquals(InstagramResolver.IG_WEB_APP_ID, headers["X-IG-App-ID"])
        assertTrue(headers["Cookie"].orEmpty().contains("sessionid=9988:tok"))

        assertNull(InstagramResolver.parseSession("   "))
        assertNull(InstagramResolver.parseSession("csrftoken=only"))
    }

    @Test
    fun parseWebProfileInfoAndCrawler_handlesPrivateProfileAndLoginRequired() {
        val profileJson = """
            {
              "data": {
                "user": {
                  "id": "3082798080",
                  "username": "jkt48.ella.a",
                  "full_name": "Ella JKT48",
                  "is_private": true,
                  "profile_pic_url_hd": "https://scontent.cdninstagram.com/ella_hd.jpg",
                  "edge_owner_to_timeline_media": {
                    "edges": [
                      {
                        "node": {
                          "shortcode": "AbCdEf12345",
                          "taken_at_timestamp": 1796000000,
                          "display_url": "https://scontent.cdninstagram.com/post1.jpg",
                          "owner": { "username": "jkt48.ella.a" },
                          "edge_media_to_caption": { "edges": [ { "node": { "text": "Hai" } } ] }
                        }
                      }
                    ]
                  }
                }
              }
            }
        """.trimIndent()

        val outcome = InstagramResolver.parseWebProfileInfoJson(profileJson, "jkt48.ella.a")
        assertNotNull(outcome.check)
        assertEquals("3082798080", outcome.userId)
        assertTrue(outcome.isPrivate)
        assertEquals("Ella JKT48", outcome.check!!.displayName)
        assertEquals(1, outcome.timelinePosts.size)
        assertEquals("AbCdEf12345", outcome.timelinePosts[0].id)

        val mismatch = InstagramResolver.parseWebProfileInfoJson(profileJson, "other_user")
        assertNull(mismatch.check)

        val loginReq = InstagramResolver.parseWebProfileInfoJson("""{"message":"login_required","status":"fail"}""", "any")
        assertTrue(loginReq.loginRequired)

        val crawlerHtml = """
            <html><head>
            <meta property="og:type" content="profile" />
            <meta property="og:title" content="JKT48 (&#064;jkt48) &#x2022; Instagram photos and videos" />
            <meta property="og:url" content="https://www.instagram.com/jkt48/" />
            <meta property="og:image" content="https://scontent.cdninstagram.com/avatar.jpg?a=1&amp;b=2" />
            <script>{"id":"3082798080"}</script>
            </head></html>
        """.trimIndent()
        val crawlerCheck = InstagramResolver.parseCrawlerProfileHtml(crawlerHtml, "jkt48")
        assertNotNull(crawlerCheck)
        assertEquals("JKT48", crawlerCheck!!.displayName)
        assertEquals("https://scontent.cdninstagram.com/avatar.jpg?a=1&b=2", crawlerCheck.avatarUrl)
    }

    @Test
    fun parseFeedAndStoryJson_isolatesAuthorAndHandlesMixedCarousel() {
        val feedJson = """
            {
              "items": [
                {
                  "pk": "111",
                  "code": "MixCode1",
                  "taken_at": 1796001000,
                  "user": { "username": "jkt48" },
                  "caption": { "text": "Carousel Mix" },
                  "carousel_media": [
                    {
                      "image_versions2": {
                        "candidates": [
                          { "url": "https://cdninstagram.com/s_small.jpg", "width": 640, "height": 640 },
                          { "url": "https://cdninstagram.com/s_orig.jpg", "width": 1080, "height": 1350 }
                        ]
                      }
                    },
                    {
                      "video_versions": [
                        { "url": "https://cdninstagram.com/v_sd.mp4", "width": 480, "height": 600, "type": 102 },
                        { "url": "https://cdninstagram.com/v_hd.mp4", "width": 1080, "height": 1350, "type": 101 }
                      ]
                    }
                  ]
                },
                {
                  "pk": "222",
                  "code": "WrongAuthorCode",
                  "taken_at": 1796002000,
                  "user": { "username": "stranger" },
                  "image_versions2": { "candidates": [{ "url": "https://cdninstagram.com/leak.jpg", "width": 1080, "height": 1080 }] }
                }
              ]
            }
        """.trimIndent()

        val posts = InstagramResolver.parseFeedItemsJson(feedJson, "jkt48")
        assertEquals(1, posts.size)
        assertEquals("MixCode1", posts[0].id)
        assertFalse(posts[0].isPhoto)
        assertEquals(
            listOf("https://cdninstagram.com/s_orig.jpg", "https://cdninstagram.com/v_hd.mp4"),
            posts[0].mediaUrls,
        )

        val storyJson = """
            {
              "reels": {
                "3082798080": {
                  "items": [
                    {
                      "pk": "987654321",
                      "taken_at": 1796003000,
                      "user": { "username": "jkt48" },
                      "video_versions": [
                        { "url": "https://cdninstagram.com/story.mp4", "width": 1080, "height": 1920, "type": 101 }
                      ]
                    }
                  ]
                }
              }
            }
        """.trimIndent()
        val stories = InstagramResolver.parseStoryItemsJson(storyJson, "jkt48", "3082798080")
        assertEquals(1, stories.size)
        assertTrue(stories[0].isStory)
        assertEquals("story_987654321", stories[0].id)
        assertEquals(listOf("https://cdninstagram.com/story.mp4"), stories[0].mediaUrls)
    }

    @Test
    fun parseBroadcastAndDashMpd_selectsQualityAndExpandsTimeline() {
        val broadcastJson = """
            {
              "reels": {
                "3082798080": {
                  "broadcast": {
                    "id": 180000123456,
                    "broadcast_status": "active",
                    "viewer_count": 1420,
                    "broadcast_message": "Ngobrol malam",
                    "dash_abr_playback_url": "https://live.cdninstagram.com/dash-hd/live.mpd",
                    "broadcast_owner": { "username": "jkt48.ella.a", "profile_pic_url": "https://cdninstagram.com/av.jpg" }
                  }
                }
              }
            }
        """.trimIndent()
        val live = InstagramResolver.parseLiveFromReelsMedia(broadcastJson, "jkt48.ella.a", "3082798080")
        assertNotNull(live)
        assertTrue(live!!.live)
        assertEquals("https://live.cdninstagram.com/dash-hd/live.mpd", live.streamUrl)
        assertEquals("Ngobrol malam", live.title)
        assertEquals(1420L, live.viewers)

        val mpd = """
            <?xml version="1.0" encoding="utf-8"?>
            <MPD type="dynamic">
              <Period>
                <AdaptationSet contentType="video" mimeType="video/mp4">
                  <Representation id="v720" codecs="avc1.4d401f" width="720" height="1280" bandwidth="1500000">
                    <SegmentTemplate initialization="init-${'$'}RepresentationID${'$'}.mp4" media="chunk-${'$'}RepresentationID${'$'}-${'$'}Time${'$'}.m4s">
                      <SegmentTimeline>
                        <S t="1000" d="2000" r="1"/>
                      </SegmentTimeline>
                    </SegmentTemplate>
                  </Representation>
                  <Representation id="v1080" codecs="avc1.640028" width="1080" height="1920" bandwidth="3000000">
                    <SegmentTemplate initialization="init-${'$'}RepresentationID${'$'}.mp4" media="chunk-${'$'}RepresentationID${'$'}-${'$'}Time${'$'}.m4s">
                      <SegmentTimeline>
                        <S t="1000" d="2000" r="1"/>
                      </SegmentTimeline>
                    </SegmentTemplate>
                  </Representation>
                </AdaptationSet>
                <AdaptationSet contentType="audio" mimeType="audio/mp4">
                  <Representation id="a128" codecs="mp4a.40.2" bandwidth="128000">
                    <SegmentTemplate initialization="init-${'$'}RepresentationID${'$'}.mp4" media="chunk-${'$'}RepresentationID${'$'}-${'$'}Number%03d${'$'}.m4s" startNumber="1">
                      <SegmentTimeline>
                        <S t="1000" d="2000"/>
                      </SegmentTimeline>
                    </SegmentTemplate>
                  </Representation>
                </AdaptationSet>
              </Period>
            </MPD>
        """.trimIndent()

        val planAsli = InstagramResolver.parseDashManifest(mpd, "https://live.cdninstagram.com/stream/live.mpd", quality = "ASLI")
        assertTrue(planAsli.isDynamic)
        assertEquals("https://live.cdninstagram.com/stream/init-v1080.mp4", planAsli.video?.initializationUrl)
        assertEquals(
            listOf(
                "https://live.cdninstagram.com/stream/chunk-v1080-1000.m4s",
                "https://live.cdninstagram.com/stream/chunk-v1080-3000.m4s",
            ),
            planAsli.video?.segments?.map { it.url },
        )
        assertEquals("https://live.cdninstagram.com/stream/init-a128.mp4", planAsli.audio?.initializationUrl)
        assertEquals(
            listOf("https://live.cdninstagram.com/stream/chunk-a128-001.m4s"),
            planAsli.audio?.segments?.map { it.url },
        )

        val plan480 = InstagramResolver.parseDashManifest(mpd, "https://live.cdninstagram.com/stream/live.mpd", quality = "720")
        assertEquals("https://live.cdninstagram.com/stream/init-v720.mp4", plan480.video?.initializationUrl)
    }

    @Test
    fun storageAndHumanizer_formatInstagramFilesCorrectly() {
        val fileName = Storage.buildFileName("INSTAGRAM", "live", "@jkt48.ella.a", timestampMs = 1796083200_000L, ext = "mp4")
        assertTrue(fileName.startsWith("ig_live_jkt48.ella.a_"))
        assertTrue(fileName.endsWith(".mp4"))

        val info = Humanizer.humanizeRaw(
            name = fileName,
            relativeDir = "Movies/RaKeepsake/Rekaman/INSTAGRAM/jkt48.ella.a",
            dateModified = 1796083200L,
            mime = "video/mp4",
            kind = "LIVE",
            accountByHandle = mapOf("jkt48.ella.a" to Account(platform = Platform.INSTAGRAM.name, handle = "jkt48.ella.a", displayName = "Ella")),
        )
        assertEquals("Instagram", info.platformLabel)
        assertEquals("Ella", info.creatorLabel)
        assertEquals(MediaType.LIVE, info.mediaType)
    }

    @Test
    fun parseEmbedHtml_extractsProfilePostsAndCaptionedVideoWithoutLogin() {
        val rawSess = InstagramResolver.parseSession("77123456%3AsecretToken99%3A12")!!
        val headers = InstagramResolver.buildApiHeaders(rawSess)
        assertFalse(headers["User-Agent"].orEmpty().contains("dyrecord", ignoreCase = true))
        assertTrue(headers["X-CSRFToken"].orEmpty().isNotBlank())
        assertTrue(headers["Cookie"].orEmpty().contains("csrftoken=${headers["X-CSRFToken"]}"))

        val profileEmbed = """
            <html><script>
            {"contextJSON":"{\"context\":{\"username\":\"wotsvibes\",\"full_name\":\"Wots Vibes\",\"owner_id\":\"5551234\",\"profile_pic_url\":\"https:\\/\\/scontent.cdninstagram.com\\/av.jpg\",\"graphql_media\":[{\"shortcode_media\":{\"__typename\":\"GraphSidecar\",\"shortcode\":\"DgXzTKakiz5\",\"is_video\":false,\"taken_at_timestamp\":1796055006,\"edge_media_to_caption\":{\"edges\":[{\"node\":{\"text\":\"Galeri\"}}]},\"edge_sidecar_to_children\":{\"edges\":[{\"node\":{\"is_video\":false,\"display_url\":\"https:\\/\\/scontent.cdninstagram.com\\/s1.jpg\"}},{\"node\":{\"is_video\":false,\"display_url\":\"https:\\/\\/scontent.cdninstagram.com\\/s2.jpg\"}}]}}},{\"shortcode_media\":{\"__typename\":\"GraphVideo\",\"shortcode\":\"DgXVXe1yZvE\",\"is_video\":true,\"taken_at_timestamp\":1796039483,\"display_url\":\"https:\\/\\/scontent.cdninstagram.com\\/thumb.jpg\"}}]}}"}
            </script></html>
        """.trimIndent()
        val parsedProf = InstagramResolver.parseProfileEmbedHtml(profileEmbed, "wotsvibes")
        assertNotNull(parsedProf)
        assertEquals("5551234", parsedProf!!.userId)
        assertEquals("Wots Vibes", parsedProf.check?.displayName)
        assertEquals(2, parsedProf.posts.size)
        assertFalse(parsedProf.posts[0].needsVideoResolve)
        assertEquals(listOf("https://scontent.cdninstagram.com/s1.jpg", "https://scontent.cdninstagram.com/s2.jpg"), parsedProf.posts[0].ref.mediaUrls)
        assertTrue(parsedProf.posts[1].needsVideoResolve)
        assertFalse(parsedProf.posts[1].ref.isPhoto)

        val postEmbed = """
            <html><script>
            {"contextJSON":"{\"gql_data\":{\"shortcode_media\":{\"__typename\":\"GraphVideo\",\"shortcode\":\"DgXVXe1yZvE\",\"is_video\":true,\"owner\":{\"username\":\"wotsvibes\"},\"edge_media_to_caption\":{\"edges\":[{\"node\":{\"text\":\"Reels JKT48\"}}]},\"video_url\":\"https:\\/\\/instagram.fbdo9-1.fna.fbcdn.net\\/reel.mp4?a=1\u0026b=2\"}}}"}
            </script></html>
        """.trimIndent()
        val resolved = InstagramResolver.parsePostEmbedHtml(postEmbed, "DgXVXe1yZvE")
        assertNotNull(resolved)
        assertEquals("wotsvibes", resolved!!.author)
        assertEquals("mp4", resolved.extension)
        assertEquals(listOf("https://instagram.fbdo9-1.fna.fbcdn.net/reel.mp4?a=1&b=2"), resolved.mediaUrls)
    }
}
