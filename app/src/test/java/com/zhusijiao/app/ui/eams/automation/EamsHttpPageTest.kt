package com.zhusijiao.app.ui.eams.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EamsHttpPageTest {
    @Test
    fun classifiesOfficialPagesByPath() {
        val prefix = "/https/webvpn"
        val paths = mapOf(
            "/cas/login" to EamsHttpPage.LOGIN,
            "/login" to EamsHttpPage.PORTAL,
            "/eams" to EamsHttpPage.ENTRY,
            "/eams/" to EamsHttpPage.ENTRY,
            "/eams/loginExt.action" to EamsHttpPage.ENTRY,
            "/eams/homeExt.action" to EamsHttpPage.HOME,
            "/eams/homeExt!main.action" to EamsHttpPage.HOME,
            "/eams/classroom/apply/free.action" to EamsHttpPage.CLASSROOM_FORM,
            "/eams/classroom/apply/free!search.action" to EamsHttpPage.CLASSROOM_RESULTS,
            "/eams/static/free.action" to EamsHttpPage.EAMS
        )
        paths.forEach { (path, page) ->
            assertEquals(page, EamsHttpPage.fromPath(path))
            assertEquals(page, EamsHttpPage.fromPath(prefix + path))
        }
    }

    @Test
    fun onlyTemporaryEntryAndHomeGetFailuresAllowRetry() {
        EamsHttpPage.entries.forEach { page ->
            val retry = page in setOf(EamsHttpPage.ENTRY, EamsHttpPage.HOME)
            assertEquals(retry, page.canRetryHome("GET", 500))
            assertFalse(page.canRetryHome("POST", 500))
            assertFalse(page.canRetryHome("GET", 401))
            assertFalse(page.canRetryHome("GET", 429))
            assertFalse(page.canRetryHome("GET", 501))
        }
        assertTrue(EamsHttpPage.HOME.canRetryHome("GET", 503))
    }
}
