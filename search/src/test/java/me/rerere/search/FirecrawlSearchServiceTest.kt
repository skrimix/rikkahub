package me.rerere.search

import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FirecrawlSearchServiceTest {
    @Test
    fun `web and news items decode when optional fields are missing or null`() {
        val payload = SearchService.json.parseToJsonElement(
            """
            {
              "web": [
                {
                  "url": "https://www.instagram.com/reel/De2cGL3xnIO/",
                  "title": "ME17.9.11.1 ремонт эбу хендай Солярис",
                  "position": 15
                },
                {
                  "url": "https://example.com/null-fields",
                  "title": null,
                  "description": null
                }
              ],
              "news": [
                {
                  "url": "https://example.com/news-1",
                  "title": "News without snippet or date"
                },
                {
                  "url": "https://example.com/news-2",
                  "title": "News with snippet and date",
                  "snippet": "Breaking update",
                  "date": "2026-10-23"
                }
              ]
            }
            """.trimIndent()
        ).jsonObject

        val data = SearchService.json.decodeFromJsonElement<FirecrawlSearchResultData>(payload)
        val result = FirecrawlSearchService.mapSearchResult(data)

        assertEquals(4, result.items.size)

        assertEquals("ME17.9.11.1 ремонт эбу хендай Солярис", result.items[0].title)
        assertEquals("https://www.instagram.com/reel/De2cGL3xnIO/", result.items[0].url)
        assertEquals("", result.items[0].text)

        assertEquals("https://example.com/null-fields", result.items[1].title)
        assertEquals("", result.items[1].text)

        assertEquals("News without snippet or date", result.items[2].title)
        assertEquals("", result.items[2].text)
        assertEquals(null, result.items[2].publishedDate)

        assertEquals("Breaking update\n2026-10-23", result.items[3].text)
        assertEquals("2026-10-23", result.items[3].publishedDate)
    }

    @Test
    fun `categories schema advertises supported v2 categories`() {
        val schema = FirecrawlSearchService.parameters(SearchServiceOptions.FirecrawlOptions()) as InputSchema.Obj
        val description = schema.properties["categories"]!!.jsonObject["description"]!!.jsonPrimitive.content

        assertTrue(description.contains("developer"))
        assertTrue(description.contains("research"))
        assertTrue(description.contains("pdf"))
        assertTrue(description.contains("gov"))
        assertFalse(description.contains("`github`"))
    }
}
