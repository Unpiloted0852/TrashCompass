package com.example.trashcompass

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PostpassQueryTest {

    private fun q(target: String) = PostpassClient.buildQuery(target, 41.882, -87.6278, 2000)

    @Test
    fun everyCatalogEntryProducesAFilter() {
        for (name in TagRepository.mapping.keys) {
            val sql = q(name)
            assertFalse("No filter for $name", sql.contains("WHERE ((false))"))
            assertTrue(sql.contains("geom && ST_MakeEnvelope("))
        }
    }

    @Test
    fun specSyntaxTranslates() {
        val sql = q("amenity=toilets OR toilets~yes|designated|public")
        assertTrue(sql, sql.contains("(tags->>'amenity'='toilets') OR (tags->>'toilets' ~ 'yes|designated|public')"))
        val combo = q("amenity=recycling&recycling_type=centre")
        assertTrue(combo, combo.contains("(tags->>'amenity'='recycling' AND tags->>'recycling_type'='centre')"))
        val anyValue = q("emergency=*")
        assertTrue(anyValue, anyValue.contains("(tags ? 'emergency')"))
    }

    @Test
    fun userTextCannotBreakOutOfStrings() {
        val sql = q("Bob's 100% _fish_ shop")
        assertTrue(sql, sql.contains("ILIKE '%Bob''s 100\\% \\_fish\\_ shop%'"))
        assertTrue(sql, sql.contains("tags->>'shop'='bob''s_100%__fish__shop'"))
    }

    /** Writes the SQL for every catalog entry (set -Dpostpass.dump=<file>) for checking against the live server. */
    @Test
    fun dumpQueries() {
        val path = System.getProperty("postpass.dump") ?: return
        File(path).printWriter().use { w ->
            for (name in TagRepository.mapping.keys) w.println(name + "\t" + q(name))
            for (t in listOf("starbucks", "Bob's 100% fish", "amenity=bench", "emergency=*"))
                w.println(t + "\t" + q(t))
            w.println("nearby\t" + PostpassClient.buildNearbyQuery(41.882, -87.6278, 300))
        }
    }
}
