package com.smartx.rfid.api

import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Assert.assertTrue
import org.junit.Test

class XtrackLiveLoginTest {

    @Test
    fun loginAgainstConfiguredXtrack() = runBlocking {
        val values = listOf("XTRACK_URL", "XTRACK_API_KEY", "XTRACK_USERNAME", "XTRACK_PASSWORD")
            .map { name -> System.getenv(name)?.takeIf(String::isNotBlank) }
        assumeTrue("Set XTRACK_URL, XTRACK_API_KEY, XTRACK_USERNAME and XTRACK_PASSWORD to run the live test", values.all { it != null })

        val (baseUrl, apiKey, username, password) = values.filterNotNull()
        val result = Xtrack(baseUrl, apiKey).login(username, password)
        println(
            "Xtrack live login: authenticated=${result.isSuccess}; " +
                "warnings=${result.warnings.joinToString()}"
        )
        assertTrue("Xtrack login did not authenticate; check credentials and API response", result.isSuccess)
    }
}
