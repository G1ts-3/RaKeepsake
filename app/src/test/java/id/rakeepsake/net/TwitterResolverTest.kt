package id.rakeepsake.net

import id.rakeepsake.util.Storage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TwitterResolverTest {

    @Test
    fun urlDetectionAndExtraction_handlesXTwitterMirrorsAndNoisyShareText() {
        val shareText = "Keren banget! https://x.com/officialJKT48/status/2126732924787765502?s=20 yuk cek"
        assertTrue(TwitterResolver.isTwitterUrl(shareText))
        val extracted = TwitterResolver.extractUrl(shareText)
        assertEquals("https://x.com/officialJKT48/status/2126732924787765502?s=20", extracted)
        assertEquals("2126732924787765502", TwitterResolver.tweetIdFrom(extracted))
        assertEquals("officialJKT48", TwitterResolver.extractAuthorHandle(extracted))

        assertTrue(TwitterResolver.isTwitterUrl("https://twitter.com/Delynn_JKT48/status/2111092748363452600"))
        assertTrue(TwitterResolver.isTwitterUrl("https://fxtwitter.com/Delynn_JKT48/status/2111092748363452600"))
        assertTrue(TwitterResolver.isTwitterUrl("https://t.co/abc123XYZ"))
        assertNull(TwitterResolver.extractAuthorHandle("https://x.com/i/status/2111092748363452600"))
        assertEquals("officialJKT48", TwitterResolver.extractAuthorHandle("https://x.com/officialJKT48"))
        assertFalse(TwitterResolver.isTwitterUrl("https://www.tiktok.com/@freyajkt48/video/1234567890"))
    }

    @Test
    fun parseFxTwitterUser_validatesHandleAndUpgradesNormalAvatar() {
        val body = """
            {
              "code": 200,
              "user": {
                "screen_name": "officialJKT48",
                "name": "JKT48",
                "avatar_url": "https://pbs.twimg.com/profile_images/2006409916005888001/g2dVU5_E_normal.jpg"
              }
            }
        """.trimIndent()

        val acc = TwitterResolver.parseFxTwitterUser(body, "officialjkt48")
        assertNotNull(acc)
        assertEquals("officialJKT48", acc!!.handle)
        assertEquals("JKT48", acc.displayName)
        assertEquals(
            "https://pbs.twimg.com/profile_images/2006409916005888001/g2dVU5_E_400x400.jpg",
            acc.avatarUrl,
        )

        assertNull(TwitterResolver.parseFxTwitterUser(body, "other_account"))
    }

    @Test
    fun parseFxTwitterTweet_extractsMultiPhotoAndHighestBitrateMp4() {
        val multiPhotoJson = """
            {
              "code": 200,
              "tweet": {
                "id": "2126709509028794825",
                "text": "Terima kasih semuanya!",
                "author": { "screen_name": "officialJKT48" },
                "media": {
                  "all": [
                    { "type": "photo", "url": "https://pbs.twimg.com/media/A.jpg?name=orig" },
                    { "type": "photo", "url": "https://pbs.twimg.com/media/B.jpg?name=orig" }
                  ]
                }
              }
            }
        """.trimIndent()

        val photoRes = TwitterResolver.parseFxTwitterTweet(multiPhotoJson, "fallback")
        assertEquals("officialJKT48", photoRes.author)
        assertEquals("jpg", photoRes.extension)
        assertEquals(2, photoRes.mediaUrls.size)
        assertEquals("Terima kasih semuanya!", photoRes.caption)

        val videoJson = """
            {
              "code": 200,
              "tweet": {
                "id": "2111092748363452600",
                "text": "Latihan hari ini",
                "author": { "screen_name": "Delynn_JKT48" },
                "media": {
                  "all": [
                    {
                      "type": "video",
                      "url": "https://video.twimg.com/amplify_video/1/vid/720.mp4",
                      "formats": [
                        { "container": "m3u8", "url": "https://video.twimg.com/pl.m3u8" },
                        { "container": "mp4", "bitrate": 632000, "url": "https://video.twimg.com/320.mp4" },
                        { "container": "mp4", "bitrate": 10368000, "url": "https://video.twimg.com/1080.mp4" },
                        { "container": "mp4", "bitrate": 2176000, "url": "https://video.twimg.com/720.mp4" }
                      ]
                    }
                  ]
                }
              }
            }
        """.trimIndent()

        val vidRes = TwitterResolver.parseFxTwitterTweet(videoJson, "fallback")
        assertEquals("mp4", vidRes.extension)
        assertEquals(listOf("https://video.twimg.com/1080.mp4"), vidRes.mediaUrls)
        assertEquals("Delynn_JKT48", vidRes.author)
    }

    @Test
    fun parseFxTwitterTweet_handlesMixedPhotoAndVideo() {
        val mixedJson = """
            {
              "code": 200,
              "tweet": {
                "id": "999888777",
                "text": "Mixed tweet",
                "author": { "screen_name": "tester" },
                "media": {
                  "all": [
                    { "type": "photo", "url": "https://pbs.twimg.com/media/pic.jpg?name=orig" },
                    { "type": "video", "url": "https://video.twimg.com/vid.mp4" }
                  ]
                }
              }
            }
        """.trimIndent()

        val res = TwitterResolver.parseFxTwitterTweet(mixedJson, "999888777")
        assertEquals("mp4", res.extension)
        assertEquals(
            listOf("https://pbs.twimg.com/media/pic.jpg?name=orig", "https://video.twimg.com/vid.mp4"),
            res.mediaUrls,
        )
    }

    @Test
    fun parseSyndicationTweet_extractsGifAndPhotoFallback() {
        val synJson = """
            {
              "id_str": "1234567890123",
              "text": "Embed video fallback",
              "user": { "screen_name": "jkt_fan" },
              "mediaDetails": [
                {
                  "type": "video",
                  "video_info": {
                    "variants": [
                      { "content_type": "application/x-mpegURL", "url": "https://video.twimg.com/pl.m3u8" },
                      { "content_type": "video/mp4", "bitrate": 832000, "url": "https://video.twimg.com/sd.mp4" },
                      { "content_type": "video/mp4", "bitrate": 2176000, "url": "https://video.twimg.com/hd.mp4" }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()
        val res = TwitterResolver.parseSyndicationTweet(synJson, "1234567890123")
        assertEquals("jkt_fan", res.author)
        assertEquals("mp4", res.extension)
        assertEquals(listOf("https://video.twimg.com/hd.mp4"), res.mediaUrls)
    }

    @Test
    fun parseFxTwitterMediaRss_parsesPhotosVideosDatesAndAuthorFilter() {
        val rss = """
            <?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0">
              <channel>
                <item>
                  <title>Foto terbaru &amp; konser</title>
                  <link>https://x.com/officialJKT48/status/2126732924787765502</link>
                  <pubDate>Sat, 28 Nov 2026 17:40:16 GMT</pubDate>
                  <enclosure url="https://pbs.twimg.com/media/HYOsUPI.jpg?name=orig" type="image/jpeg" />
                  <description>&lt;img src="https://pbs.twimg.com/media/HYOsUPI_2.jpg?name=orig" /&gt;</description>
                </item>
                <item>
                  <title>Video backstage</title>
                  <link>https://x.com/officialJKT48/status/2111092748363452600</link>
                  <pubDate>Fri, 16 Oct 2026 13:51:48 GMT</pubDate>
                  <enclosure url="https://video.twimg.com/amplify_video/1/1080.mp4?tag=29" type="video/mp4" />
                </item>
                <item>
                  <title>Wrong author should be skipped</title>
                  <link>https://x.com/someone_else/status/999999</link>
                  <pubDate>Sat, 28 Nov 2026 18:00:00 GMT</pubDate>
                  <enclosure url="https://pbs.twimg.com/media/wrong.jpg" type="image/jpeg" />
                </item>
              </channel>
            </rss>
        """.trimIndent()

        val posts = TwitterResolver.parseFxTwitterMediaRss(rss, "officialjkt48")
        assertEquals(2, posts.size)

        assertEquals("2126732924787765502", posts[0].id)
        assertEquals("Foto terbaru & konser", posts[0].caption)
        assertTrue(posts[0].isPhoto)
        assertTrue(posts[0].createdAt > 1_795_000_000_000L)
        assertEquals(2, posts[0].mediaUrls.size)

        assertEquals("2111092748363452600", posts[1].id)
        assertFalse(posts[1].isPhoto)
        assertEquals(listOf("https://video.twimg.com/amplify_video/1/1080.mp4?tag=29"), posts[1].mediaUrls)
    }

    @Test
    fun storageBuildFileName_formatsTwitterPrefixCorrectly() {
        val fileName = Storage.buildFileName("TWITTER", "POST", "officialJKT48", 1_795_887_616_000L, "jpg")
        assertTrue("Expected tw_post_ prefix, got: $fileName", fileName.startsWith("tw_post_officialjkt48_"))
        assertTrue(fileName.endsWith(".jpg"))
    }

    @Test
    fun parseTwitterSession_supportsRawTokenCookieHeaderAndBlankInputs() {
        assertNull(TwitterResolver.parseTwitterSession(null))
        assertNull(TwitterResolver.parseTwitterSession("   "))
        assertNull(TwitterResolver.parseTwitterSession("ct0=onlycsrf; lang=en"))

        val rawOnly = TwitterResolver.parseTwitterSession("abc123def4567890")
        assertNotNull(rawOnly)
        assertEquals("abc123def4567890", rawOnly!!.authToken)
        assertNull(rawOnly.ct0)
        assertEquals("auth_token=abc123def4567890; ct0=csrf99", rawOnly.cookieHeader("csrf99"))

        val fullCookie = TwitterResolver.parseTwitterSession("Cookie: auth_token=tok_xyz; ct0=csrf_123; twid=u%3D42")
        assertNotNull(fullCookie)
        assertEquals("tok_xyz", fullCookie!!.authToken)
        assertEquals("csrf_123", fullCookie.ct0)
        assertEquals("twid=u%3D42", fullCookie.extraCookie)
        assertEquals("twid=u%3D42; auth_token=tok_xyz; ct0=csrf_123", fullCookie.cookieHeader("csrf_123"))
    }

    @Test
    fun parseGraphQlUserByScreenName_parsesXWebAndLegacyShapes() {
        val xWebUser = """
            {
              "data": {
                "user_result_by_screen_name": {
                  "result": {
                    "__typename": "User",
                    "avatar": {
                      "image_url": "https://pbs.twimg.com/profile_images/999/avatar_normal.jpg"
                    },
                    "core": {
                      "name": "Private Oshi",
                      "screen_name": "private_oshi"
                    },
                    "privacy": { "protected": true }
                  }
                }
              }
            }
        """.trimIndent()

        val acc = TwitterResolver.parseGraphQlUserByScreenName(xWebUser, "Private_Oshi")
        assertNotNull(acc)
        assertEquals("private_oshi", acc!!.handle)
        assertEquals("Private Oshi", acc.displayName)
        assertEquals("https://pbs.twimg.com/profile_images/999/avatar_400x400.jpg", acc.avatarUrl)

        val unavailable = """
            {
              "data": {
                "user_result_by_screen_name": {
                  "result": { "__typename": "UserUnavailable" }
                }
              }
            }
        """.trimIndent()
        assertNull(TwitterResolver.parseGraphQlUserByScreenName(unavailable, "private_oshi"))
    }

    @Test
    fun parseTweetResultByRestId_parsesPrivateVideoAndMultiPhoto() {
        val videoBody = """
            {
              "data": {
                "tweet_result_by_rest_id": {
                  "rest_id": "2111092748363452600",
                  "result": {
                    "__typename": "TweetWithVisibilityResults",
                    "tweet": {
                      "rest_id": "2111092748363452600",
                      "core": {
                        "user_results": {
                          "result": {
                            "core": { "screen_name": "private_oshi" }
                          }
                        }
                      },
                      "details": {
                        "created_at_ms": 1795887616000,
                        "full_text": "Private clip! https://t.co/xyz123"
                      },
                      "media_entities2": [
                        {
                          "type": "video",
                          "media_url_https": "https://pbs.twimg.com/amplify_video_thumb/1/thumb.jpg",
                          "video_info": {
                            "variants": [
                              { "content_type": "application/x-mpegURL", "url": "https://video.twimg.com/pl.m3u8" },
                              { "bitrate": 950000, "content_type": "video/mp4", "url": "https://video.twimg.com/480.mp4" },
                              { "bitrate": 10368000, "content_type": "video/mp4", "url": "https://video.twimg.com/1080.mp4" }
                            ]
                          }
                        }
                      ]
                    }
                  }
                }
              }
            }
        """.trimIndent()

        val vid = TwitterResolver.parseTweetResultByRestId(videoBody, "fallback")
        assertEquals("private_oshi", vid.author)
        assertEquals("mp4", vid.extension)
        assertEquals("Private clip!", vid.caption)
        assertEquals(listOf("https://video.twimg.com/1080.mp4"), vid.mediaUrls)

        val photoBody = """
            {
              "data": {
                "tweet_result_by_rest_id": {
                  "result": {
                    "__typename": "Tweet",
                    "rest_id": "2126732924787765502",
                    "core": { "user_results": { "result": { "core": { "screen_name": "private_oshi" } } } },
                    "details": { "created_at_ms": 1795887616000, "full_text": "Private pics" },
                    "media_entities2": [
                      { "type": "photo", "media_url_https": "https://pbs.twimg.com/media/pic1.jpg" },
                      { "type": "photo", "media_url_https": "https://pbs.twimg.com/media/pic2.jpg" }
                    ]
                  }
                }
              }
            }
        """.trimIndent()
        val pic = TwitterResolver.parseTweetResultByRestId(photoBody, "fallback")
        assertEquals("jpg", pic.extension)
        assertEquals(
            listOf("https://pbs.twimg.com/media/pic1.jpg?name=orig", "https://pbs.twimg.com/media/pic2.jpg?name=orig"),
            pic.mediaUrls,
        )
    }

    @Test
    fun parseGraphQlTimeline_extractsAuthorMediaAndSkipsRetweetsAndOtherUsers() {
        val timelineJson = """
            {
              "data": {
                "user_result_by_screen_name": {
                  "result": {
                    "__typename": "User",
                    "profile_with_replies_timeline_v2": {
                      "timeline": {
                        "instructions": [
                          {
                            "__typename": "TimelineAddEntries",
                            "entries": [
                              {
                                "entry_id": "tweet-101",
                                "content": {
                                  "__typename": "TimelineTimelineItem",
                                  "content": {
                                    "__typename": "TimelineTweet",
                                    "tweet_results": {
                                      "result": {
                                        "__typename": "Tweet",
                                        "rest_id": "101",
                                        "core": { "user_results": { "result": { "core": { "screen_name": "private_oshi" } } } },
                                        "details": { "created_at_ms": 1795887616000, "full_text": "Private selfie" },
                                        "media_entities2": [
                                          { "type": "photo", "media_url_https": "https://pbs.twimg.com/media/selfie1.jpg" }
                                        ]
                                      }
                                    }
                                  }
                                }
                              },
                              {
                                "entry_id": "tweet-102",
                                "content": {
                                  "__typename": "TimelineTimelineItem",
                                  "content": {
                                    "__typename": "TimelineTweet",
                                    "tweet_results": {
                                      "result": {
                                        "__typename": "Tweet",
                                        "rest_id": "102",
                                        "retweeted_status_results": { "id": "rt" },
                                        "core": { "user_results": { "result": { "core": { "screen_name": "private_oshi" } } } },
                                        "details": { "created_at_ms": 1795887616000, "full_text": "RT @other: skip" },
                                        "media_entities2": [
                                          { "type": "photo", "media_url_https": "https://pbs.twimg.com/media/rt.jpg" }
                                        ]
                                      }
                                    }
                                  }
                                }
                              },
                              {
                                "entry_id": "tweet-103",
                                "content": {
                                  "__typename": "TimelineTimelineItem",
                                  "content": {
                                    "__typename": "TimelineTweet",
                                    "tweet_results": {
                                      "result": {
                                        "__typename": "Tweet",
                                        "rest_id": "103",
                                        "core": { "user_results": { "result": { "core": { "screen_name": "stranger" } } } },
                                        "details": { "created_at_ms": 1795887616000, "full_text": "Wrong user" },
                                        "media_entities2": [
                                          { "type": "photo", "media_url_https": "https://pbs.twimg.com/media/stranger.jpg" }
                                        ]
                                      }
                                    }
                                  }
                                }
                              }
                            ]
                          }
                        ]
                      }
                    }
                  }
                }
              }
            }
        """.trimIndent()

        val posts = TwitterResolver.parseGraphQlTimeline(timelineJson, "private_oshi")
        assertEquals(1, posts.size)
        assertEquals("101", posts[0].id)
        assertTrue(posts[0].isPhoto)
        assertEquals(listOf("https://pbs.twimg.com/media/selfie1.jpg?name=orig"), posts[0].mediaUrls)
    }

    @Test
    fun extractSsrTimelinePosts_andQueryDefinitionParserWorkOnLiveFormats() {
        val innerJson = """{"data":{"user_result_by_screen_name":{"result":{"profile_user_originals_timeline":{"timeline":{"instructions":[{"entries":[{"content":{"content":{"tweet_results":{"result":{"rest_id":"555","core":{"user_results":{"result":{"core":{"screen_name":"priv_acc"}}}},"details":{"created_at_ms":1795887616000,"full_text":"SSR item"},"media_entities2":[{"type":"photo","media_url_https":"https://pbs.twimg.com/media/ssr1.jpg"}]}}}}}]}]}}}}}}"""
        val escaped = innerJson.replace("\\", "\\\\").replace("\"", "\\\"")
        val fakeHtml = """<script>window.${'$'}R[24]={kind:"Result.Ok",value:"$escaped"};</script>"""

        val posts = TwitterResolver.extractSsrTimelinePosts(fakeHtml, "priv_acc")
        assertEquals(1, posts.size)
        assertEquals("555", posts[0].id)
        assertEquals(listOf("https://pbs.twimg.com/media/ssr1.jpg?name=orig"), posts[0].mediaUrls)

        val jsSnippet = """params:{id:`NewUserTweetsHash123`,metadata:{},name:`UserTweets`,operationKind:`query`};params:{id:`NewRestIdHash456`,metadata:{},name:`TweetResultByRestId`,operationKind:`query`}"""
        val defs = TwitterResolver.parseXWebQueryDefinitions(jsSnippet)
        assertEquals("NewUserTweetsHash123", defs["UserTweets"])
        assertEquals("NewRestIdHash456", defs["TweetResultByRestId"])
    }

    @Test
    fun parseFxTwitterChannelUser_extractsProfileAndUpgrades200x200Avatar() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0">
              <channel>
                <title>Freya Jayawardana (@Freya_JKT48)</title>
                <link>https://fxtwitter.com/Freya_JKT48</link>
                <description>Media from @Freya_JKT48 via FxTwitter.</description>
                <image>
                  <url>https://pbs.twimg.com/profile_images/2114895281833848832/5ba_hujr_200x200.jpg</url>
                  <title>Freya Jayawardana (@Freya_JKT48)</title>
                </image>
                <item>
                  <title>Ignore item title</title>
                  <link>https://x.com/Freya_JKT48/status/1234567890</link>
                </item>
              </channel>
            </rss>
        """.trimIndent()

        val acc = TwitterResolver.parseFxTwitterChannelUser(xml, "freya_jkt48")
        assertNotNull(acc)
        assertEquals("Freya_JKT48", acc!!.handle)
        assertEquals("Freya Jayawardana", acc.displayName)
        assertEquals(
            "https://pbs.twimg.com/profile_images/2114895281833848832/5ba_hujr_400x400.jpg",
            acc.avatarUrl,
        )
        assertNull(TwitterResolver.parseFxTwitterChannelUser(xml, "other_member"))
    }

    @Test
    fun parseFxTwitterMediaPage_extractsPhotosVideosCursorAndSkipsNonNativeOrRetweets() {
        val body = """
            {
              "code": 200,
              "results": [
                {
                  "id": "2133180563851001966",
                  "text": "Foto baru",
                  "created_timestamp": 1797424853,
                  "author": { "screen_name": "officialJKT48" },
                  "media": {
                    "all": [
                      { "type": "photo", "url": "https://pbs.twimg.com/media/abc123.jpg" },
                      { "type": "photo", "url": "https://pbs.twimg.com/media/def456.jpg?name=orig" }
                    ]
                  }
                },
                {
                  "id": "2133179433272189187",
                  "text": "Clip video",
                  "created_timestamp": 1797420000,
                  "author": { "screen_name": "officialJKT48" },
                  "media": {
                    "all": [
                      {
                        "type": "video",
                        "formats": [
                          { "container": "m3u8", "url": "https://video.twimg.com/pl.m3u8" },
                          { "container": "mp4", "bitrate": 832000, "url": "https://video.twimg.com/sd.mp4" },
                          { "container": "mp4", "bitrate": 10368000, "url": "https://video.twimg.com/1080.mp4" }
                        ]
                      }
                    ]
                  }
                },
                {
                  "id": "2132468308498895209",
                  "text": "YouTube external link",
                  "created_timestamp": 1797255038,
                  "author": { "screen_name": "officialJKT48" },
                  "media": { "external": { "type": "video", "url": "https://www.youtube.com/embed/bu6IZytUy90" } }
                },
                {
                  "id": "2132000000000000000",
                  "text": "Retweeted post",
                  "created_timestamp": 1797200000,
                  "reposted_by": { "screen_name": "officialJKT48" },
                  "author": { "screen_name": "stranger" },
                  "media": { "all": [ { "type": "photo", "url": "https://pbs.twimg.com/media/rt.jpg" } ] }
                }
              ],
              "cursor": { "top": "TOP_TOK", "bottom": "BOTTOM_CURSOR_1" }
            }
        """.trimIndent()

        val page = TwitterResolver.parseFxTwitterMediaPage(body, "officialjkt48")
        assertNotNull(page)
        assertTrue(page!!.hasMore)
        assertEquals("BOTTOM_CURSOR_1", page.nextCursor)
        assertEquals(4, page.rawItemCount)
        assertEquals(2, page.posts.size)

        assertEquals("2133180563851001966", page.posts[0].id)
        assertTrue(page.posts[0].isPhoto)
        assertEquals(1797424853000L, page.posts[0].createdAt)
        assertEquals(
            listOf("https://pbs.twimg.com/media/abc123.jpg?name=orig", "https://pbs.twimg.com/media/def456.jpg?name=orig"),
            page.posts[0].mediaUrls,
        )

        assertEquals("2133179433272189187", page.posts[1].id)
        assertFalse(page.posts[1].isPhoto)
        assertEquals(listOf("https://video.twimg.com/1080.mp4"), page.posts[1].mediaUrls)

        val emptyEnd = """{"code":200,"results":[],"cursor":{"top":"t","bottom":"DUMMY_EOF"}}"""
        val eofPage = TwitterResolver.parseFxTwitterMediaPage(emptyEnd, "officialjkt48")
        assertNotNull(eofPage)
        assertFalse(eofPage!!.hasMore)
        assertEquals(0, eofPage.rawItemCount)
    }

    @Test
    fun parseGraphQlTimelinePage_extractsBottomCursorAndHandlesProfileHandles() {
        val gqlBody = """
            {
              "data": {
                "user_result_by_screen_name": {
                  "result": {
                    "timeline_v2": {
                      "timeline": {
                        "instructions": [
                          {
                            "entries": [
                              {
                                "entry_id": "tweet-777",
                                "content": {
                                  "content": {
                                    "tweet_results": {
                                      "result": {
                                        "rest_id": "777",
                                        "core": { "user_results": { "result": { "core": { "screen_name": "priv_oshi" } } } },
                                        "details": { "created_at_ms": 1795887616000, "full_text": "Private clip" },
                                        "media_entities2": [
                                          { "type": "photo", "media_url_https": "https://pbs.twimg.com/media/p777.jpg" }
                                        ]
                                      }
                                    }
                                  }
                                }
                              },
                              {
                                "entry_id": "cursor-bottom-1",
                                "content": {
                                  "entryType": "TimelineTimelineCursor",
                                  "cursorType": "Bottom",
                                  "value": "DAAHCgABGQL_CURSOR_NEXT"
                                }
                              }
                            ]
                          }
                        ]
                      }
                    }
                  }
                }
              }
            }
        """.trimIndent()

        val page = TwitterResolver.parseGraphQlTimelinePage(gqlBody, "priv_oshi")
        assertTrue(page.hasMore)
        assertEquals("DAAHCgABGQL_CURSOR_NEXT", page.nextCursor)
        assertEquals(1, page.posts.size)
        assertEquals("777", page.posts[0].id)

        assertEquals("officialJKT48", TwitterResolver.extractAuthorHandle("https://x.com/officialJKT48/media"))
        assertNull(TwitterResolver.extractAuthorHandle("https://x.com/i/bookmarks"))
        assertNull(TwitterResolver.extractAuthorHandle("https://x.com/explore"))
    }
}
