package me.rerere.rikkahub.data.ai.coreassistant

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import org.koin.core.context.GlobalContext
import kotlin.uuid.Uuid

class CoreContactWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val task = inputData.getString("task") ?: return Result.failure()
        val ticket = inputData.getString("occurrence") ?: return Result.failure()
        val manager = GlobalContext.get().get<CoreTaskManager>()
        return if (manager.deliver(Uuid.parse(task), Uuid.parse(ticket))) Result.success() else Result.retry()
    }
}
