package com.github.kusl.meshnotes.core

import kotlin.random.Random
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BridgeProtocolTest {
    private val vectors = Json.parseToJsonElement(HtmlFixtures.bytes("bridge-vectors.json").decodeToString()).jsonObject

    private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content

    private fun refused(block: () -> Unit) {
        try {
            block()
        } catch (_: IllegalArgumentException) {
            return
        }
        fail("Expected a refusal")
    }

    @Test
    fun `ids and base64 match the server's test vectors`() {
        val records = vectors.getValue("records").jsonArray.map { it.jsonObject }
        assertEquals(4, records.size)
        for (r in records) {
            val bytes = Hex.decode(r.text("hex"))
            assertEquals(r.text("data"), BridgeProtocol.encodeData(bytes))
            assertArrayEquals(bytes, BridgeProtocol.decodeData(r.text("data")))
            assertEquals(r.text("id"), BridgeProtocol.idOf(bytes))
            assertArrayEquals(bytes, BridgeProtocol.intactData(BridgeItem(r.text("id"), r.text("data"))))
        }
        for (bad in vectors.getValue("invalidData").jsonArray) assertNull(BridgeProtocol.decodeData(bad.jsonObject.text("data")))
        for (id in vectors.getValue("invalidIds").jsonArray) assertNull(BridgeProtocol.intactData(BridgeItem(id.jsonPrimitive.content, "aGk=")))
    }

    @Test
    fun `an envelope keeps its bytes and its id through base64`() {
        val id = Uuid7.of(0x0189_ABCD_EF01L, 0xABC, 0x1234_5678_9ABC_DEF0L)
        val record = Records.signNote(Fixtures.alice, id, Fixtures.bareBody("hi")).record
        val envelope = Cbor.encode(record.toCbor())
        val item = BridgeItem(BridgeProtocol.idOf(envelope), BridgeProtocol.encodeData(envelope))
        val back = SignedRecord.fromCbor(Cbor.decode(BridgeProtocol.intactData(item)!!))
        assertEquals(record, back)
        assertEquals(item.id, BridgeProtocol.idOf(Cbor.encode(back.toCbor())))
        assertEquals("8f6ff732e861f12cdbccdfa526faf5f6a84fbe13b6303b70a77e062663958123", item.id)
    }

    @Test
    fun `answers with fields from newer servers still parse`() {
        val info = BridgeProtocol.parseInfo(
            """{"protocol":"opaque-record-bridge","version":1,"server":"s","future":{"a":[1,{"b":null}]},"limits":{"maxRequestBytes":16777216,"maxPushRecords":500,"maxPullRecords":500,"new":1},
            "channels":[{"app":"other","channel":"records","epoch":"x","cursor":"x.1","maxRecordBytes":1},
            {"app":"mesh-notes","channel":"records","description":"d","epoch":"e","cursor":"e.42","records":42,"usedBytes":53124,"capacityBytes":268435456,"maxRecordBytes":131072}]}""".encodeToByteArray(),
        )
        assertEquals("e.42", info.channel(BridgeProtocol.RECORDS)!!.cursor)
        assertNull(info.channel(BridgeProtocol.PREVIEWS))
        val page = BridgeProtocol.parsePage("""{"epoch":"e","reset":true,"records":[],"cursor":"c","more":false,"x":1}""".encodeToByteArray())
        assertTrue(page.reset)
    }

    @Test
    fun `paths carry the cursor untouched`() {
        assertEquals("/bridge/v1/mesh-notes/records/records?limit=100", BridgeProtocol.pullPath("records", null, 100))
        assertEquals("/bridge/v1/mesh-notes/records/records?limit=100", BridgeProtocol.pullPath("records", "", 100))
        assertEquals("/bridge/v1/mesh-notes/records/records?limit=5&after=a%2Bb%26c%3D.1", BridgeProtocol.pullPath("records", "a+b&c=.1", 5))
    }

    @Test
    fun `the homepage comes out of GitHub's answer, or nothing does`() {
        val answer = """{"id":1463956819,"name":"myblazorplayground","owner":{"login":"kusl","homepage":"https://wrong.example"},
            "homepage":"https://byte-dui-produced-frequency.trycloudflare.com","license":{"key":"agpl-3.0"},"mirror_url":null}"""
        assertEquals("https://byte-dui-produced-frequency.trycloudflare.com", BridgeProtocol.homepage(answer.encodeToByteArray()))
        for (none in listOf("""{}""", """{"homepage":null}""", """{"homepage":""}""", """{"homepage":"  "}""", """{"homepage":5}""", """{"homepage":["https://a.example"]}""")) {
            assertNull(none, BridgeProtocol.homepage(none.encodeToByteArray()))
        }
        for (bad in listOf("", "<html>", "[]", "\"text\"")) {
            try {
                BridgeProtocol.homepage(bad.encodeToByteArray())
                fail("Expected a refusal of $bad")
            } catch (e: BridgeException) {
                assertEquals(BridgeProblem.NO_ADDRESS, e.problem)
            }
        }
    }

    @Test
    fun `a chosen address is forgiving about form and strict about https`() {
        assertEquals("https://notes.example.org", BridgeAddress.custom(" notes.example.org ").toString())
        assertEquals("https://notes.example.org", BridgeAddress.custom("HTTPS://Notes.Example.org/bridge/v1?x=1#y").toString())
        assertEquals("https://192.168.1.5:8443", BridgeAddress.custom("https://192.168.1.5:8443/").toString())
        assertEquals("https://notes.example.org", BridgeAddress.custom("https://notes.example.org:443").toString())
        assertEquals("https://[fd00::1]:8443", BridgeAddress.custom("https://[fd00::1]:8443").toString())
        for (bad in listOf("", "   ", "http://notes.example.org", "ftp://a.example", "https://", "https://user:pw@a.example", "https://a b", "https://a.example:99999")) refused { BridgeAddress.custom(bad) }
    }

    @Test
    fun `a discovered address must be plain public https`() {
        assertEquals("https://a-b.trycloudflare.com", BridgeAddress.discovered("https://A-b.trycloudflare.com/").toString())
        for (bad in listOf("http://a.example", "a.example", "https://a.example:8443", "https://me@a.example", "javascript:alert(1)", "https:///x")) refused { BridgeAddress.discovered(bad) }
    }

    @Test
    fun `waits grow, spread a little and give way to the server's own wish`() {
        val low = object : Random() { override fun nextBits(bitCount: Int) = 0 }
        val minutes = (1..6).map { BridgeBackoff.delayMs(it, null, low) / 60_000 }
        assertEquals(listOf(1L, 5L, 30L, 120L, 120L, 120L), minutes)
        repeat(100) { assertTrue(BridgeBackoff.delayMs(1, null) in 60_000..72_000) }
        assertEquals(600_000, BridgeBackoff.delayMs(1, 600_000))
        assertTrue(BridgeBackoff.delayMs(3, 1_000) >= 30 * 60_000)
    }
}
