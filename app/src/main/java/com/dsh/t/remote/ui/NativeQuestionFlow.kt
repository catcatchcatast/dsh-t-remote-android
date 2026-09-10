package com.dsh.t.remote.ui

import org.json.JSONObject

internal data class NativeQuestionOption(
    val label: String,
    val description: String? = null,
)

internal data class NativeQuestionUi(
    val id: String,
    val question: String,
    val options: List<NativeQuestionOption>,
    val multiSelect: Boolean,
    val header: String? = null,
    val detail: String? = null,
)

internal data class NativeQuestionDraft(
    val selected: Set<String> = emptySet(),
    val custom: String = "",
    val skipped: Boolean = false,
) {
    val answered: Boolean get() = selected.isNotEmpty() || custom.isNotBlank()
    val complete: Boolean get() = answered || skipped

    fun editCustom(question: NativeQuestionUi, value: String): NativeQuestionDraft = copy(
        selected = if (question.multiSelect) selected else emptySet(),
        custom = value,
        skipped = false,
    )
}

internal data class NativeQuestionFlowState(
    val index: Int,
    val drafts: Map<String, NativeQuestionDraft>,
) {
    fun progressLabel(questions: List<NativeQuestionUi>): String = "${index.coerceIn(0, questions.lastIndex.coerceAtLeast(0)) + 1} / ${questions.size}"

    fun choose(questions: List<NativeQuestionUi>, label: String): NativeQuestionFlowState {
        val question = questions.getOrNull(index) ?: return this
        val current = drafts[question.id] ?: NativeQuestionDraft()
        val nextDraft = if (question.multiSelect) {
            current.copy(
                selected = if (label in current.selected) current.selected - label else current.selected + label,
                skipped = false,
            )
        } else {
            NativeQuestionDraft(selected = setOf(label))
        }
        return copy(
            index = if (!question.multiSelect && index < questions.lastIndex) index + 1 else index,
            drafts = drafts + (question.id to nextDraft),
        )
    }

    fun editCustom(questions: List<NativeQuestionUi>, value: String): NativeQuestionFlowState {
        val question = questions.getOrNull(index) ?: return this
        val current = drafts[question.id] ?: NativeQuestionDraft()
        return copy(drafts = drafts + (question.id to current.editCustom(question, value)))
    }

    fun focusCustom(questions: List<NativeQuestionUi>, questionIndex: Int = index): NativeQuestionFlowState {
        val question = questions.getOrNull(questionIndex) ?: return this
        if (question.multiSelect) return this
        val current = drafts[question.id] ?: NativeQuestionDraft()
        if (current.selected.isEmpty() && !current.skipped) return this
        return copy(drafts = drafts + (question.id to current.copy(selected = emptySet(), skipped = false)))
    }

    fun previous(): NativeQuestionFlowState = copy(index = (index - 1).coerceAtLeast(0))

    fun next(questions: List<NativeQuestionUi>): NativeQuestionFlowState = copy(index = (index + 1).coerceAtMost(questions.lastIndex.coerceAtLeast(0)))

    fun skip(questions: List<NativeQuestionUi>): NativeQuestionFlowState {
        val question = questions.getOrNull(index) ?: return this
        return copy(
            index = if (index < questions.lastIndex) index + 1 else index,
            drafts = drafts + (question.id to NativeQuestionDraft(skipped = true)),
        )
    }

    fun answersOrNull(questions: List<NativeQuestionUi>): List<NativeQuestionAnswer>? {
        if (questions.any { drafts[it.id]?.complete != true }) return null
        return questions.map { question ->
            val draft = drafts.getValue(question.id)
            val custom = draft.custom.trim().takeIf(String::isNotEmpty)
            NativeQuestionAnswer(
                id = question.id,
                selected = if (draft.skipped || (custom != null && !question.multiSelect)) {
                    emptyList()
                } else {
                    draft.selected.toList()
                },
                custom = custom,
            )
        }
    }

    companion object {
        fun create(questions: List<NativeQuestionUi>): NativeQuestionFlowState = NativeQuestionFlowState(
            index = 0,
            drafts = questions.associate { it.id to NativeQuestionDraft() },
        )
    }
}

internal fun parseNativeQuestions(payloadJson: String): List<NativeQuestionUi> = runCatching {
    val questions = JSONObject(payloadJson).getJSONArray("questions")
    buildList {
        for (index in 0 until questions.length()) {
            val raw = questions.optJSONObject(index) ?: continue
            val id = raw.optString("id").takeIf(String::isNotBlank) ?: continue
            val options = raw.optJSONArray("options")
            add(
                NativeQuestionUi(
                    id = id,
                    question = raw.optString("question").takeIf(String::isNotBlank) ?: id,
                    options = buildList {
                        if (options != null) {
                            for (optionIndex in 0 until options.length()) {
                                val option = options.opt(optionIndex)
                                val label = when (option) {
                                    is JSONObject -> option.optString("label").takeIf(String::isNotBlank)
                                    is String -> option.takeIf(String::isNotBlank)
                                    else -> null
                                } ?: continue
                                add(
                                    NativeQuestionOption(
                                        label = label,
                                        description = (option as? JSONObject)?.optString("description")
                                            ?.takeIf(String::isNotBlank),
                                    ),
                                )
                            }
                        }
                    },
                    multiSelect = raw.optBoolean("multiSelect", raw.optBoolean("multi_select", false)),
                    header = raw.optString("header").takeIf(String::isNotBlank),
                    detail = raw.optString("detail").takeIf(String::isNotBlank),
                ),
            )
        }
    }
}.getOrDefault(emptyList())
