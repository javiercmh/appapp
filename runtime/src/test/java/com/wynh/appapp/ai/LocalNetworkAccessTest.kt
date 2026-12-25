package com.wynh.appapp.ai

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalNetworkAccessTest {
    @Test fun onlyAddressesOnTheLocalNetworkNeedThePermission() {
        listOf("http://192.168.1.20:11434/v1", "https://10.0.2.2/v1", "http://172.16.0.4/v1", "http://100.64.0.1/v1", "http://nas.local/v1")
            .forEach { assertTrue(it, LocalNetworkAccess.needed(it)) }
        listOf("http://127.0.0.1:8080/v1", "https://1.1.1.1/v1", "not a url")
            .forEach { assertFalse(it, LocalNetworkAccess.needed(it)) }
    }
}
