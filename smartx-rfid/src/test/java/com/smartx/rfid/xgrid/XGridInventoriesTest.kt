package com.smartx.rfid.xgrid

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class XGridInventoriesTest {
    private val server = MockWebServer()

    @Before
    fun startServer() = server.start()

    @After
    fun stopServer() = server.shutdown()

    @Test
    fun `inventory routes use documented defaults and parse responses`() = runBlocking {
        server.enqueue(json("""{"token":"test-token","expires_at":"2099-01-01T00:00:00Z"}"""))
        server.enqueue(json("""{"items":[{"id":81,"status":"pending"}],"total":1,"limit":50,"offset":0}"""))
        server.enqueue(json("""{"inventory":{"id":81,"expected_objects":[{"epc":"E20001"}]},"include_objects":false}"""))
        server.enqueue(json("""{"message":"ok","status":"pending_review"}"""))
        server.enqueue(json("""{"message":"ok","status":"pending_review"}"""))
        val client = XGrid(baseUrl(), "user", "password")

        assertTrue(client.login())
        val inventories = client.getMyInventories()
        val export = client.exportInventory(81)
        client.submitInventoryReadings(81, emptyList())
        client.submitInventoryReadings(81, listOf("E20001", "E20001"))

        assertEquals(1, (inventories["items"] as List<*>).size)
        assertEquals(1, inventories["total"])
        assertEquals(81, export["inventory"].let { (it as Map<*, *>)["id"] })
        val listRequest = server.takeRequest()
        assertEquals("POST", listRequest.method)
        assertEquals("/api/auth/login", listRequest.path)
        val inventoriesRequest = server.takeRequest()
        assertEquals("GET", inventoriesRequest.method)
        assertEquals("/api/inventories/my_inventories", inventoriesRequest.requestUrl?.encodedPath)
        assertEquals("false", inventoriesRequest.requestUrl?.queryParameter("include_completed"))
        assertEquals("50", inventoriesRequest.requestUrl?.queryParameter("limit"))
        assertEquals("0", inventoriesRequest.requestUrl?.queryParameter("offset"))
        assertEquals("Bearer test-token", inventoriesRequest.getHeader("Authorization"))
        val exportRequest = server.takeRequest()
        assertEquals("/api/inventories/export/81", exportRequest.requestUrl?.encodedPath)
        assertEquals("true", exportRequest.requestUrl?.queryParameter("include_expected"))
        assertEquals("true", exportRequest.requestUrl?.queryParameter("only_not_found"))
        assertEquals("false", exportRequest.requestUrl?.queryParameter("include_objects"))
        assertEquals("false", exportRequest.requestUrl?.queryParameter("include_results"))
        assertEquals("50000", exportRequest.requestUrl?.queryParameter("limit"))
        assertEquals("0", exportRequest.requestUrl?.queryParameter("offset"))
        val readingsRequest = server.takeRequest()
        assertEquals("POST", readingsRequest.method)
        assertEquals("/api/inventories/81/readings", readingsRequest.requestUrl?.encodedPath)
        assertEquals(0, JSONObject(readingsRequest.body.readUtf8()).getJSONArray("epcs").length())
        assertEquals("Bearer test-token", readingsRequest.getHeader("Authorization"))
        val repeatedReadingsRequest = server.takeRequest()
        val payload = JSONObject(repeatedReadingsRequest.body.readUtf8())
        assertEquals(setOf("epcs"), payload.keys().asSequence().toSet())
        assertEquals(listOf("E20001", "E20001"), (0 until payload.getJSONArray("epcs").length())
            .map { payload.getJSONArray("epcs").getString(it) })
    }

    @Test
    fun `inventory list accepts configured paging options`() = runBlocking {
        server.enqueue(json("""{"token":"test-token","expires_at":"2099-01-01T00:00:00Z"}"""))
        server.enqueue(json("""{"items":[],"total":0,"limit":10,"offset":20}"""))
        val client = XGrid(baseUrl(), "user", "password")

        client.login()
        client.getMyInventories(includeCompleted = true, limit = 10, offset = 20)
        server.takeRequest()
        val request = server.takeRequest()

        assertEquals("true", request.requestUrl?.queryParameter("include_completed"))
        assertEquals("10", request.requestUrl?.queryParameter("limit"))
        assertEquals("20", request.requestUrl?.queryParameter("offset"))
    }

    private fun json(body: String) = MockResponse()
        .setHeader("Content-Type", "application/json")
        .setBody(body)

    private fun baseUrl() = "http://${server.hostName}:${server.port}"
}