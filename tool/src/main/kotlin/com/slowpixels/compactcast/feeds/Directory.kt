package com.slowpixels.compactcast.feeds

import com.slowpixels.compactcast.S

import com.slowpixels.compactcast.model.asTime
import com.slowpixels.compactcast.Words
import com.slowpixels.compactcast.model.Chapter
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.booleanOrNull
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import java.net.URLEncoder
import javax.xml.parsers.SAXParserFactory

/** [explicit]: Apple's directory marks the show explicit. For podcasts that's "trackExplicitness" ("collectionExplicitness" says "notExplicit" even for explicit shows). */
data class SearchResult(val title: String, val author: String, val feedUrl: String, val artworkUrl: String? = null, val explicit: Boolean = false)

/** Podcast search through Apple's public iTunes Search API (no key). */
object Directory {
    /**
     * Searches Apple's directory for the listener's own country ([country]), so shows from where they live come first
     * and shows Apple doesn't offer there drop out: "historia" finds Polish history shows in Poland, Spanish ones in the
     * US. Apple answers a country it has no store for with an error, and then it's asked again without one (its US store).
     */
    fun search(term: String): List<SearchResult> {
        val q = URLEncoder.encode(term, "UTF-8")
        val all = "https://itunes.apple.com/search?media=podcast&entity=podcast&limit=30&term=$q"
        val here = country()
        val body = if (here == null) Net.getText(all) else runCatching { Net.getText("$all&country=$here") }.getOrElse { Net.getText(all) }
        val results = Json.parseToJsonElement(body).jsonObject["results"]?.jsonArray ?: return emptyList()
        return results.mapNotNull { r ->
            val o = r.jsonObject
            val feed = o["feedUrl"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            SearchResult(o["collectionName"]?.jsonPrimitive?.contentOrNull ?: Words.of(S.work_untitled), o["artistName"]?.jsonPrimitive?.contentOrNull ?: "", feed,
                o["artworkUrl600"]?.jsonPrimitive?.contentOrNull, explicit = listOf("trackExplicitness", "collectionExplicitness").any { o[it]?.jsonPrimitive?.contentOrNull == "explicit" })
        }.distinctBy { it.feedUrl } // Apple sometimes lists the same feed twice
    }

    /**
     * Where the listener is, as two small letters ("pl"): the region the phone is set to (a tool can't read the SIM's
     * country on the Light Phone). Null when none is known.
     */
    fun country(): String? {
        return listOfNotNull(java.util.Locale.getDefault().country)
            .map { it.trim().lowercase(java.util.Locale.ROOT) }.firstOrNull { it.length == 2 && it.all { c -> c in 'a'..'z' } }
    }
}

/** OPML, the format Overcast and other apps export subscriptions in: import, and Settings › Export shows. */
object Opml {
    /** [shows] (title to feed address) as an OPML file that any podcast app, CompactCast included, can import. */
    fun write(shows: List<Pair<String, String>>): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        append("<opml version=\"2.0\">\n  <head>\n    <title>${attr(Words.of(S.work_opml_title))}</title>\n  </head>\n  <body>\n")
        for ((title, url) in shows) {
            val t = attr(title)
            append("    <outline type=\"rss\" text=\"$t\" title=\"$t\" xmlUrl=\"${attr(url)}\"/>\n")
        }
        append("  </body>\n</opml>\n")
    }

    /** Text safe inside an XML attribute: the five escapes, and no control characters XML can't hold. */
    private fun attr(s: String) = s.filter { it == '\t' || it >= ' ' }
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")

    fun parse(xml: String): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val factory = SAXParserFactory.newInstance()
        runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        runCatching { factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        // A byte-order mark (or blank lines) ahead of <?xml failed the parse: some apps save OPML that way (review 6.5).
        val source = InputSource(StringReader(xml.trimStart('\uFEFF', ' ', '\t', '\r', '\n')))
        factory.newSAXParser().parse(source, object : DefaultHandler() {
            override fun resolveEntity(publicId: String?, systemId: String?): InputSource = InputSource(StringReader(""))
            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                val tag = qName.orEmpty().ifEmpty { localName.orEmpty() }
                if (!tag.equals("outline", true) || attributes == null) return
                fun attr(name: String): String? = (0 until attributes.length).firstOrNull {
                    attributes.getQName(it).orEmpty().ifEmpty { attributes.getLocalName(it).orEmpty() }.equals(name, true)
                }?.let { attributes.getValue(it) }
                val url = attr("xmlUrl")?.trim()?.takeIf { it.isNotEmpty() } ?: return
                val title = attr("title")?.trim().orEmpty().ifBlank { attr("text")?.trim().orEmpty() }.ifBlank { url }
                out += title to url
            }
        })
        return out
    }
}

/** Podcasting 2.0 JSON chapters published with an episode. */
object FeedChapters {
    fun fetch(url: String): List<Chapter> {
        val root = Json.parseToJsonElement(Net.getText(url)).jsonObject
        val list = root["chapters"]?.jsonArray ?: return emptyList()
        return list.mapNotNull { c ->
            val o = c.jsonObject
            if (o["toc"]?.jsonPrimitive?.booleanOrNull == false) return@mapNotNull null
            val start = o["startTime"]?.jsonPrimitive?.doubleOrNull.asTime() ?: return@mapNotNull null
            Chapter(start, o["title"]?.jsonPrimitive?.contentOrNull ?: Words.of(S.work_chapter_untitled), "feed")
        }.sortedBy { it.start }
    }
}
