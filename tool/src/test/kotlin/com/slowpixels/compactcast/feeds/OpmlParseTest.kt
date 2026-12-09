package com.slowpixels.compactcast.feeds

import org.junit.Assert.assertEquals
import org.junit.Test

/** OPML import handles folders, empty xmlUrl, case-insensitive attributes, blank title fallback, BOM, and escaping. */
class OpmlParseTest {
    @Test fun roundTripsWrittenOpmlWithEscaping() {
        val shows = listOf(
            "Buzzcast" to "https://feeds.buzzsprout.com/1.rss",
            "Tom & Jerry's \"Show\" <Live>" to "https://x.fm/rss?a=1&b=2",
        )
        assertEquals(shows, Opml.parse(Opml.write(shows)))
    }

    @Test fun ignoresBlankXmlUrlMatchesCaseInsensitivelyAndFallsBackTitleToText() {
        val xml = "\uFEFF\n\n<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
            "<opml version=\"2.0\"><body>" +
            "<outline text=\"Empty Folder\" xmlUrl=\"\"/>" +
            "<outline text=\"Spaces Folder\" xmlUrl=\"   \"/>" +
            "<outline text=\"Tech\">" +
            "  <outline title=\"\" text=\"Text Fallback\" xmlURL=\"https://example.com/a.xml\"/>" +
            "  <outline title=\"   \" text=\"Whitespace Title\" xmlurl=\"https://example.com/b.xml\"/>" +
            "  <outline title=\"\" text=\"\" XMLURL=\"https://example.com/c.xml\"/>" +
            "  <OUTLINE title=\"Explicit Title\" text=\"Ignored Text\" xmlUrl=\"https://example.com/d.xml\"/>" +
            "</outline>" +
            "</body></opml>"
        assertEquals(
            listOf(
                "Text Fallback" to "https://example.com/a.xml",
                "Whitespace Title" to "https://example.com/b.xml",
                "https://example.com/c.xml" to "https://example.com/c.xml",
                "Explicit Title" to "https://example.com/d.xml",
            ),
            Opml.parse(xml),
        )
    }
}
