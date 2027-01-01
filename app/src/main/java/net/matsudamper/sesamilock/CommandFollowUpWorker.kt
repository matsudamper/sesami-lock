package net.matsudamper.sesamilock

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withTimeoutOrNull
import net.matsudamper.sesamilock.sesame.core.coordinator.CommandOutcome
import net.matsudamper.sesamilock.sesame.core.coordinator.CommandPhase
import net.matsudamper.sesamilock.sesame.core.model.LockId
import net.matsudamper.sesamilock.sesame.core.model.LockIntent
import net.matsudamper.sesamilock.sesame.core.model.RegisteredLock
import net.matsudamper.sesamilock.sesame.core.transport.LockTransport

/**
 * 操作後にアプリが背面へ移ってもプロセスを動かし続け、操作の結果をウィジェットへ反映する。
 * 状態の取得だけを行い、命令は送らない。プロセスの終了後に再実行されたときも、現在の状態を 1 回取得するだけで終える。
 */
internal class CommandFollowUpWorker(
    context: Context,
    parameters: WorkerParameters,
) : CoroutineWorker(context, parameters) {
    private val graph = (context.applicationContext as SesameLockApplication).graph

    override suspend fun doWork(): Result {
        val lock = withTimeoutOrNull(REGISTRATION_TIMEOUT) { awaitRegisteredLock() } ?: return Result.success()
        val transport = graph.transports.getValue(lock.route)
        when (val phase = graph.coordinator.phase(lock.id).first { it !is CommandPhase.InProgress }) {
            is CommandPhase.Completed -> when (phase.outcome) {
                is CommandOutcome.SentButNotVerified -> withTimeoutOrNull(STATE_FOLLOW_UP_TIMEOUT) {
                    refreshUntilExpected(transport, lock.id, phase.intent)
                }

                is CommandOutcome.NotSent, CommandOutcome.Verified -> Unit
            }

            CommandPhase.Idle -> transport.refreshState(lock.id)

            is CommandPhase.InProgress -> Unit
        }
        withTimeoutOrNull(WIDGET_APPLY_TIMEOUT) { graph.widgetSync.awaitLatestApplied() }
        return Result.success()
    }

    private suspend fun awaitRegisteredLock(): RegisteredLock {
        val lockIdValue = inputData.getString(KEY_LOCK_ID)
        return graph.registrySync.registeredLocks
            .mapNotNull { locks -> locks.firstOrNull { it.id.value == lockIdValue } }
            .first()
    }

    private suspend fun refreshUntilExpected(transport: LockTransport, lockId: LockId, intent: LockIntent) {
        val snapshot = transport.snapshot(lockId)
        while (snapshot.value.observation?.state !in intent.expectedStates) {
            delay(STATE_REFRESH_INTERVAL)
            transport.refreshState(lockId)
        }
    }

    companion object {
        private const val KEY_LOCK_ID = "lock_id"
        private val REGISTRATION_TIMEOUT = 10.seconds
        private val STATE_FOLLOW_UP_TIMEOUT = 60.seconds
        private val STATE_REFRESH_INTERVAL = 5.seconds
        private val WIDGET_APPLY_TIMEOUT = 10.seconds

        fun createInputData(lockId: LockId): Data = workDataOf(KEY_LOCK_ID to lockId.value)
    }
}
