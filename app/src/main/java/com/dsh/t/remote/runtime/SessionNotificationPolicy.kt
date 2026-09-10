/*
 * DSH T-remote: notification stage classification.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.dsh.t.remote.runtime

import com.dsh.t.remote.model.DshHistoryEntry
import com.dsh.t.remote.notification.DshSessionStage
import org.json.JSONObject


/** Maps only durable turn terminal events to background notification stages. */
internal fun notificationStageFor(entry: DshHistoryEntry): DshSessionStage? = runCatching {
    val event = JSONObject(entry.eventJson)
    if (!event.optString("type").equals("turn/end", ignoreCase = true)) return@runCatching null
    val data = event.optJSONObject("data") ?: event.optJSONObject("body") ?: return@runCatching null
    when (data.optJSONObject("reason")?.optString("kind")?.lowercase()) {
        "completed" -> DshSessionStage.FINAL
        "error" -> DshSessionStage.FAILED
        else -> null
    }
}.getOrNull()
