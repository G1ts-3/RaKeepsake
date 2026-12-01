package id.rakeepsake.net

import id.rakeepsake.data.Platform
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlatformApiTest {

    @Test
    fun parseTikTokUserDetailFromHtml_extractsNicknameAvatarAndIds() {
        val html = """
            <!doctype html><html><head></head><body>
            <script id="__UNIVERSAL_DATA_FOR_REHYDRATION__" type="application/json">
            {
              "__DEFAULT_SCOPE__": {
                "webapp.user-detail": {
                  "statusCode": 0,
                  "userInfo": {
                    "user": {
                      "id": "6824893042371331073",
                      "secUid": "MS4wLjABAAAA_test_secuid",
                      "uniqueId": "freyajkt48",
                      "nickname": "Freya JKT48",
                      "avatarLarger": "https://p16-common-sign.tiktokcdn.com/avt~1080.jpeg?x-expires=1895867200",
                      "avatarMedium": "https://p16-common-sign.tiktokcdn.com/avt~720.jpeg?x-expires=1895867200",
                      "avatarThumb": "https://p16-common-sign.tiktokcdn.com/avt~100.jpeg?x-expires=1895867200"
                    }
                  }
                }
              }
            }
            </script>
            </body></html>
        """.trimIndent()

        val parsed = PlatformApi.parseTikTokUserDetailFromHtml(html, "FreyaJKT48")
        assertEquals(0, parsed.statusCode)
        val prof = parsed.profile
        assertNotNull(prof)
        assertEquals("freyajkt48", prof!!.uniqueId)
        assertEquals("Freya JKT48", prof.nickname)
        assertEquals("6824893042371331073", prof.userId)
        assertEquals("MS4wLjABAAAA_test_secuid", prof.secUid)
        assertEquals("https://p16-common-sign.tiktokcdn.com/avt~1080.jpeg?x-expires=1895867200", prof.avatarUrl)

        // Handle berbeda harus diabaikan agar data profil tidak tertukar
        val mismatch = PlatformApi.parseTikTokUserDetailFromHtml(html, "other_user")
        assertEquals(0, mismatch.statusCode)
        assertNull(mismatch.profile)
    }

    @Test
    fun parseTikTokUserDetailFromHtml_handlesMissingUserAndInvalidHtml() {
        val missingHtml = """
            <script id="__UNIVERSAL_DATA_FOR_REHYDRATION__">
            {"__DEFAULT_SCOPE__":{"webapp.user-detail":{"statusCode":10221,"statusMsg":"user banned"}}}
            </script>
        """.trimIndent()

        val res = PlatformApi.parseTikTokUserDetailFromHtml(missingHtml, "tidak_ada")
        assertEquals(10221, res.statusCode)
        assertNull(res.profile)

        val empty = PlatformApi.parseTikTokUserDetailFromHtml("<html><body>no json</body></html>", "freyajkt48")
        assertNull(empty.statusCode)
        assertNull(empty.profile)
    }

    @Test
    fun isAvatarUrlExpiredOrBlank_detectsBlankExpiredAndFreshUrls() {
        val now = 1_795_800_000L
        assertTrue(PlatformApi.isAvatarUrlExpiredOrBlank(null, now))
        assertTrue(PlatformApi.isAvatarUrlExpiredOrBlank("   ", now))
        // Sudah kedaluwarsa atau sisa < 1 jam
        assertTrue(PlatformApi.isAvatarUrlExpiredOrBlank("https://p16.tiktokcdn.com/a.jpg?x-expires=1795801000&sig=abc", now))
        assertTrue(PlatformApi.isAvatarUrlExpiredOrBlank("https://p16.tiktokcdn.com/a.jpg?x-expires=1795790000&sig=abc", now))
        // Masih valid (> 1 jam)
        assertFalse(PlatformApi.isAvatarUrlExpiredOrBlank("https://p16.tiktokcdn.com/a.jpg?x-expires=1795867200&sig=abc", now))
        // URL tanpa parameter x-expires (mis. SHOWROOM/IDN)
        assertFalse(PlatformApi.isAvatarUrlExpiredOrBlank("https://cdn.idn.media/avatar.webp?v=123", now))
    }

    @Test
    fun parseTikTokOpenGraphFromHtml_extractsUnescapedAvatarAndStripsSuffix() {
        val html = """
            <html><head>
            <meta property="al:android:url" content="snssdk1180://user/profile/7677434484019381268?ug_medium=card&amp;refer=facebook"/>
            <meta property="og:url" content="https://www.tiktok.com/@num.1baddie"/>
            <meta property="og:image" content="https://p16-common-sign.tiktokcdn.com/tos-alisg-avt-0068/abc~720.jpeg?x-expires=1795953600&amp;x-signature=sig%3D"/>
            <meta property="og:title" content="CRACKINSHIT on TikTok"/>
            </head></html>
        """.trimIndent()

        val prof = PlatformApi.parseTikTokOpenGraphFromHtml(html, "Num.1Baddie")
        assertNotNull(prof)
        assertEquals("num.1baddie", prof!!.uniqueId)
        assertEquals("CRACKINSHIT", prof.nickname)
        assertEquals("7677434484019381268", prof.userId)
        assertEquals(
            "https://p16-common-sign.tiktokcdn.com/tos-alisg-avt-0068/abc~720.jpeg?x-expires=1795953600&x-signature=sig%3D",
            prof.avatarUrl,
        )

        val reversedAttrHtml = """
            <meta content="https://p16-common-sign.tiktokcdn.com/avt.jpeg?x=1&amp;y=2" property="og:image"/>
            <meta content="Bella di TikTok" property="og:title"/>
            <meta content="https://www.tiktok.com/@bella" property="og:url"/>
        """.trimIndent()
        val rev = PlatformApi.parseTikTokOpenGraphFromHtml(reversedAttrHtml, "bella")
        assertNotNull(rev)
        assertEquals("Bella", rev!!.nickname)
        assertEquals("https://p16-common-sign.tiktokcdn.com/avt.jpeg?x=1&y=2", rev.avatarUrl)
    }

    @Test
    fun parseTikTokOpenGraphFromHtml_rejectsGenericPlaceholdersAndMismatchedHandles() {
        val placeholderHtml = """
            <html><head>
            <meta property="al:android:url" content="snssdk1180://feed?ug_medium=card&amp;refer=facebook"/>
            <meta property="og:url" content="https://www.tiktok.com/@missing_user"/>
            <meta property="og:image" content="https://lf16-tiktok-common.ibytedtos.com/obj/tiktok-web-common-sg/poster-square.png"/>
            <meta property="og:title" content="Visit TikTok to discover profiles!"/>
            </head></html>
        """.trimIndent()
        assertNull(PlatformApi.parseTikTokOpenGraphFromHtml(placeholderHtml, "missing_user"))

        val wrongHandleHtml = """
            <meta property="og:url" content="https://www.tiktok.com/@someone_else"/>
            <meta property="og:image" content="https://p16-common-sign.tiktokcdn.com/avt.jpeg"/>
            <meta property="og:title" content="Someone on TikTok"/>
        """.trimIndent()
        assertNull(PlatformApi.parseTikTokOpenGraphFromHtml(wrongHandleHtml, "target_user"))
    }

    @Test
    fun extractAvatarUrl_prefersDecodableFormatOverHeicOrAvif() {
        val jsonObj = Json.parseToJsonElement(
            """
            {
              "avatarLarger": "https://p16-sign.tiktokcdn.com/avt~1080.heic?x=1",
              "avatarMedium": {
                "url_list": [
                  "https://p16-sign.tiktokcdn.com/avt~720.avif?x=1",
                  "https://p16-sign.tiktokcdn.com/avt~720.jpeg?x=1"
                ]
              },
              "avatar_thumb": "https://p16-sign.tiktokcdn.com/avt~100.webp?x=1"
            }
            """.trimIndent(),
        ).jsonObject

        assertEquals(
            "https://p16-sign.tiktokcdn.com/avt~720.jpeg?x=1",
            PlatformApi.extractAvatarUrl(jsonObj),
        )
    }

    @Test
    fun detectPlatformHint_identifiesTwitterAndTiktokWithoutStealingPlainHandles() {
        assertEquals(Platform.TWITTER, PlatformApi.detectPlatformHint("https://x.com/officialJKT48"))
        assertEquals(Platform.TWITTER, PlatformApi.detectPlatformHint("https://twitter.com/Delynn_JKT48/status/123"))
        assertEquals(Platform.TWITTER, PlatformApi.detectPlatformHint("https://t.co/xyz"))
        assertEquals(Platform.TIKTOK, PlatformApi.detectPlatformHint("https://www.tiktok.com/@freyajkt48"))
        assertNull(PlatformApi.detectPlatformHint("@officialJKT48"))
    }

    @Test
    fun parseTiktokLiveRoomJson_supportsAudioOnlyAoAndMissingStreamUrl() {
        // 1. Live audio-only yang hanya memiliki kunci "ao" dengan hls kosong dan flv ?only_audio=1
        val aoRoomJson = """
            {
              "statusCode": 0,
              "data": {
                "user": { "uniqueId": "jkt48.official", "nickname": "JKT48", "roomId": "7713600", "status": 2 },
                "liveRoom": {
                  "status": 2,
                  "title": "Ngobrol Santai",
                  "streamData": {
                    "pull_data": {
                      "stream_data": "{\"data\":{\"ao\":{\"main\":{\"flv\":\"https://pull-flv-l1-sg01.tiktokcdn.com/stage/stream-123.flv?only_audio=1\",\"hls\":\"\"}}}}"
                    }
                  }
                }
              }
            }
        """.trimIndent()
        val aoStatus = PlatformApi.parseTiktokLiveRoomJson(aoRoomJson, "jkt48.official")
        assertTrue(aoStatus.live)
        assertEquals("https://pull-flv-l1-sg01.tiktokcdn.com/stage/stream-123.flv?only_audio=1", aoStatus.streamUrl)
        assertEquals("Ngobrol Santai", aoStatus.title)

        // 2. Live audio room saat status==2 dan roomId ada namun web_pc tidak menyertakan streamData (mis. @mura_aozura)
        val missingStreamJson = """
            {
              "statusCode": 0,
              "data": {
                "user": { "uniqueId": "mura_aozura", "nickname": "mura_niori", "roomId": "7714341946415778612", "status": 2 },
                "liveRoom": { "status": 2, "title": "", "liveRoomMode": 0 }
              }
            }
        """.trimIndent()
        val noUrlStatus = PlatformApi.parseTiktokLiveRoomJson(missingStreamJson, "mura_aozura")
        assertTrue(noUrlStatus.live)
        assertNull(noUrlStatus.streamUrl)
        assertEquals("mura_niori Live", noUrlStatus.title)
    }

    @Test
    fun parseTikTokLiveHtmlFallback_extractsDirectAudioOnlyFlv() {
        val html = """
            <html><body><script>{"status":2,"url":"https:\/\/pull-flv-l1.tiktokcdn.com\/stage\/audio_room.flv?only_audio=1\u0026expire=123"}</script></body></html>
        """.trimIndent()
        val st = PlatformApi.parseTikTokLiveHtmlFallback(html, "mura_aozura")
        assertNotNull(st)
        assertTrue(st!!.live)
        assertEquals("https://pull-flv-l1.tiktokcdn.com/stage/audio_room.flv?only_audio=1&expire=123", st.streamUrl)
    }

    @Test
    fun parseTikTokLiveHtmlFallback_ignoresUnrelatedStatus2WithoutStreamOrLiveRoom() {
        val html = """
            <html><body><script id="__UNIVERSAL_DATA_FOR_REHYDRATION__">{"__DEFAULT_SCOPE__":{"webapp.app-context":{"status":2},"other":{"followStatus":2,"status":2}}}</script></body></html>
        """.trimIndent()
        val st = PlatformApi.parseTikTokLiveHtmlFallback(html, "freyajkt48")
        assertNull(st)
    }
}
