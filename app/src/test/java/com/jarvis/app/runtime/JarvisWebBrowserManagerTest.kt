package com.jarvis.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class JarvisWebBrowserManagerTest {

    @Test
    fun normalizeUrlAcceptsSafeHttpAndRejectsUnsafeSchemes() {
        assertEquals("https://example.com/path", JarvisWebBrowserManager.normalizeUrl("https://example.com/path"))
        assertEquals("http://127.0.0.1:18790", JarvisWebBrowserManager.normalizeUrl("http://127.0.0.1:18790"))
        assertEquals("https://github.com/trending", JarvisWebBrowserManager.normalizeUrl("github.com/trending"))
        assertEquals("", JarvisWebBrowserManager.normalizeUrl("javascript:alert(1)"))
        assertEquals("", JarvisWebBrowserManager.normalizeUrl("file:///etc/passwd"))
        assertEquals("", JarvisWebBrowserManager.normalizeUrl("content://media/external"))
        assertEquals("", JarvisWebBrowserManager.normalizeUrl("plain search words"))
    }

    @Test
    fun resolveInputToUrlRoutesDomainsAndSearchQueriesCleanly() {
        assertEquals("https://docs.python.org", JarvisWebBrowserManager.resolveInputToUrl("docs.python.org", "bing"))
        val bingQuery = JarvisWebBrowserManager.resolveInputToUrl("Kotlin 协程教程", "bing")
        assertTrue(bingQuery.startsWith("https://cn.bing.com/search?q="))
        val baiduQuery = JarvisWebBrowserManager.resolveInputToUrl("今日新闻", "baidu")
        assertTrue(baiduQuery.startsWith("https://www.baidu.com/s?wd="))
    }
}
