package com.slowpixels.compactcast.feeds

import com.slowpixels.compactcast.model.Episode
import com.slowpixels.compactcast.model.EditState
import com.slowpixels.compactcast.model.Library
import com.slowpixels.compactcast.model.ShowRules
import com.slowpixels.compactcast.model.withChristian
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.io.Reader
import java.io.StringReader
import java.nio.file.Files
import javax.xml.parsers.DocumentBuilderFactory

/** Which shows look Christian (a suggestion only), and that nothing changes without the listener's yes. */
class ChristianFeedTest {

    private fun parseRss(xml: String): ParsedFeed = FeedParser.parse(xml, DomPullParser())

    @Test fun nestedApplePodcastsChristianityCategoryIsDetected() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
            <channel>
                <title>The Experience Community</title>
                <description>Services are Saturday at 4 &amp; 6 pm and Sunday at 8am, 10 am, &amp; 12 pm.</description>
                <itunes:author>Experience Community</itunes:author>
                <itunes:category text="Religion &amp; Spirituality">
                    <itunes:category text="Christianity" />
                </itunes:category>
                <item>
                    <title>Psalms - Chapter 23 (C. Trimble 12-6-26)</title>
                    <guid>ecc-561</guid>
                    <enclosure url="https://example.com/psalm23.mp3" type="audio/mpeg" />
                </item>
            </channel>
            </rss>
        """.trimIndent()
        val feed = parseRss(xml)
        assertEquals(listOf("Religion & Spirituality", "Christianity"), feed.categories)
        assertTrue(feed.isChristian)
    }

    @Test fun flatChristianityCategoryIsDetected() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
            <channel>
                <title>Daily Devotional</title>
                <itunes:category text="Christianity" />
            </channel>
            </rss>
        """.trimIndent()
        val feed = parseRss(xml)
        assertEquals(listOf("Christianity"), feed.categories)
        assertTrue(feed.isChristian)
    }

    @Test fun parentReligionCategoryWithChurchOrBibleWordingIsDetected() {
        val churchXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
            <channel>
                <title>Grace Fellowship</title>
                <itunes:author>Pastor John</itunes:author>
                <description>Weekly Sunday sermons teaching through the Bible.</description>
                <itunes:category text="Religion &amp; Spirituality" />
            </channel>
            </rss>
        """.trimIndent()
        val feed = parseRss(churchXml)
        assertEquals(listOf("Religion & Spirituality"), feed.categories)
        assertTrue(feed.isChristian)

        for (summary in listOf(
            "Teaching the gospel of Jesus Christ",
            "A Reformed Baptist church podcast",
            "Sunday sermons from our church family",
            "Calvary Chapel teaching through the Bible",
        )) {
            assertTrue(summary, FeedParser.isChristianFeed(listOf("Religion & Spirituality"), "Show", "Author", summary))
        }
        // One word, or words other faiths share, aren't enough under the plain Religion category.
        for (summary in listOf(
            "Verse by verse through the New Testament",
            "Exploring Biblical Scripture together",
            "Calvary Chapel messages",
        )) {
            assertFalse(summary, FeedParser.isChristianFeed(listOf("Religion & Spirituality"), "Show", "Author", summary))
        }
    }

    @Test fun showsAboutReligionFromOutsideOrOtherFaithsAreNotChristian() {
        for (summary in listOf(
            "An atheist looks at the Bible, the church and the gospel of Jesus",
            "Ex-evangelical voices on leaving the church and deconstructing faith in Jesus",
            "Separation of church and state, from a secular humanist perspective on Christian nationalism",
            "A rabbi reads the Hebrew Bible and asks what Christians get wrong about the gospel",
            "Muslim answers to Christian questions about Jesus and the Bible",
        )) {
            assertFalse(summary, FeedParser.isChristianFeed(listOf("Religion & Spirituality"), "Show", "Author", summary))
        }
        // Apple's Christianity category wins over words, but not over another faith's category.
        assertTrue(FeedParser.isChristianFeed(listOf("Religion & Spirituality", "Christianity"), "Show", "Author", ""))
        assertFalse(FeedParser.isChristianFeed(listOf("Christianity", "Judaism"), "Show", "Author", ""))
    }

    @Test fun otherReligionsAndSpiritualityAreNeverMarkedChristian() {
        val otherFaiths = listOf(
            "Islam",
            "Judaism",
            "Buddhism",
            "Hinduism",
            "Spirituality",
            "Sikh",
            "Sikhism",
            "Pagan",
            "Wicca",
            "New Age",
            "Atheism",
        )
        for (faith in otherFaiths) {
            val xml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
                <channel>
                    <title>Faith Talk</title>
                    <description>Weekly teachings discussing scripture, bible history, and church architecture.</description>
                    <itunes:category text="Religion &amp; Spirituality">
                        <itunes:category text="$faith" />
                    </itunes:category>
                </channel>
                </rss>
            """.trimIndent()
            val feed = parseRss(xml)
            assertFalse("Expected $faith to NOT be marked Christian", feed.isChristian)
        }
    }

    @Test fun bareReligionAndSecularShowsAreNotMarkedChristian() {
        // Bare Religion & Spirituality without explicit Christian church/Bible identity -> false
        assertFalse(
            FeedParser.isChristianFeed(
                categories = listOf("Religion & Spirituality"),
                title = "Interfaith Conversations",
                author = "World Faiths Institute",
                summary = "Exploring meditation, philosophy, and sacred traditions around the globe.",
            ),
        )

        // Secular comedy / tech / culture shows mentioning "church" or "bible" without a religion category -> false
        assertFalse(
            FeedParser.isChristianFeed(
                categories = listOf("Comedy"),
                title = "Sunday Laughs",
                author = "Comics",
                summary = "We joke about growing up in church and the comedy bible.",
            ),
        )
        assertFalse(
            FeedParser.isChristianFeed(
                categories = listOf("Technology"),
                title = "The Tech Bible",
                author = "Dev Cast",
                summary = "Your gospel for building apps, with Pastor Dave's keyboard reviews.",
            ),
        )
        assertFalse(
            FeedParser.isChristianFeed(
                categories = emptyList(),
                title = "Church History 101",
                author = "History Buff",
                summary = "Sermons and Bible translations.",
            ),
        )
    }

    @Test fun itemLevelCategoriesAreIgnored() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd">
            <channel>
                <title>Tech Weekly</title>
                <itunes:category text="Technology" />
                <item>
                    <title>Ep 1</title>
                    <itunes:category text="Christianity" />
                    <enclosure url="https://example.com/1.mp3" type="audio/mpeg" />
                </item>
            </channel>
            </rss>
        """.trimIndent()
        val feed = parseRss(xml)
        assertEquals(listOf("Technology"), feed.categories)
        assertFalse(feed.isChristian)
    }

    @Test fun theChristianSwitchLeavesCleanListeningAlone() {
        val initial = ShowRules()
        val on = initial.withChristian(true)
        assertTrue(on.scripture)
        assertTrue(on.scriptureMode)
        assertNull(on.cleanListening)
        val off = on.withChristian(false)
        assertFalse(off.scripture)
        assertFalse(off.scriptureMode)
        assertNull(off.cleanListening)
        // A listener's own Clean listening choice for the show survives either way.
        assertEquals(true, initial.copy(cleanListening = true).withChristian(true).withChristian(false).cleanListening)
        assertEquals(false, initial.copy(cleanListening = false).withChristian(true).cleanListening)
    }

    @Test fun nothingIsMarkedChristianWithoutTheListenersYes() = runTest {
        val dir = Files.createTempDirectory("christian-lib").toFile()
        val lib = Library(dir)
        val christianFeed = ParsedFeed(
            title = "The Experience Community",
            categories = listOf("Religion & Spirituality", "Christianity"),
            items = mutableListOf(ParsedItem(guid = "ep1", title = "Psalm 23", audioUrl = "https://example.com/1.mp3")),
        )
        assertTrue(christianFeed.isChristian)

        // Following with no answer (an OPML import, or Add when the feed couldn't be asked about): an ordinary show.
        val imported = lib.subscribe("https://example.com/church.xml", editNewest = false, known = christianFeed)
        assertFalse(imported.rules.scripture)
        assertFalse(imported.rules.scriptureMode)
        assertNull(imported.rules.cleanListening)

        // One episode taken from a preview: the show it leaves behind is ordinary too.
        val singleFeedUrl = "https://example.com/single-church.xml"
        assertTrue(lib.addOne(singleFeedUrl, christianFeed, christianFeed.items.first()) != null)
        val single = lib.podcast(singleFeedUrl)!!
        assertFalse(single.rules.scripture)
        assertNull(single.rules.cleanListening)

        // Following that show afterwards with a yes marks it, on the rules it already had.
        val yes = lib.subscribe(singleFeedUrl, editNewest = false, known = christianFeed,
            rulesOverride = { it.copy(scripture = true, scriptureMode = false) })
        assertTrue(yes.followed)
        assertTrue(yes.rules.scripture)
        assertFalse(yes.rules.scriptureMode)
        assertNull(yes.rules.cleanListening)

        // No: followed as any other show.
        val no = lib.subscribe("https://example.com/declined.xml", editNewest = false, known = christianFeed, rulesOverride = { it })
        assertFalse(no.rules.scripture)

        // Following again a show unfollowed with episodes kept, with no question asked, keeps the rules it had.
        lib.updateRules(imported.id) { it.copy(cleanListening = true) }
        lib.updateEpisode(Episode.makeId(imported.id, "ep1")) { it.copy(localFile = "ep1.mp3", state = EditState(kind = "done"), played = false) }
        lib.unsubscribe(imported.id)
        val refollowed = lib.subscribe(imported.feedUrl, editNewest = false, known = christianFeed)
        assertFalse(refollowed.rules.scripture)
        assertEquals(true, refollowed.rules.cleanListening)
    }

    /** Minimal DOM-backed XmlPullParser so JVM unit tests exercise FeedParser.parse on real XML. */
    private class DomPullParser : XmlPullParser {
        private data class Ev(val type: Int, val name: String? = null, val text: String? = null, val attrs: Map<String, String> = emptyMap())
        private var events: List<Ev> = listOf(Ev(XmlPullParser.START_DOCUMENT))
        private var index = 0

        override fun setInput(inReader: Reader) {
            val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = false }
            val doc = factory.newDocumentBuilder().parse(InputSource(inReader))
            val out = mutableListOf(Ev(XmlPullParser.START_DOCUMENT))
            fun walk(node: Node) {
                when (node.nodeType) {
                    Node.ELEMENT_NODE -> {
                        val el = node as Element
                        val attrs = buildMap {
                            for (i in 0 until el.attributes.length) {
                                val a = el.attributes.item(i)
                                put(a.nodeName, a.nodeValue)
                            }
                        }
                        out += Ev(XmlPullParser.START_TAG, name = el.tagName, attrs = attrs)
                        val children = el.childNodes
                        for (i in 0 until children.length) walk(children.item(i))
                        out += Ev(XmlPullParser.END_TAG, name = el.tagName)
                    }
                    Node.TEXT_NODE -> out += Ev(XmlPullParser.TEXT, text = node.nodeValue)
                    Node.CDATA_SECTION_NODE -> out += Ev(XmlPullParser.CDSECT, text = node.nodeValue)
                }
            }
            doc.documentElement?.let(::walk)
            out += Ev(XmlPullParser.END_DOCUMENT)
            events = out
            index = 0
        }

        override fun getEventType(): Int = events[index].type
        override fun next(): Int {
            if (index < events.lastIndex) index++
            return events[index].type
        }
        override fun getName(): String? = events[index].name
        override fun getText(): String? = events[index].text
        override fun getAttributeValue(namespace: String?, name: String): String? = events[index].attrs[name]
        override fun setFeature(name: String?, state: Boolean) = Unit
        override fun getFeature(name: String?): Boolean = false
        override fun setProperty(name: String?, value: Any?) = Unit
        override fun getProperty(name: String?): Any? = null
        override fun setInput(inputStream: InputStream?, inputEncoding: String?) = throw UnsupportedOperationException()
        override fun getInputEncoding(): String? = null
        override fun defineEntityReplacementText(entityName: String?, replacementText: String?) = Unit
        override fun getNamespaceCount(depth: Int): Int = 0
        override fun getNamespacePrefix(pos: Int): String? = null
        override fun getNamespaceUri(pos: Int): String? = null
        override fun getNamespace(prefix: String?): String? = null
        override fun getDepth(): Int = 0
        override fun getPositionDescription(): String = ""
        override fun getLineNumber(): Int = -1
        override fun getColumnNumber(): Int = -1
        override fun isWhitespace(): Boolean = false
        override fun getTextCharacters(holderForStartAndLength: IntArray?): CharArray = CharArray(0)
        override fun getNamespace(): String = ""
        override fun getPrefix(): String? = null
        override fun isEmptyElementTag(): Boolean = false
        override fun getAttributeCount(): Int = events[index].attrs.size
        override fun getAttributeNamespace(index: Int): String = ""
        override fun getAttributeName(index: Int): String = events[this.index].attrs.keys.elementAt(index)
        override fun getAttributePrefix(index: Int): String? = null
        override fun getAttributeType(index: Int): String = "CDATA"
        override fun isAttributeDefault(index: Int): Boolean = false
        override fun getAttributeValue(index: Int): String = events[this.index].attrs.values.elementAt(index)
        override fun nextToken(): Int = next()
        override fun require(type: Int, namespace: String?, name: String?) = Unit
        override fun nextText(): String = ""
        override fun nextTag(): Int = next()
    }
}
