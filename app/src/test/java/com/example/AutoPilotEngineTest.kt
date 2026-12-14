package com.example

import com.example.engine.ErrorCollector
import com.example.engine.ProxyManager
import com.example.engine.SsrfValidator
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoPilotEngineTest {

  @Test
  fun ssrfValidator_blocksLocalhostPrivateAndMetadata() = runTest {
    assertFalse(SsrfValidator.validateUrl("http://localhost:8080/test").valid)
    assertFalse(SsrfValidator.validateUrl("http://127.0.0.1/admin").valid)
    assertFalse(SsrfValidator.validateUrl("http://169.254.169.254/latest/meta-data").valid)
    assertFalse(SsrfValidator.validateUrl("http://192.168.1.1").valid)
    assertFalse(SsrfValidator.validateUrl("http://10.0.0.1").valid)
    assertFalse(SsrfValidator.validateUrl("ftp://example.com").valid)
    assertFalse(SsrfValidator.validateUrl("https://user:pass@example.com").valid)
  }

  @Test
  fun proxyManager_validatesFieldsAndSocksAuthRestriction() = runTest {
    val pm = ProxyManager()
    assertTrue(pm.validateProxyFields("HTTP", "", 8080) != null)
    assertTrue(pm.validateProxyFields("HTTP", "proxy.example.com", 70000) != null)
    assertEquals(null, pm.validateProxyFields("HTTP", "proxy.example.com", 8080))
    val socksAuth = pm.testProxyConnection("SOCKS5", "proxy.example.com", 1080, "user", "pass")
    assertFalse(socksAuth.success)
  }

  @Test
  fun errorCollector_separatesJsAndNetworkErrors() {
    val collector = ErrorCollector("run_test_1")
    collector.recordJsError("pageerror", "Uncaught ReferenceError: x is not defined", "https://example.com")
    collector.recordNetworkError("http_status", "HTTP 502 Bad Gateway", "https://example.com/api")

    val all = collector.getAll()
    assertEquals(2, all.size)
    assertEquals("JS_ERROR", all[0].errorType)
    assertEquals("NETWORK_ERROR", all[1].errorType)
  }
}
