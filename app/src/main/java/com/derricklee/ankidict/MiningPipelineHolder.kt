package com.derricklee.ankidict

import android.content.Context

/**
 * Process-wide lazy MiningPipelineRunner + MiningRepository for screens and background queues
 * (Stremio console, UserDictionaryReparse, MiningJobQueue) without owning a second DI graph.
 * Lives for the process lifetime so in-flight work survives Activity rotation and teardown.
 */
object MiningPipelineHolder {

    @Volatile
    private var runner: MiningPipelineRunner? = null

    @Volatile
    private var repository: MiningRepository? = null

    fun of(context: Context): MiningPipelineRunner =
        runner ?: synchronized(this) {
            runner ?: run {
                val appCtx = context.applicationContext
                val repo = repository ?: MiningRepository(appCtx).also { repository = it }
                MiningPipelineRunner.createDefault(
                    context = appCtx,
                    miningRepository = repo,
                    dictionaryRepository = DictionaryRepository(appCtx),
                    shinjitaiRepository = ShinjitaiRepository(appCtx),
                    hskRepository = HskRepository(appCtx),
                ).also { runner = it }
            }
        }

    fun repositoryOf(context: Context): MiningRepository {
        repository?.let { return it }
        of(context)
        return requireNotNull(repository)
    }
}
