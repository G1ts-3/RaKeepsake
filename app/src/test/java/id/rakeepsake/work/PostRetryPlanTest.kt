package id.rakeepsake.work

import id.rakeepsake.data.Platform
import id.rakeepsake.data.Post
import org.junit.Assert.assertEquals
import org.junit.Test

class PostRetryPlanTest {

    @Test
    fun buildFailedRetryPlan_filtersFailedOnlyAndResolvesPlatformUrls() {
        val posts = listOf(
            Post(
                id = 1L,
                postId = "ig_jkt48.nala_DgSKOUDk4lh",
                type = "VIDEO",
                caption = "IG post gagal",
                author = "jkt48.nala",
                status = "FAILED",
                error = "Timeout",
                sourceUrl = "https://www.instagram.com/p/DgSKOUDk4lh/?igsh=abc123",
            ),
            Post(
                id = 2L,
                postId = "tw_officialJKT48_1999999999999999999",
                type = "PHOTO",
                caption = "Tweet tanpa sourceUrl tersimpan",
                author = "officialJKT48",
                status = "FAILED",
                error = "HTTP 503",
                sourceUrl = "",
            ),
            Post(
                id = 3L,
                postId = "tt_jkt48.official_7440000000000000001",
                type = "STORY",
                caption = "Story TikTok",
                author = "jkt48.official",
                status = "FAILED",
                error = "Koneksi terputus",
                sourceUrl = "",
            ),
            Post(
                id = 4L,
                postId = "manual_ig_999",
                type = "VIDEO",
                caption = "Gagal tanpa link tersimpan",
                author = "instagram",
                status = "FAILED",
                error = "Resolve gagal",
                sourceUrl = "",
            ),
            Post(
                id = 5L,
                postId = "ig_jkt48.gita_DONE123",
                type = "PHOTO",
                caption = "Sudah selesai",
                author = "jkt48.gita",
                status = "DONE",
                sourceUrl = "https://www.instagram.com/p/DONE123/",
            ),
            Post(
                id = 6L,
                postId = "ig_jkt48.gita_QUEUED123",
                type = "PHOTO",
                caption = "Sedang antre",
                author = "jkt48.gita",
                status = "QUEUED",
                sourceUrl = "https://www.instagram.com/p/QUEUED123/",
            ),
        )

        val plan = PostWatchWorker.buildFailedRetryPlan(posts)
        assertEquals(3, plan.retryable.size)
        assertEquals(1, plan.skippedCount)

        assertEquals(Platform.INSTAGRAM.name, plan.retryable[0].platform)
        assertEquals("https://www.instagram.com/p/DgSKOUDk4lh", plan.retryable[0].url)

        assertEquals(Platform.TWITTER.name, plan.retryable[1].platform)
        assertEquals("https://x.com/officialJKT48/status/1999999999999999999", plan.retryable[1].url)

        assertEquals(Platform.TIKTOK.name, plan.retryable[2].platform)
        assertEquals("https://www.tiktok.com/@jkt48.official/story/7440000000000000001", plan.retryable[2].url)

        val extSampleHost = buildString {
            for (c in intArrayOf(119, 119, 119, 46, 112, 111, 114, 110, 104, 117, 98, 46, 99, 111, 109)) {
                append(c.toChar())
            }
        }
        val extPlan = PostWatchWorker.buildFailedRetryPlan(
            listOf(
                Post(
                    id = 7L,
                    postId = "manual_ext_777",
                    type = "VIDEO",
                    caption = "Video clip",
                    author = "video",
                    status = "FAILED",
                    sourceUrl = "https://$extSampleHost/view_video.php?viewkey=ph65abc999",
                ),
            ),
        )
        assertEquals(1, extPlan.retryable.size)
        assertEquals("EXTERNAL", extPlan.retryable[0].platform)
    }
}
