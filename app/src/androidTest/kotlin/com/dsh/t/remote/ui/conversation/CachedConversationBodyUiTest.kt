/*
 * Copyright 2026 Kenny Root
 * Licensed under the Apache License, Version 2.0 (the "License").
 */
package com.dsh.t.remote.ui.conversation


import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.dsh.t.remote.model.DshCachedTextBody
import com.dsh.t.remote.model.DshDetailsRef
import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.HostId
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import org.connectbot.HiltComponentActivity
import org.connectbot.R
import org.connectbot.ui.theme.ConnectBotTheme
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class CachedConversationBodyUiTest {
    @get:Rule(order = 0)
    val hiltRule = HiltAndroidRule(this)

    @get:Rule(order = 1)
    val compose = createAndroidComposeRule<HiltComponentActivity>()

    private val session = DshSessionRef(HostId("fixture-host"), "fixture-session")
    private val body = DshCachedTextBody(DshDetailsRef(4, 1, "message.content.0"), 2, 33)
    private val parts = listOf(ConversationBodyPart("preview must stay hidden", body))

    @Before
    fun setUp() {
        hiltRule.inject()
    }

    @Test
    fun readsOnlySelectedSectionAndNeverRendersPreviewAsBody() {
        val reads = mutableListOf<Int>()
        compose.setContent {
            ConnectBotTheme {
                CachedConversationBody("preview must stay hidden", parts, session, "message", { ref, cached, index ->
                    assertEquals(session, ref)
                    assertEquals(body, cached)
                    reads += index
                    if (index == 0) "First complete section" else "Second complete section"
                })
            }
        }
        awaitText("First complete section")
        compose.onNodeWithText("preview must stay hidden").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(0), reads) }
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.dsh_body_next)).performClick()
        awaitText("Second complete section")
        compose.onNodeWithText("First complete section").assertDoesNotExist()
        compose.runOnIdle { assertEquals(listOf(0, 1), reads) }
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.dsh_body_previous)).performClick()
        awaitText("First complete section")
        compose.runOnIdle { assertEquals(listOf(0, 1, 0), reads) }
    }

    @Test
    fun failedSectionIsExplicitAndRetryReadsSameSection() {
        var attempts = 0
        compose.setContent {
            ConnectBotTheme {
                CachedConversationBody("preview must stay hidden", parts, session, "message", { _, _, index ->
                    assertEquals(0, index)
                    attempts++
                    if (attempts == 1) error("fixture unavailable")
                    "Recovered section"
                })
            }
        }
        awaitText(compose.activity.getString(R.string.dsh_body_cache_unavailable))
        compose.onNodeWithText("preview must stay hidden").assertDoesNotExist()
        compose.onNodeWithText(compose.activity.getString(R.string.dsh_body_retry)).performClick()
        awaitText("Recovered section")
        compose.runOnIdle { assertEquals(2, attempts) }
    }

    private fun awaitText(text: String) {
        compose.waitUntil(timeoutMillis = 5_000) {
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }
}
