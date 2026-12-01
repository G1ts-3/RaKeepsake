package id.rakeepsake.shared.net

import id.rakeepsake.shared.util.TextCodec

data class HlsSegmentRef(
    val uri: String,
    val sequenceNumber: Long,
    val key: String,
)

data class HlsFetchedPlaylist(
    val masterUrl: String,
    val mediaUrl: String?,
    val segments: List<HlsSegmentRef>,
    val endList: Boolean,
    val mapUri: String?,
    val hasMediaSequence: Boolean,
)

/** Parser HLS master & media playlist murni Kotlin untuk perekam Live Android dan iOS. */
object HlsPlaylistParser {
    private data class Variant(val bw: Long, val height: Int, val uri: String)

    fun pickVariant(master: String, quality: String = "ASLI"): String {
        val lines = master.lines()
        val variants = mutableListOf<Variant>()
        var pendingBw = 0L
        var pendingH = 0
        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.startsWith("#EXT-X-STREAM-INF")) {
                pendingBw = Regex("BANDWIDTH=(\\d+)").find(trimmed)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                pendingH = Regex("RESOLUTION=\\d+x(\\d+)").find(trimmed)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            } else if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                variants.add(Variant(pendingBw, pendingH, trimmed))
                pendingBw = 0
                pendingH = 0
            }
        }
        if (variants.isEmpty()) {
            return lines.firstOrNull { it.isNotBlank() && !it.startsWith("#") }
                ?: throw Exception("master tanpa varian")
        }
        val chosen = if (quality == "ASLI" || variants.none { it.height > 0 }) {
            variants.maxByOrNull { it.bw }!!
        } else {
            val target = quality.toIntOrNull() ?: 1080
            variants.filter { it.height in 1..target }.maxByOrNull { it.height }
                ?: variants.minByOrNull { it.height }!!
        }
        return chosen.uri
    }

    fun ingestMediaPlaylist(baseUrl: String, body: String): HlsFetchedPlaylist {
        var mapUri: String? = null
        val segments = mutableListOf<HlsSegmentRef>()
        var endList = false
        var pending: String? = null
        var mediaSequence = 0L
        var hasExplicitSeq = false

        val lines = body.lines()
        for (raw in lines) {
            val line = raw.trim()
            if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                mediaSequence = line.removePrefix("#EXT-X-MEDIA-SEQUENCE:").trim().toLongOrNull() ?: 0L
                hasExplicitSeq = true
                break
            }
        }

        var currentSeq = mediaSequence
        for (raw in lines) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXT-X-MAP:") -> {
                    mapUri = Regex("URI=\"([^\"]+)\"").find(line)?.groupValues?.get(1)
                }
                line.startsWith("#EXTINF") -> pending = "next"
                line.startsWith("#EXT-X-ENDLIST") -> endList = true
                line.startsWith("#") -> {}
                pending == "next" -> {
                    val cleanPath = line.substringBefore('?')
                    val filename = cleanPath.substringAfterLast('/').ifBlank { cleanPath }
                    val key = if (hasExplicitSeq) "seq_${currentSeq}_$filename" else filename
                    segments.add(HlsSegmentRef(uri = line, sequenceNumber = currentSeq, key = key))
                    pending = null
                    currentSeq++
                }
            }
        }
        return HlsFetchedPlaylist(baseUrl, baseUrl, segments, endList, mapUri, hasExplicitSeq)
    }

    fun resolveSegmentUri(baseUrl: String, ref: String): String {
        val resolved = TextCodec.resolveUri(baseUrl, ref)
        val baseQuery = baseUrl.substringAfter('?', "")
        return if (baseQuery.isNotBlank() && !resolved.contains('?')) {
            "$resolved?$baseQuery"
        } else {
            resolved
        }
    }
}
