package com.connor.podcasts2.data

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.Reader

/**
 * Minimal RSS 2.0 podcast parser: channel title, itunes:image, and per item
 * the title, guid, pubDate, enclosure (url/type/length), and itunes:duration.
 * Deliberately permissive — unknown elements are skipped, missing guids fall
 * back to the enclosure URL, and duplicate guids are dropped.
 */
object RssParser {

    fun parse(reader: Reader): FeedSnapshot {
        val parser = XmlPullParserFactory.newInstance().apply {
            isNamespaceAware = true
        }.newPullParser()
        parser.setInput(reader)

        var channelTitle = ""
        var coverUrl: String? = null
        val episodes = ArrayList<Episode>()

        var inChannel = false
        var inItem = false
        var tag = ""
        val text = StringBuilder()

        var itemTitle = ""
        var itemGuid = ""
        var itemDate: String? = null
        var itemEnclosureUrl = ""
        var itemEnclosureType: String? = null
        var itemSize: Long? = null
        var itemDuration: Long? = null
        var itemChaptersUrl: String? = null
        // show-notes candidates; best available wins at END_TAG item
        var itemContentEncoded = ""
        var itemSummary = ""
        var itemDescription = ""

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val name = parser.name.lowercase()
                    when {
                        name == "channel" -> inChannel = true
                        name == "item" && inChannel -> {
                            inItem = true
                            itemTitle = ""; itemGuid = ""; itemDate = null
                            itemEnclosureUrl = ""; itemEnclosureType = null
                            itemSize = null; itemDuration = null
                            itemChaptersUrl = null
                            itemContentEncoded = ""; itemSummary = ""; itemDescription = ""
                        }
                        name == "enclosure" && inItem -> {
                            itemEnclosureUrl = parser.getAttributeValue(null, "url") ?: ""
                            itemEnclosureType = parser.getAttributeValue(null, "type")
                            itemSize = parser.getAttributeValue(null, "length")?.toLongOrNull()
                        }
                        // <itunes:image href="..."/> at channel level. Some
                        // feeds (Relay FM) advertise http:// artwork; the app
                        // is https-only, and those hosts serve the same file
                        // over https, so upgrade the scheme at parse time.
                        name == "image" && inChannel && !inItem ->
                            coverUrl = parser.getAttributeValue(null, "href")
                                ?.replaceFirst("http://", "https://") ?: coverUrl
                        // <podcast:chapters url="..." type="application/json+chapters"/>
                        // — usually self-closing, so read the attribute on START_TAG
                        name == "chapters" && inItem ->
                            itemChaptersUrl = parser.getAttributeValue(null, "url") ?: itemChaptersUrl
                    }
                    tag = name
                    text.setLength(0)
                }
                XmlPullParser.TEXT -> text.append(parser.text)
                XmlPullParser.END_TAG -> {
                    val name = parser.name.lowercase()
                    val value = text.toString().trim()
                    when {
                        name == "item" -> {
                            if (itemEnclosureUrl.isNotBlank()) {
                                val guid = itemGuid.ifBlank { itemEnclosureUrl }
                                val episode = Episode(
                                    guid = guid,
                                    title = itemTitle.ifBlank { guid },
                                    pubDate = itemDate,
                                    durationSec = itemDuration,
                                    enclosureUrl = itemEnclosureUrl,
                                    enclosureType = itemEnclosureType,
                                    sizeBytes = itemSize,
                                    // full show notes first: content:encoded is
                                    // usually the long-form notes, description a teaser
                                    description = shownotes(itemContentEncoded, itemSummary, itemDescription),
                                    chaptersUrl = itemChaptersUrl?.takeIf { it.isNotBlank() }
                                )
                                if (episodes.none { it.guid == guid }) episodes.add(episode)
                            }
                            inItem = false
                        }
                        name == "title" -> {
                            if (inItem) itemTitle = value
                            else if (inChannel && value.isNotBlank()) channelTitle = value
                        }
                        name == "guid" && inItem -> itemGuid = value
                        name == "pubdate" && inItem -> if (value.isNotBlank()) itemDate = value
                        name == "duration" && inItem -> itemDuration = parseDuration(value)
                        // itunes:summary and content:encoded share names with
                        // channel-level tags, hence the inItem guard
                        name == "encoded" && inItem -> itemContentEncoded = value
                        name == "summary" && inItem -> itemSummary = value
                        name == "description" && inItem -> itemDescription = value
                    }
                    tag = ""
                }
            }
            event = parser.next()
        }
        return FeedSnapshot(title = channelTitle, coverUrl = coverUrl, episodes = episodes)
    }

    /** First non-blank candidate, capped so a bloated feed can't balloon the
     *  snapshot cache. Plain text here; HTML is decoded at display time. */
    private fun shownotes(vararg candidates: String): String? {
        val best = candidates.firstOrNull { it.isNotBlank() } ?: return null
        return best.take(20_000)
    }

    /** itunes:duration is plain seconds, or H:MM:SS / MM:SS. */
    fun parseDuration(raw: String): Long? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        if (!s.contains(":")) return s.toLongOrNull()
        val parts = s.split(":").map { it.toLongOrNull() ?: return null }
        var total = 0L
        for (p in parts) total = total * 60 + p
        return total
    }
}
