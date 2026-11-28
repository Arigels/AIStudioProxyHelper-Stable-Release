package com.aistudio.proxyhelper.termux

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.aistudio.proxyhelper.data.RuntimeReport
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap

data class TermuxRuntimeResult(
    val report: RuntimeReport? = null,
    val accessUnavailable: Boolean = false,
    val commandFailed: Boolean = false
)

class TermuxResultReceiver : BroadcastReceiver() {
    companion object {
        internal val pending = ConcurrentHashMap<String, CompletableDeferred<TermuxRuntimeResult>>()
    }

    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.data?.schemeSpecificPart ?: return
        val request = pending.remove(id) ?: return
        val result = intent.getBundleExtra("result")
        val parsed = when {
            result == null -> TermuxRuntimeResult()
            result.getInt("err", Activity.RESULT_OK) != Activity.RESULT_OK -> TermuxRuntimeResult(
                accessUnavailable = result.getString("errmsg").orEmpty().contains("allow-external-apps")
            )
            result.containsKey("exitCode") && result.getInt("exitCode") != 0 ->
                TermuxRuntimeResult(commandFailed = true)
            result.containsKey("exitCode") ->
                TermuxRuntimeResult(report = SilentKeepaliveCommands.parseReport(result.getString("stdout").orEmpty()))
            else -> TermuxRuntimeResult()
        }
        request.complete(parsed)
    }
}
