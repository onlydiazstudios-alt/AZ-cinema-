package com.anotherzone.azcinema

import org.junit.Test
import org.junit.Assert.assertTrue

class TdLibCompatibilityTest {
    @Test
    fun requiredNestedTdApiClassesExistAndCanBeConstructed() {
        val requiredClasses = listOf(
            "GetAuthorizationState",
            "SetTdlibParameters",
            "RequestQrCodeAuthentication",
            "SetAuthenticationPhoneNumber",
            "CheckAuthenticationCode",
            "CheckAuthenticationPassword",
            "GetChats",
            "GetChat",
            "GetChatHistory",
            "DownloadFile",
            "GetFile",
            "ChatListMain",
            "ChatListArchive"
        )

        requiredClasses.forEach { className ->
            val qualifiedName = "org.drinkless.tdlib.TdApi" + '$' + className
            val apiClass = Class.forName(qualifiedName)
            assertTrue("$"+"className must be a TDLib API class", apiClass.simpleName == className)
            apiClass.getDeclaredConstructor().newInstance()
        }
    }
}
