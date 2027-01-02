package net.matsudamper.sesamilock

import android.content.Context
import android.os.Build
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import net.matsudamper.sesamilock.sesame.core.model.LockId

internal class CommandFollowUpScheduler(private val context: Context) {
    fun schedule(lockId: LockId) {
        val request = OneTimeWorkRequestBuilder<CommandFollowUpWorker>()
            .setInputData(CommandFollowUpWorker.createInputData(lockId))
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                }
            }
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            "command-follow-up:${lockId.value}",
            ExistingWorkPolicy.REPLACE,
            request,
        )
    }
}
