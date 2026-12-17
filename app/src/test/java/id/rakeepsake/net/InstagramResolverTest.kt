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

    @Test
    fun parseGooglebotShortcodeHtml_extractsModernReelVideoAndFullCarousel() {
        val reelHtml = """
            <html><body>
            <script type="application/json" data-sjs>{"require":[["ScheduledServerJS","handle",null,[{"__bbox":{"complete":true,"result":{"data":{"xdt_api__v1__media__shortcode__web_info":{"items":[{"pk":"4040365498557988023","code":"DgSQwOgSvy3","taken_at":1795869299,"user":{"username":"jkt48"},"caption":{"text":"Ngantor!"},"video_versions":[{"width":480,"height":854,"type":102,"url":"https:\/\/instagram.fbdo9-1.fna.fbcdn.net\/sd.mp4"},{"width":720,"height":1280,"type":101,"url":"https:\/\/instagram.fbdo9-1.fna.fbcdn.net\/hd.mp4\u0026x=1"}]}]}}}}}]]]}</script>
            </body></html>
        """.trimIndent()
        val reelResolved = InstagramResolver.parseGooglebotShortcodeHtml(reelHtml, "DgSQwOgSvy3")
        assertNotNull(reelResolved)
        assertEquals("DgSQwOgSvy3", reelResolved!!.postId)
        assertEquals("jkt48", reelResolved.author)
        assertEquals("mp4", reelResolved.extension)
        assertEquals("Ngantor!", reelResolved.caption)
        assertEquals(listOf("https://instagram.fbdo9-1.fna.fbcdn.net/hd.mp4&x=1"), reelResolved.mediaUrls)

        val carouselHtml = """
            <html><script type="application/json" data-sjs>{"data":{"xdt_api__v1__media__shortcode__web_info":{"items":[{"pk":"4040336779777378657","code":"DgSKOUDk4lh","taken_at":1795865698,"user":{"username":"jkt48.nala"},"carousel_media":[{"image_versions2":{"candidates":[{"width":1080,"height":810,"url":"https://cdn.example/s1.jpg"}]}},{"image_versions2":{"candidates":[{"width":1080,"height":810,"url":"https://cdn.example/s2.jpg"}]}},{"image_versions2":{"candidates":[{"width":1080,"height":810,"url":"https://cdn.example/s3.jpg"}]}}]}]}}}</script></html>
        """.trimIndent()
        val carResolved = InstagramResolver.parseGooglebotShortcodeHtml(carouselHtml, "DgSKOUDk4lh")
        assertNotNull(carResolved)
        assertEquals("jkt48.nala", carResolved!!.author)
        assertEquals("jpg", carResolved.extension)
        assertEquals(
            listOf("https://cdn.example/s1.jpg", "https://cdn.example/s2.jpg", "https://cdn.example/s3.jpg"),
            carResolved.mediaUrls,
        )
    }

    @Test
    fun parseSession_handlesQuotesPrefixTabsAndCrawlerXigProfile() {
        val quoted = InstagramResolver.parseSession("\"63367504599%3AtokABC%3A28\"")
        assertNotNull(quoted)
        assertEquals("63367504599%3AtokABC%3A28", quoted!!.sessionId)
        assertEquals("63367504599", quoted.dsUserId)

        val prefixed = InstagramResolver.parseSession("Cookie: sessionid=\"9988:tok\"; csrftoken=\"csrf123\"")
        assertNotNull(prefixed)
        assertEquals("9988:tok", prefixed!!.sessionId)
        assertEquals("csrf123", prefixed.csrfToken)

        val tabbed = InstagramResolver.parseSession("sessionid\t63367504599%3AtokTab%3A1")
        assertNotNull(tabbed)
        assertEquals("63367504599%3AtokTab%3A1", tabbed!!.sessionId)

        val xigHtml = """
            <html><script type="application/json" data-sjs>{"data":{"xig_user_by_igid_v2":{"pk":"63367504599","username":"jkt48.nala","full_name":"Shabilqis Naila","profile_pic_url":"https://scontent.cdninstagram.com/nala.jpg"}}}</script></html>
        """.trimIndent()
        val check = InstagramResolver.parseCrawlerProfileHtml(xigHtml, "jkt48.nala")
        assertNotNull(check)
        assertEquals("jkt48.nala", check!!.handle)
        assertEquals("Shabilqis Naila", check.displayName)
        assertEquals("https://scontent.cdninstagram.com/nala.jpg", check.avatarUrl)

        val trayBody = """
            {"tray":[{"id":"63367504599","user":{"pk":"63367504599","username":"jkt48.nala"},"items":[{"pk":"555000111","taken_at":1796187117,"video_versions":[{"url":"https://cdninstagram.com/nala_story.mp4","width":1080,"height":1920,"type":101}]}]}]}
        """.trimIndent()
        val trayStories = InstagramResolver.parseStoryItemsJson(trayBody, "jkt48.nala", "63367504599")
        assertEquals(1, trayStories.size)
        assertTrue(trayStories[0].isStory)
        assertEquals(listOf("https://cdninstagram.com/nala_story.mp4"), trayStories[0].mediaUrls)
    }

    @Test
    fun verifySessionWithFetcher_classifiesValidExpiredRateLimitCsrfChallengeAndTimeoutCorrectly() = kotlinx.coroutines.runBlocking {
        // 1. Valid: /accounts/edit/ memberi csrftoken asli, reels_tray 200, current_user mengembalikan username
        var capturedTrayCsrf = ""
        val validRes = id.rakeepsake.shared.net.SharedInstagramResolver.verifySessionWithFetcher("63367504599%3AvalidTok%3A28") { url, _, headers ->
            when {
                url.contains("/accounts/edit/") -> id.rakeepsake.shared.net.HttpRawResponse(
                    statusCode = 200,
                    body = """{"viewer":{"username":"jkt48.nala"}}""",
                    finalUrl = url,
                    setCookies = listOf("csrftoken=realAuthCsrf777; Path=/", "mid=M999; Path=/"),
                )
                url.contains("reels_tray") -> {
                    capturedTrayCsrf = headers["X-CSRFToken"].orEmpty()
                    id.rakeepsake.shared.net.HttpRawResponse(200, """{"tray":[]}""", url, emptyList())
                }
                url.contains("current_user") -> id.rakeepsake.shared.net.HttpRawResponse(
                    200,
                    """{"user":{"username":"jkt48.nala"},"status":"ok"}""",
                    url,
                    emptyList(),
                )
                else -> error("Unexpected url $url")
            }
        }
        assertTrue(validRes.valid)
        assertEquals("jkt48.nala", validRes.username)
        assertEquals("realAuthCsrf777", capturedTrayCsrf)
        assertFalse(validRes.expired)

        // 2. Valid walau current_user kena 401 cooldown "Harap tunggu beberapa menit..." jika reels_tray 200
        val cooldownBypassRes = id.rakeepsake.shared.net.SharedInstagramResolver.verifySessionWithFetcher("63367504599%3AvalidTok2%3A28") { url, _, _ ->
            when {
                url.contains("/accounts/edit/") -> id.rakeepsake.shared.net.HttpRawResponse(
                    200,
                    """{"viewer":{"username":"jkt48.nala"}}""",
                    url,
                    listOf("csrftoken=realCsrf2"),
                )
                url.contains("reels_tray") -> id.rakeepsake.shared.net.HttpRawResponse(200, """{"tray":[]}""", url, emptyList())
                else -> id.rakeepsake.shared.net.HttpRawResponse(
                    401,
                    """{"message":"Harap tunggu beberapa menit sebelum mencoba lagi.","require_login":true,"status":"fail"}""",
                    url,
                    listOf("sessionid=\"\""),
                )
            }
        }
        assertTrue(cooldownBypassRes.valid)
        assertFalse(cooldownBypassRes.expired)

        // 3. 302 deleted -> benar-benar expired
        val expired302 = id.rakeepsake.shared.net.SharedInstagramResolver.verifySessionWithFetcher("111%3AoldTok%3A1") { url, _, _ ->
            id.rakeepsake.shared.net.HttpRawResponse(
                statusCode = 302,
                body = "",
                finalUrl = url,
                setCookies = listOf("sessionid=deleted"),
                location = "https://www.instagram.com/accounts/login/?next=%2Faccounts%2Fedit%2F",
            )
        }
        assertFalse(expired302.valid)
        assertTrue(expired302.expired)

        // 4. 401 require_login (tanpa pesan rate limit) -> expired
        val expired401 = id.rakeepsake.shared.net.SharedInstagramResolver.verifySessionWithFetcher("111%3AoldTok2%3A1") { url, _, _ ->
            when {
                url.contains("/accounts/edit/") -> id.rakeepsake.shared.net.HttpRawResponse(500, "", url, emptyList())
                else -> id.rakeepsake.shared.net.HttpRawResponse(
                    statusCode = 401,
                    body = """{"message":"login_required","require_login":true,"status":"fail"}""",
                    finalUrl = url,
                    setCookies = emptyList(),
                )
            }
        }
        assertFalse(expired401.valid)
        assertTrue(expired401.expired)

        // 5. 403 CSRF mismatch -> csrfError=true, expired=false
        val csrf403 = id.rakeepsake.shared.net.SharedInstagramResolver.verifySessionWithFetcher("222%3Atok%3A1") { url, _, _ ->
            when {
                url.contains("/accounts/edit/") -> id.rakeepsake.shared.net.HttpRawResponse(500, "", url, emptyList())
                else -> id.rakeepsake.shared.net.HttpRawResponse(403, """{"message":"CSRF token missing or incorrect"}""", url, emptyList())
            }
        }
        assertFalse(csrf403.valid)
        assertTrue(csrf403.csrfError)
        assertFalse(csrf403.expired)

        // 6. 429 rate limit -> rateLimited=true, expired=false
        val rate429 = id.rakeepsake.shared.net.SharedInstagramResolver.verifySessionWithFetcher("222%3Atok429%3A1") { url, _, _ ->
            id.rakeepsake.shared.net.HttpRawResponse(429, "Too many requests", url, emptyList())
        }
        assertFalse(rate429.valid)
        assertTrue(rate429.rateLimited)
        assertFalse(rate429.expired)

        // 7. Timeout / IOException -> networkError=true, expired=false
        val timeoutRes = id.rakeepsake.shared.net.SharedInstagramResolver.verifySessionWithFetcher("222%3AtokNet%3A1") { _, _, _ ->
            throw java.net.SocketTimeoutException("timeout")
        }
        assertFalse(timeoutRes.valid)
        assertTrue(timeoutRes.networkError)
        assertFalse(timeoutRes.expired)

        // 8. Input salah tempel (csrftoken 32 char tanpa ':' / '%3A') -> format error, bukan expired
        val wrongTok = id.rakeepsake.shared.net.SharedInstagramResolver.verifySessionWithFetcher("V4DTou63X9qXcntHgM6awvtqAm0fcjNV") { _, _, _ ->
            error("Should not hit network")
        }
        assertFalse(wrongTok.valid)
        assertFalse(wrongTok.expired)
        assertTrue(wrongTok.message.contains("csrftoken", ignoreCase = true))
    }

    @Test
    fun fetchStoriesForUserWithFetcher_continuesPastRateLimitToFallbackEndpoint() = kotlinx.coroutines.runBlocking {
        val sess = id.rakeepsake.shared.net.SharedInstagramResolver.parseSession("333%3AstoriesTok%3A1")!!
        val hitUrls = mutableListOf<String>()
        val items = id.rakeepsake.shared.net.SharedInstagramResolver.fetchStoriesForUserWithFetcher(
            cleanHandle = "jkt48.nala",
            reelId = "63367504599",
            hydratedSession = sess,
            referer = "https://www.instagram.com/stories/jkt48.nala/",
        ) { url, _, _ ->
            hitUrls.add(url)
            when {
                url.contains("/api/v1/feed/reels_media/") -> id.rakeepsake.shared.net.HttpRawResponse(
                    401,
                    """{"message":"Harap tunggu beberapa menit sebelum mencoba lagi.","require_login":true,"status":"fail"}""",
                    url,
                    emptyList(),
                )
                url.contains("/api/v1/feed/user/63367504599/story/") -> id.rakeepsake.shared.net.HttpRawResponse(
                    200,
                    """{"reel":{"id":63367504599,"items":[{"pk":"987654321","media_type":1,"taken_at":1796290000,"image_versions2":{"candidates":[{"url":"https://scontent.cdninstagram.com/story1.jpg","width":1080,"height":1920}]},"user":{"username":"jkt48.nala"}}]}}""",
                    url,
                    emptyList(),
                )
                else -> id.rakeepsake.shared.net.HttpRawResponse(404, "", url, emptyList())
            }
        }
        assertTrue(hitUrls.any { it.contains("/feed/reels_media/") })
        assertTrue(hitUrls.any { it.contains("/feed/user/63367504599/story/") })
        assertEquals(1, items.size)
        assertEquals("story_987654321", items[0].id)
        assertTrue(items[0].isStory)
    }

    @Test
    fun mobileApiHeadersAndInlineDashManifest_preventCsrfAndInlineXmlFailure() {
        val sess = InstagramResolver.parseSession("444%3AmobTok%3A1")!!
        val mobHeaders = id.rakeepsake.shared.net.SharedInstagramResolver.buildApiHeaders(
            session = sess,
            useMobileAppUa = true,
        )
        assertEquals(
            id.rakeepsake.shared.net.SharedInstagramResolver.IG_ANDROID_APP_ID,
            mobHeaders["X-IG-App-ID"],
        )
        assertFalse(mobHeaders.containsKey("Origin"))
        assertFalse(mobHeaders.containsKey("Sec-Fetch-Site"))
        assertTrue(mobHeaders["Cookie"].orEmpty().contains("sessionid=444%3AmobTok%3A1"))

        val inlineBroadcastJson = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }.parseToJsonElement(
            """
            {
              "id": "18000012345",
              "broadcast_status": "active",
              "broadcast_owner": { "username": "jkt48.nala" },
              "dash_manifest": "<?xml version=\"1.0\"?><MPD type=\"dynamic\"></MPD>"
            }
            """.trimIndent(),
        ) as kotlinx.serialization.json.JsonObject
        val status = InstagramResolver.parseBroadcastObject(inlineBroadcastJson, "jkt48.nala")
        assertNotNull(status)
        assertTrue(status!!.live)
        assertTrue(status.streamUrl.orEmpty().startsWith("<?xml"))
    }

    @Test
    fun parseProfileEmbedHtml_marksTruncatedGraphSidecarForFullCarouselResolve() {
        val innerContext = """{"context":{"username":"jkt48.nala","owner_id":"63367504599","full_name":"Nala","graphql_media":[{"shortcode_media":{"__typename":"GraphSidecar","shortcode":"C9CarouselX","taken_at_timestamp":1797450000,"display_url":"https://scontent.cdninstagram.com/cover.jpg","owner":{"username":"jkt48.nala"}}},{"shortcode_media":{"__typename":"GraphImage","shortcode":"C9SingleImg","taken_at_timestamp":1797440000,"display_url":"https://scontent.cdninstagram.com/single.jpg","owner":{"username":"jkt48.nala"}}}]}}"""
        val escaped = innerContext.replace("\"", "\\\"")
        val html = """<html><body><script>"contextJSON":"$escaped"</script></body></html>"""
        val out = InstagramResolver.parseProfileEmbedHtml(html, "jkt48.nala")
        assertNotNull(out)
        assertEquals(2, out!!.posts.size)
        assertEquals("C9CarouselX", out.posts[0].ref.id)
        assertTrue(out.posts[0].needsVideoResolve)
        assertEquals("C9SingleImg", out.posts[1].ref.id)
        assertFalse(out.posts[1].needsVideoResolve)
    }
}
