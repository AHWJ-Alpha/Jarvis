package com.jarvis.app.runtime

import org.junit.Assert.*
import org.junit.Test

class PhoneWorkflowExecutorTest {
    @Test fun resolvesCommonChineseAppAliasesToPackageIds() {
        assertEquals("com.ss.android.ugc.aweme", PhoneWorkflowExecutor.resolveAliasPackage("抖音"))
        assertEquals("tv.danmaku.bili", PhoneWorkflowExecutor.resolveAliasPackage("B站"))
        assertEquals("com.tencent.mm", PhoneWorkflowExecutor.resolveAliasPackage("微信"))
        assertEquals("com.tencent.mobileqq", PhoneWorkflowExecutor.resolveAliasPackage("QQ"))
        assertEquals("com.xingin.xhs", PhoneWorkflowExecutor.resolveAliasPackage("小红书"))
        assertEquals("jp.pxv.android", PhoneWorkflowExecutor.resolveAliasPackage("P站"))
        assertNull(PhoneWorkflowExecutor.resolveAliasPackage("不存在的应用123"))
    }
}
