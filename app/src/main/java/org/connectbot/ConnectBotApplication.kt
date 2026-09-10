package org.connectbot

import android.app.Application
import android.os.StrictMode
import com.dsh.t.remote.diagnostics.SafeDiagnosticLog
import com.dsh.t.remote.tailnet.TsnetRuntime
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.connectbot.di.CoroutineDispatchers
import org.connectbot.logging.TimberInitializer
import timber.log.Timber
import javax.inject.Inject

@HiltAndroidApp
class ConnectBotApplication : Application() {

    @Inject
    lateinit var timberInitializer: TimberInitializer

    @Inject
    lateinit var tsnetRuntime: TsnetRuntime

    @Inject
    lateinit var dispatchers: CoroutineDispatchers

    @Inject
    lateinit var diagnosticLog: SafeDiagnosticLog

    private val startupScope = CoroutineScope(SupervisorJob())

    override fun onCreate() {
        super.onCreate()
        timberInitializer.initialize()
        diagnosticLog.record("app", "process_start", "success")
        val previousCrashHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            diagnosticLog.recordCrash(throwable)
            previousCrashHandler?.uncaughtException(thread, throwable)
        }
        startupScope.launch(dispatchers.io) {
            try {
                // Consent is checked inside start(). Prewarm before Room and UI finish loading so
                // selected and background Hosts can reuse the same ready Tailnet backend.
                tsnetRuntime.start()
            } catch (_: RuntimeException) {
                // Normal route resolution remains the fallback; startup must not fail with prewarm.
                Timber.w("Embedded Tailscale prewarm failed")
            }
        }
        if (BuildConfig.DEBUG) {
            StrictMode.setVmPolicy(
                StrictMode.VmPolicy.Builder()
                    .detectLeakedClosableObjects()
                    .penaltyLog()
                    .build(),
            )
        }
    }

    override fun onTerminate() {
        diagnosticLog.record("app", "process_stop", "success")
        startupScope.cancel()
        super.onTerminate()
    }
}
