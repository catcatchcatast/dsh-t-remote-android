package com.dsh.t.remote.runtime

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject


/**
 * Shell-only trigger for preparing every existing encrypted history cache before first-frame
 * sampling. The work remains in [SessionSyncCoordinator]'s application scope after this short
 * broadcast returns, so a large local cache cannot hold a broadcast receiver past its deadline.
 */
@AndroidEntryPoint
class DshHistoryPreviewPreparationReceiver : BroadcastReceiver() {
    @Inject
    lateinit var sessionSyncCoordinator: SessionSyncCoordinator

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_PREPARE_HISTORY_PREVIEWS) return
        sessionSyncCoordinator.prepareHistoryPreviewsForDiagnostics()
    }

    companion object {
        const val ACTION_PREPARE_HISTORY_PREVIEWS = "com.dsh.t.remote.action.PREPARE_HISTORY_PREVIEWS"
    }
}
