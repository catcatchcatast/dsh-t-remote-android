package com.dsh.t.remote.ui.conversation



import com.dsh.t.remote.model.DshHistoryEntry
import com.dsh.t.remote.model.DshSessionHistory
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ConversationHistoryParserTest {
    @Test
    fun assistantAttemptSettlementIsKeptOutOfTranscript() {
        val attempt = entry("""{"seq":9,"type":"assistant/attempt","data":{"turn":3,"step":1,"text":"must not surface"}}""")
        val items = ConversationHistoryParser.parse(
            listOf(attempt),
        )

        assertTrue(items.isEmpty())
        assertFalse(ConversationHistoryParser.isFinalAssistantMessage(attempt))
    }

    @Test
    fun initialHistoryRequiresThreeActualUserConversationRounds() {
        val twoRounds = listOf(
            entry("""{"seq":1,"type":"user/message","data":{"content":"one"}}"""),
            entry("""{"seq":2,"type":"assistant/message","data":{"content":"answer one"}}"""),
            entry("""{"seq":3,"type":"tool/result","data":{"status":"completed"}}"""),
            entry("""{"seq":4,"type":"message/user","data":{"content":"two"}}"""),
            entry("""{"seq":5,"type":"assistant/message","data":{"content":"answer two"}}"""),
        )

        assertEquals(2, ConversationHistoryParser.userRoundCount(twoRounds))
        assertFalse(ConversationHistoryParser.hasAtLeastUserRounds(twoRounds, minimumRounds = 3))
        assertTrue(
            ConversationHistoryParser.hasAtLeastUserRounds(
                twoRounds + entry("""{"seq":6,"type":"client/user-message","data":{"content":"three"}}"""),
                minimumRounds = 3,
            ),
        )
    }

    @Test
    fun incompleteCachedSuffixDoesNotClaimServerBaseline() {
        val accumulator = ConversationHistoryAccumulator()
        accumulator.append(
            listOf(
                entry("""{"seq":5581,"type":"assistant/message","data":{"content":"answer"}}"""),
                entry("""{"seq":5618,"type":"turn/end","data":{"turn":14}}"""),
            ),
        )

        assertFalse(accumulator.hasServerBaseline())

        accumulator.append(
            listOf(entry("""{"seq":0,"type":"permission/preset","data":{"preset":"workspace-write"}}""")),
        )

        assertTrue(accumulator.hasServerBaseline())
    }

    @Test
    fun parsesUserAndAssistantMessagesFromNestedData() {
        val items = ConversationHistoryParser.parse(
            listOf(
                entry("""{"seq":1,"type":"user/message","data":{"content":"hello"}}"""),
                entry("""{"seq":2,"type":"assistant/message","data":{"content":"world"}}"""),
            ),
        )

        assertEquals(2, items.size)
        val user = items[0] as ConversationItem.UserMessage
        val assistant = items[1] as ConversationItem.AssistantMessage
        assertEquals(1L, user.seq)
        assertEquals("hello", user.text)
        assertEquals("world", assistant.text)
    }

    @Test
    fun mergesAssistantChunksByMessageId() {
        val items = ConversationHistoryParser.parse(
            listOf(
                entry("""{"seq":2,"type":"assistant/chunk","data":{"messageId":"m1","content":"Hel"}}"""),
                entry("""{"seq":3,"type":"assistant/chunk","data":{"messageId":"m1","content":"lo"}}"""),
            ),
        )

        assertEquals(1, items.size)
        val assistant = items.single() as ConversationItem.AssistantMessage
        assertEquals("m1", assistant.messageId)
        assertEquals("Hello", assistant.text)
        assertEquals(2L, assistant.seq)
        assertEquals(3L, assistant.lastSeq)
        assertTrue(assistant.isStreamingChunk)
    }

    @Test
    fun incrementalEventsProjectImmediatelyAndFinalMessageReplacesStreamingDraft() {
        val accumulator = ConversationHistoryAccumulator()

        accumulator.append(listOf(entry("""{"seq":1,"type":"user/message","data":{"content":"hello"}}""")))
        val cachedUser = accumulator.items().single() as ConversationItem.UserMessage
        assertEquals("hello", cachedUser.text)

        accumulator.append(listOf(entry("""{"seq":2,"type":"assistant/chunk","data":{"messageId":"m1","content":"Hel"}}""")))
        assertSame(cachedUser, accumulator.items().first())
        assertEquals("Hel", (accumulator.items().last() as ConversationItem.AssistantMessage).text)

        accumulator.append(listOf(entry("""{"seq":3,"type":"assistant/chunk","data":{"messageId":"m1","content":"lo"}}""")))
        assertSame(cachedUser, accumulator.items().first())
        assertEquals("Hello", (accumulator.items().last() as ConversationItem.AssistantMessage).text)

        accumulator.append(listOf(entry("""{"seq":4,"type":"assistant/message","data":{"messageId":"m1","content":"Hello!"}}""")))
        val final = accumulator.items().last() as ConversationItem.AssistantMessage
        assertEquals("Hello!", final.text)
        assertFalse(final.isStreamingChunk)
    }

    @Test
    fun batchHistoryMatchesIncrementalProjectionAndKeepsLaterLiveAppendIncremental() {
        val events = listOf(
            entry("""{"seq":3,"type":"assistant/message","data":{"content":"answer"}}"""),
            entry("""{"seq":1,"type":"user/message","data":{"content":"question"}}"""),
            entry("""{"seq":2,"type":"goal/change","data":{"summary":"goal updated"}}"""),
            entry("""{"seq":4,"type":"todo/write","data":{"todos":[{"content":"persist","status":"pending"}]}}"""),
            entry("""{"seq":5,"type":"compaction/start","data":{"compactionId":"compact-batch"}}"""),
            entry(
                """{"seq":6,"type":"compaction/summary","data":{"compactionId":"compact-batch","summary":[{"type":"text","text":"Earlier context"}],"shadowedSeqs":[1],"shadowedTokenCount":42}}""",
            ),
            entry(
                """{"seq":7,"type":"user/message","data":{"message":{"content":[{"type":"text","text":"checkpoint"}],"source":{"kind":"plugin","plugin":"compact","compactionId":"compact-batch"}}},"surfaceOp":{"op":"replace"}}""",
            ),
            entry("""{"seq":8,"type":"compaction/end","data":{"compactionId":"compact-batch"}}"""),
        )

        val batched = ConversationHistoryAccumulator().apply { append(events) }
        val incremental = ConversationHistoryAccumulator().apply {
            events.forEach { append(listOf(it)) }
        }

        assertEquals(incremental.items(), batched.items())
        assertEquals(listOf(1L, 2L, 3L, 7L), batched.items().mapNotNull { it.seq })
        assertEquals("Earlier context", (batched.items().last() as ConversationItem.Compaction).summary)

        val cachedFirst = batched.items().first()
        assertEquals(
            LiveAppendResult.Applied(9),
            batched.appendLive(
                entry("""{"seq":9,"type":"assistant/chunk","data":{"chunk":{"type":"text-delta","text":"live"}}}"""),
            ),
        )
        assertSame(cachedFirst, batched.items().first())
        assertEquals("live", (batched.items().last() as ConversationItem.AssistantMessage).text)
    }

    @Test
    fun olderCachedPageRebuildsOnceAndKeepsChronologicalOrder() {
        val accumulator = ConversationHistoryAccumulator()
        accumulator.append(
            listOf(
                entry("""{"seq":20,"type":"user/message","data":{"content":"newer"}}"""),
                entry("""{"seq":21,"type":"assistant/message","data":{"content":"answer"}}"""),
            ),
        )

        accumulator.append(listOf(entry("""{"seq":10,"type":"user/message","data":{"content":"older"}}""")))

        assertEquals(listOf(10L, 20L, 21L), accumulator.items().mapNotNull { it.seq })
        assertEquals("older", (accumulator.items().first() as ConversationItem.UserMessage).text)
    }

    @Test
    fun liveEventsWaitForMissingServerSequenceInsteadOfReorderingLocally() {
        val accumulator = ConversationHistoryAccumulator()
        accumulator.append(
            listOf(entry("""{"seq":40,"type":"user/message","data":{"content":"baseline"}}""")),
        )

        assertEquals(
            LiveAppendResult.Gap(expectedSeq = 41, receivedSeq = 42),
            accumulator.appendLive(
                entry("""{"seq":42,"type":"assistant/chunk","data":{"chunk":"second"}}"""),
            ),
        )
        assertEquals(listOf(40L), accumulator.items().mapNotNull { it.seq })

        assertEquals(
            LiveAppendResult.Applied(41),
            accumulator.appendLive(
                entry("""{"seq":41,"type":"assistant/chunk","data":{"chunk":"first "}}"""),
            ),
        )
        assertEquals(
            LiveAppendResult.Applied(42),
            accumulator.appendLive(
                entry("""{"seq":42,"type":"assistant/chunk","data":{"chunk":"second"}}"""),
            ),
        )
        assertEquals("first second", (accumulator.items().last() as ConversationItem.AssistantMessage).text)
        assertEquals(
            LiveAppendResult.Duplicate(42),
            accumulator.appendLive(
                entry("""{"seq":42,"type":"assistant/chunk","data":{"chunk":"second"}}"""),
            ),
        )
        assertEquals(42L, accumulator.lastSeq())
    }

    @Test
    fun realDshChunkFieldProjectsImmediatelyAndFinalMessageReplacesAnonymousDraft() {
        val accumulator = ConversationHistoryAccumulator()

        accumulator.append(
            listOf(
                entry("""{"seq":526,"type":"assistant/chunk","data":{"turn":5,"step":1,"chunk":"1. First line.\n"}}"""),
            ),
        )
        val first = accumulator.items().single() as ConversationItem.AssistantMessage
        assertEquals("1. First line.\n", first.text)
        assertTrue(first.isStreamingChunk)

        accumulator.append(
            listOf(
                entry("""{"seq":527,"type":"assistant/chunk","data":{"turn":5,"step":1,"chunk":"2. Second line."}}"""),
            ),
        )
        assertEquals(
            "1. First line.\n2. Second line.",
            (accumulator.items().single() as ConversationItem.AssistantMessage).text,
        )

        accumulator.append(
            listOf(
                entry(
                    """{"seq":528,"type":"assistant/message","data":{"turn":5,"step":1,"message":{"content":[{"type":"text","text":"1. First line.\n2. Second line."}]}}}""",
                ),
            ),
        )
        val final = accumulator.items().single() as ConversationItem.AssistantMessage
        assertEquals("1. First line.\n2. Second line.", final.text)
        assertFalse(final.isStreamingChunk)
    }

    @Test
    fun realDshReasoningStreamsSeparatelyFromAssistantText() {
        val items = ConversationHistoryParser.parse(
            listOf(
                entry(
                    """{"seq":520,"type":"assistant/chunk","data":{"chunk":{"type":"block-start","index":0}}}""",
                ),
                entry(
                    """{"seq":521,"type":"assistant/chunk","data":{"chunk":{"type":"reasoning-delta","index":0,"text":"private reasoning"}}}""",
                ),
                entry(
                    """{"seq":522,"type":"assistant/chunk","data":{"chunk":{"type":"usage","usage":{"output_tokens":3}}}}""",
                ),
            ),
        )

        val reasoning = items.single() as ConversationItem.Reasoning
        assertEquals("private reasoning", reasoning.text)
        assertEquals(521L, reasoning.seq)
    }

    @Test
    fun realDshTextDeltaChunkStreamsIntoAssistantMessage() {
        val item = ConversationHistoryParser.parse(
            listOf(
                entry(
                    """{"seq":523,"type":"assistant/chunk","data":{"chunk":{"type":"text-delta","index":1,"text":"visible now"}}}""",
                ),
            ),
        ).single() as ConversationItem.AssistantMessage

        assertEquals("visible now", item.text)
        assertTrue(item.isStreamingChunk)
    }

    @Test
    fun streamFinishControlDoesNotSplitFinalAssistantReplacement() {
        val items = ConversationHistoryParser.parse(
            listOf(
                entry(
                    """{"seq":523,"type":"assistant/chunk","data":{"chunk":{"type":"text-delta","text":"done"}}}""",
                ),
                entry(
                    """{"seq":524,"type":"assistant/chunk","data":{"chunk":{"type":"finish","reason":"stop"}}}""",
                ),
                entry(
                    """{"seq":525,"type":"assistant/message","data":{"message":{"content":[{"type":"text","text":"done"}]}}}""",
                ),
            ),
        )

        assertEquals(1, items.size)
        val final = items.single() as ConversationItem.AssistantMessage
        assertEquals("done", final.text)
        assertFalse(final.isStreamingChunk)
    }

    @Test
    fun turnFailureProjectsAVisibleSanitizedModelError() {
        val item = ConversationHistoryParser.parse(
            listOf(
                entry(
                    """{"seq":16,"type":"turn/end","data":{"turn":1,"reason":{"kind":"error","error":{"message":"llm-deepseek: no API key for provider route \"deepseek-official\"; private=/home/user/.dsh/.credentials.yaml","code":"MISSING_CREDENTIAL"}}}}""",
                ),
            ),
        ).single() as ConversationItem.Failure

        assertEquals("MISSING_CREDENTIAL", item.code)
        assertEquals("当前主机未配置所选模型的凭据", item.summary)
        assertFalse(item.summary.contains("/home/"))
        assertFalse(item.summary.contains("deepseek-official"))
    }

    @Test
    fun finalAssistantDetectionIgnoresStreamAndReasoningEnvelopes() {
        assertFalse(
            ConversationHistoryParser.isFinalAssistantMessage(
                entry("""{"seq":1,"type":"assistant/chunk","data":{"chunk":{"type":"text-delta","text":"A"}}}"""),
            ),
        )
        assertFalse(
            ConversationHistoryParser.isFinalAssistantMessage(
                entry(
                    """{"seq":2,"type":"assistant/message","data":{"message":{"content":[{"type":"reasoning","text":"private"}]}}}""",
                ),
            ),
        )
        assertTrue(
            ConversationHistoryParser.isFinalAssistantMessage(
                entry(
                    """{"seq":3,"type":"assistant/message","data":{"message":{"content":[{"type":"text","text":"done"}]}}}""",
                ),
            ),
        )
    }

    @Test
    fun mergesAdjacentAnonymousAssistantChunks() {
        val items = ConversationHistoryParser.parse(
            listOf(
                entry("""{"seq":10,"type":"assistant/chunk","data":{"content":"A"}}"""),
                entry("""{"seq":11,"type":"assistant/chunk","data":{"content":"B"}}"""),
            ),
        )

        assertEquals(1, items.size)
        assertEquals("AB", (items.single() as ConversationItem.AssistantMessage).text)
    }

    @Test
    fun deduplicatesEntriesBySequenceAcrossPages() {
        val accumulator = ConversationHistoryAccumulator()

        accumulator.appendPage(
            DshSessionHistory(
                entries = listOf(entry("""{"seq":1,"type":"user/message","data":{"content":"one"}}""")),
                hasMore = true,
                projectionsJson = null,
            ),
        )
        accumulator.appendPage(
            DshSessionHistory(
                entries = listOf(
                    entry("""{"seq":1,"type":"user/message","data":{"content":"one"}}"""),
                    entry("""{"seq":2,"type":"assistant/message","data":{"content":"two"}}"""),
                ),
                hasMore = false,
                projectionsJson = null,
            ),
        )

        assertEquals(2, accumulator.items().size)
        assertEquals(listOf(1L, 2L), accumulator.items().mapNotNull { it.seq })
        assertFalse(accumulator.hasMore)
        assertNull(accumulator.nextBeforeSeq())
    }

    @Test
    fun coreHistoryFallbackRecoversStrictSuffixAcrossOverlappingPages() {
        val recovered = contiguousHistoryEntriesAfter(
            acknowledgedSeq = 10,
            entries = listOf(
                entry("""{"seq":12,"type":"assistant/chunk","data":{"content":"B"}}"""),
                entry("""{"seq":13,"type":"assistant/message","data":{"content":"done"}}"""),
                entry("""{"seq":10,"type":"user/message","data":{"content":"old"}}"""),
                entry("""{"seq":11,"type":"assistant/chunk","data":{"content":"A"}}"""),
                entry("""{"seq":12,"type":"assistant/chunk","data":{"content":"B"}}"""),
            ),
        )

        assertEquals(
            listOf(11L, 12L, 13L),
            recovered?.map { JSONObject(it.eventJson).getLong("seq") },
        )
    }

    @Test
    fun coreHistoryFallbackRejectsServerSequenceGap() {
        val recovered = contiguousHistoryEntriesAfter(
            acknowledgedSeq = 10,
            entries = listOf(
                entry("""{"seq":11,"type":"assistant/chunk","data":{"content":"A"}}"""),
                entry("""{"seq":13,"type":"assistant/message","data":{"content":"done"}}"""),
            ),
        )

        assertNull(recovered)
    }

    @Test
    fun toolEventsBecomeCollapsedSafeCards() {
        val item = ConversationHistoryParser.parse(
            listOf(
                entry(
                    """{"seq":4,"type":"tool/call","data":{"toolName":"shell","status":"running","summary":"ls -la","result":"SECRET_OUTPUT","token":"SECRET_TOKEN"}}""",
                ),
            ),
        ).single() as ConversationItem.ToolCall

        assertEquals("shell", item.toolName)
        assertEquals("running", item.status)
        assertEquals("ls -la", item.summary)
        assertFalse(item.summary.orEmpty().contains("SECRET"))
        assertNull(item.detail)
    }

    @Test
    fun readAndSearchToolCallsShowTheirTargetInsteadOfCompleted() {
        val items = ConversationHistoryParser.parse(
            listOf(
                entry(
                    """{"seq":40,"type":"tool/call","data":{"callId":"read-1","name":"read","arguments":"{\"path\":\"src/main.kt\",\"offset\":10}"}}""",
                ),
                entry(
                    """{"seq":41,"type":"tool/result","data":{"message":{"source":{"kind":"tool","callId":"read-1"},"content":[]},"meta":{"path":"src/main.kt","lines":20}}}""",
                ),
                entry(
                    """{"seq":42,"type":"tool/call","data":{"callId":"grep-1","name":"grep","arguments":"{\"pattern\":\"sessionEvents\",\"path\":\"app/src\"}"}}""",
                ),
                entry(
                    """{"seq":43,"type":"tool/result","data":{"message":{"source":{"kind":"tool","callId":"grep-1"},"content":[]},"meta":{"shape":"grep","files":[]}}}""",
                ),
            ),
        ).filterIsInstance<ConversationItem.ToolCall>()

        assertEquals(listOf("src/main.kt", "sessionEvents"), items.map { it.summary })
        assertEquals(listOf("completed", "completed"), items.map { it.status })
    }

    @Test
    fun fileMutationToolCallShowsTheEditedFile() {
        val item = ConversationHistoryParser.parse(
            listOf(
                entry(
                    """{"seq":50,"type":"tool/call","data":{"callId":"edit-1","name":"edit","arguments":"{\"file_path\":\"app/src/Main.kt\",\"old_string\":\"private secret\"}"}}""",
                ),
            ),
        ).single() as ConversationItem.ToolCall

        assertEquals("app/src/Main.kt", item.summary)
        assertFalse(item.summary.orEmpty().contains("private secret"))
    }

    @Test
    fun todoWriteSnapshotIsNotRenderedAsUnsupportedEvent() {
        val items = ConversationHistoryParser.parse(
            listOf(
                entry(
                    """{"seq":5,"type":"todo/write","data":{"todos":[{"content":"Inspect logs","status":"completed"},{"content":"Fix Android UI","status":"in_progress"},{"content":"Run device tests","status":"pending"}]}}""",
                ),
            ),
        )

        assertTrue(items.isEmpty())
    }

    @Test
    fun pruneCompactionAuditEventsDoNotEnterTheConversationSurface() {
        val items = ConversationHistoryParser.parse(
            listOf(
                entry("""{"seq":10,"type":"compaction/prune","data":{"shadowedSeqs":[2],"shadowedTokenCount":40}}"""),
                entry("""{"seq":11,"type":"compaction/prune","data":{"shadowedSeqs":[4],"shadowedTokenCount":80}}"""),
                entry("""{"seq":12,"type":"compaction/prune","data":{"shadowedSeqs":[6],"shadowedTokenCount":120}}"""),
            ),
        )

        assertTrue(items.isEmpty())
    }

    @Test
    fun automaticCompactionLifecycleBuildsOneCheckpointRowLikeWeb() {
        val items = ConversationHistoryParser.parse(
            listOf(
                entry("""{"seq":20,"type":"compaction/start","data":{"compactionId":"compact-1","turn":2}}"""),
                entry(
                    """{"seq":21,"type":"compaction/summary","data":{"compactionId":"compact-1","summary":[{"type":"text","text":"Earlier context summary"}],"shadowedSeqs":[1,2,3],"shadowedTokenCount":456}}""",
                ),
                entry(
                    """{"seq":22,"type":"user/message","data":{"message":{"content":[{"type":"text","text":"PRIVATE CHECKPOINT"}],"source":{"kind":"plugin","plugin":"compact","compactionId":"compact-1"}}},"surfaceOp":{"op":"replace","start":1,"end":3},"sourceEventSeqs":[1,2,3,20,21]}""",
                ),
                entry("""{"seq":23,"type":"compaction/end","data":{"compactionId":"compact-1","turn":2}}"""),
            ),
        )

        val item = items.single() as ConversationItem.Compaction
        assertEquals("compact-1", item.compactionId)
        assertEquals(22L, item.seq)
        assertEquals("Earlier context summary", item.summary)
        assertEquals(3, item.shadowedItemCount)
        assertEquals(456L, item.shadowedTokenCount)
        assertFalse(item.safeText().contains("PRIVATE CHECKPOINT"))
    }

    @Test
    fun reasoningAndToolResultProjectAsCompactSequence() {
        val items = ConversationHistoryParser.parse(
            listOf(
                entry(
                    """{"seq":10,"type":"assistant/message","data":{"message":{"content":[{"type":"reasoning","text":"**Planning disk inspection**"},{"type":"tool-call","id":"call-1","name":"bash"}]}}}""",
                ),
                entry(
                    """{"seq":11,"type":"tool/call","data":{"callId":"call-1","name":"bash","arguments":"{\"command\":\"lsblk\",\"description\":\"Inspect physical disks\"}"}}""",
                ),
                entry(
                    """{"seq":12,"type":"tool/result","data":{"message":{"source":{"kind":"tool","callId":"call-1"},"content":[{"type":"tool-result","toolCallId":"call-1","content":[{"type":"text","text":"sda 1.8T"}]}]}}}""",
                ),
                entry(
                    """{"seq":13,"type":"assistant/message","data":{"message":{"content":[{"type":"text","text":"Total: 1.8 TB"}]}}}""",
                ),
            ),
        )

        assertEquals(3, items.size)
        val reasoning = items[0] as ConversationItem.Reasoning
        val tool = items[1] as ConversationItem.ToolCall
        val answer = items[2] as ConversationItem.AssistantMessage
        assertEquals("assistant/reasoning", reasoning.eventType)
        assertEquals("Planning disk inspection", reasoning.text)
        assertEquals("bash", tool.toolName)
        assertEquals("Inspect physical disks", tool.summary)
        assertEquals("sda 1.8T", tool.detail)
        assertEquals("completed", tool.status)
        assertEquals("Total: 1.8 TB", answer.text)
    }

    @Test
    fun cancelledApprovalMarksItsToolAsFailedAndPreservesTheDecision() {
        val items = ConversationHistoryParser.parse(
            listOf(
                entry(
                    """{"seq":8208,"type":"tool/call","data":{"callId":"bash-approval","name":"bash","arguments":"{\"description\":\"Passively decode receiver UART for two seconds\"}"}}""",
                ),
                entry(
                    """{"seq":8209,"type":"approval/asked","data":{"rpcId":"approval-1"}}""",
                ),
                entry(
                    """{"seq":8210,"type":"approval/decided","data":{"rpcId":"approval-1","outcome":"cancelled"}}""",
                ),
                entry(
                    """{"seq":8211,"type":"tool/result","data":{"message":{"source":{"kind":"tool","callId":"bash-approval"},"content":[{"type":"tool-result","toolCallId":"bash-approval","isError":true,"content":[{"type":"text","text":"Error: approval for escalating to \"danger-full-access\" was cancelled"}]}]}}}""",
                ),
            ),
        )

        val tool = items.filterIsInstance<ConversationItem.ToolCall>().single()
        val decision = items.filterIsInstance<ConversationItem.SystemSummary>()
            .single { it.eventType == "approval/decided" }
        assertEquals("failed", tool.status)
        assertEquals(ToolFailureKind.APPROVAL_CANCELLED, tool.failureKind)
        assertEquals("cancelled", decision.summary)
    }

    @Test
    fun splitsReasoningAndFinalTextFromOneAssistantMessage() {
        val items = ConversationHistoryParser.parse(
            listOf(
                entry(
                    """{"seq":21,"type":"assistant/message","data":{"message":{"content":[{"type":"reasoning","text":"Formulating concise response"},{"type":"text","text":"我是 gpt-5.6-luna。"}]}}}""",
                ),
            ),
        )

        assertEquals(2, items.size)
        assertEquals("Formulating concise response", (items[0] as ConversationItem.Reasoning).text)
        assertEquals("我是 gpt-5.6-luna。", (items[1] as ConversationItem.AssistantMessage).text)
    }

    @Test
    fun streamedReasoningKeepsServerOrderWhenFinalMessageReplacesStream() {
        val items = ConversationHistoryParser.parse(
            listOf(
                entry(
                    """{"seq":611,"type":"assistant/chunk","data":{"chunk":{"type":"block-start","index":0,"blockType":"reasoning"}}}""",
                ),
                entry(
                    """{"seq":612,"type":"assistant/chunk","data":{"chunk":{"type":"reasoning-delta","index":0,"text":"Planning answer"}}}""",
                ),
                entry(
                    """{"seq":613,"type":"assistant/chunk","data":{"chunk":{"type":"block-end","index":0,"block":{"type":"reasoning","text":"Planning answer"}}}}""",
                ),
                entry(
                    """{"seq":614,"type":"assistant/chunk","data":{"chunk":{"type":"block-start","index":1,"blockType":"text"}}}""",
                ),
                entry(
                    """{"seq":615,"type":"assistant/chunk","data":{"chunk":{"type":"text-delta","index":1,"text":"Final"}}}""",
                ),
                entry(
                    """{"seq":616,"type":"assistant/message","sourceEventSeqs":[611,612,613,614,615],"surfaceOp":"append","data":{"message":{"content":[{"type":"reasoning","text":"Planning answer"},{"type":"text","text":"Final answer"}]}}}""",
                ),
            ),
        )

        assertEquals(2, items.size)
        assertEquals("Planning answer", (items[0] as ConversationItem.Reasoning).text)
        assertEquals("Final answer", (items[1] as ConversationItem.AssistantMessage).text)
    }

    @Test
    fun toolOnlyFinalEnvelopeReplacesItsStreamedReasoning() {
        val items = ConversationHistoryParser.parse(
            listOf(
                entry(
                    """{"seq":17,"type":"assistant/chunk","data":{"chunk":{"type":"reasoning-delta","index":0,"text":"Planning parallel subagent invocations"}}}""",
                ),
                entry(
                    """{"seq":28,"type":"assistant/message","sourceEventSeqs":[15,17,18,19,20,21,22,23,24,25,26,27],"data":{"message":{"content":[{"type":"reasoning","text":"Planning parallel subagent invocations"},{"type":"tool-call","id":"call-a","name":"subagent"},{"type":"tool-call","id":"call-b","name":"subagent"}]}}}""",
                ),
            ),
        )

        assertEquals(1, items.size)
        assertEquals(
            "Planning parallel subagent invocations",
            (items.single() as ConversationItem.Reasoning).text,
        )
    }

    @Test
    fun toolOnlyAssistantEnvelopeDoesNotRenderAsUnsupportedEvent() {
        val items = ConversationHistoryParser.parse(
            listOf(
                entry(
                    """{"seq":22,"type":"assistant/message","data":{"message":{"content":[{"type":"tool-call","id":"call-1","name":"bash"}]}}}""",
                ),
            ),
        )

        assertTrue(items.isEmpty())
    }

    @Test
    fun systemAndDiagnosticEventsExposeOnlySafeSummary() {
        val items = ConversationHistoryParser.parse(
            listOf(
                entry("""{"seq":5,"type":"diagnostic/error","data":{"message":"disk low","secret":"DO_NOT_SHOW"}}"""),
                entry("""{"seq":6,"type":"system/status","data":{"message":"ready","credentials":"DO_NOT_SHOW"}}"""),
            ),
        )

        assertEquals(2, items.size)
        assertEquals("disk low", (items[0] as ConversationItem.SystemSummary).summary)
        assertEquals("ready", (items[1] as ConversationItem.SystemSummary).summary)
        assertTrue(items.none { it.safeText().contains("DO_NOT_SHOW") })
    }

    @Test
    fun unknownEventsNeverExposePayload() {
        val item = ConversationHistoryParser.parse(
            listOf(
                entry("""{"seq":7,"type":"plugin/private-event","data":{"content":"SECRET_PAYLOAD","token":"SECRET_TOKEN"}}"""),
            ),
        ).single() as ConversationItem.UnknownEvent

        assertEquals("plugin/private-event", item.eventType)
        assertFalse(item.safeText().contains("SECRET"))
    }

    @Test
    fun recognizesBundledDshAuditAndLifecycleEvents() {
        val eventTypes = listOf(
            "model/selection",
            "agent-preset/selected",
            "agent/inbox/spliced",
            "approval/asked",
            "approval/decided",
            "approval/policy",
            "command/run",
            "command/done",
            "feedback/record",
            "goal/change",
            "hook/invoked",
            "hook/result",
            "llm/retry",
            "llm/retry-started",
            "permission/preset",
            "plan/mode",
            "request/context",
            "request/header",
            "sandbox/mode",
            "schedule/change",
            "session/end-seed",
            "session/title",
            "session/title-llm-request",
            "team/member",
            "team/task",
            "web/deepseek-search-llm-request",
        )

        val items = ConversationHistoryParser.parse(
            eventTypes.mapIndexed { index, type ->
                entry("""{"seq":${index + 1},"type":"$type","data":{}}""")
            },
        )

        assertEquals(eventTypes, items.map { it.eventType })
        assertTrue(items.all { it is ConversationItem.SystemSummary })
    }

    @Test
    fun extractsImageReferencesWithoutEmbeddingImageData() {
        val item = ConversationHistoryParser.parse(
            listOf(
                entry(
                    """{"seq":8,"type":"user/message","data":{"content":[{"type":"text","text":"look"},{"type":"image","mediaType":"image/png","name":"screen.png","data":"BASE64_SECRET"}]}}""",
                ),
            ),
        ).single() as ConversationItem.UserMessage

        assertEquals("look", item.text)
        assertEquals(1, item.images.size)
        assertEquals("image/png", item.images.single().mediaType)
        assertEquals("screen.png", item.images.single().name)
        assertNull(item.images.single().uri)
        assertFalse(item.safeText().contains("BASE64_SECRET"))
    }

    @Test
    fun parsesSubAgentCardWithSafeFields() {
        val item = ConversationHistoryParser.parse(
            listOf(
                entry(
                    """{"seq":9,"type":"subagent/update","data":{"agentId":"agent-1","name":"worker","status":"running","summary":"checking files","payload":"SECRET"}}""",
                ),
            ),
        ).single() as ConversationItem.SubAgentCard

        assertEquals("agent-1", item.agentId)
        assertEquals("worker", item.name)
        assertEquals("running", item.status)
        assertEquals("checking files", item.summary)
        assertFalse(item.safeText().contains("SECRET"))
    }

    @Test
    fun subAgentCardsUseExplicitChildSessionIdInsteadOfEnvelopeSession() {
        val mobileEnvelope = ConversationHistoryParser.parse(
            listOf(
                entry(
                    """{"seq":10,"sessionId":"parent-session","type":"subagent/update","body":{"agentId":"agent-1","childSessionId":"child-session","name":"worker","status":"created"}}""",
                ),
            ),
        ).single() as ConversationItem.SubAgentCard
        assertEquals("child-session", mobileEnvelope.sessionId)

        val rootChild = ConversationHistoryParser.parse(
            listOf(
                entry(
                    """{"seq":11,"sessionId":"parent-session","childSessionId":"root-child","type":"subagent/update","body":{"agentId":"agent-2","childSessionId":"body-child","name":"worker","status":"created"}}""",
                ),
            ),
        ).single() as ConversationItem.SubAgentCard
        assertEquals("root-child", rootChild.sessionId)

        val rootOnly = ConversationHistoryParser.parse(
            listOf(
                entry(
                    """{"seq":12,"sessionId":"parent-session","type":"subagent/update","agentId":"agent-3","name":"worker","status":"created"}""",
                ),
            ),
        ).single() as ConversationItem.SubAgentCard
        assertNull(rootOnly.sessionId)
    }

    @Test
    fun subAgentCardsRetainLegacyDataSessionIdCompatibility() {
        val item = ConversationHistoryParser.parse(
            listOf(
                entry(
                    """{"seq":13,"sessionId":"parent-session","type":"subagent/update","data":{"agentId":"agent-1","sessionId":"legacy-child","name":"worker","status":"created"}}""",
                ),
            ),
        ).single() as ConversationItem.SubAgentCard

        assertEquals("legacy-child", item.sessionId)
    }

    private fun entry(json: String) = DshHistoryEntry(eventJson = json, viewJson = null)

    private fun ConversationItem.safeText(): String = when (this) {
        is ConversationItem.UserMessage -> text + images.joinToString { it.uri.orEmpty() }
        is ConversationItem.AssistantMessage -> text
        is ConversationItem.ToolCall -> listOf(toolName, status, summary, detail).joinToString()
        is ConversationItem.Reasoning -> text
        is ConversationItem.SystemSummary -> summary
        is ConversationItem.UnknownEvent -> eventType + summary
        is ConversationItem.SubAgentCard -> listOf(agentId, name, status, summary).joinToString()
        is ConversationItem.Failure -> listOf(code, summary).joinToString()
        is ConversationItem.Compaction -> listOf(compactionId, summary, shadowedItemCount, shadowedTokenCount).joinToString()
    }
}
