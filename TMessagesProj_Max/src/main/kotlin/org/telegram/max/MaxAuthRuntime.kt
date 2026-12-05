package org.telegram.max

import android.content.Context
import org.telegram.messenger.ApplicationLoader
import java.io.File
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.ExecutionException

/** Lazy composition root for auth ownership. This does not activate or mutate auth state. */
object MaxAuthRuntime {
    @Volatile private var workerThread: Thread? = null
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "max-auth-owner").apply { isDaemon = true; workerThread = this }
    }
    internal class Publication(val snapshot: MaxAuthSnapshot, val view: MaxAuthOwnershipView?)
    @Volatile private var published = Publication(MaxAuthSnapshot.SignedOut, null)
    @Volatile private var owner: MaxAuthOwnership? = null
    private val initializationLock = Any()

    /** First access initializes exactly once; callers should initialize off the UI thread. */
    private fun owner(): MaxAuthOwnership {
        owner?.let { return it }
        return synchronized(initializationLock) {
            owner ?: createOwner().also { owner = it }
        }
    }

    /** All mutations run FIFO; callers must not hold the UI thread waiting for this. */
    internal fun <T> serialized(action: (MaxAuthOwnership) -> T): T {
        check(Thread.currentThread() !== workerThread) { "Recursive auth transaction" }
        try {
            return executor.submit(Callable { action(owner()) }).get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw authFailure()
        } catch (_: ExecutionException) {
            throw authFailure()
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            throw authFailure()
        }
    }

    internal fun submit(onFailure: (Throwable) -> Unit = {}, action: (MaxAuthOwnership) -> Unit) {
        try {
            executor.execute {
                try { action(owner()) }
                catch (_: Throwable) {
                    closePublishedAdmission()
                    onFailure(authFailure())
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            closePublishedAdmission()
            onFailure(authFailure())
        }
    }

    /** Prepare on the owner executor, outside the short client admission lock. */
    internal fun preparePublication(owner: MaxAuthOwnership): Publication =
        Publication(owner.reconnectCredentials() ?: MaxAuthSnapshot.SignedOut, owner.view())

    /** Atomic, non-blocking publication after the client's final admission check. */
    internal fun publish(publication: Publication) { published = publication }

    internal fun closePublishedAdmission() {
        val generation = published.view?.authGeneration ?: 0L
        published = Publication(MaxAuthSnapshot.SignedOut, MaxAuthOwnershipView(
            MaxAuthOwnershipPhase.RETIREMENT_REQUIRED, null, null, generation, false, false
        ))
    }

    internal fun cachedView(): MaxAuthOwnershipView? = published.view

    /** Compatibility read only; the legacy token is never written here. */
    val token: String? get() = published.snapshot.let {
        when (it) {
            MaxAuthSnapshot.SignedOut -> null
            is MaxAuthSnapshot.MigratedToken -> it.token
            is MaxAuthSnapshot.Active -> it.token
        }
    }

    val accountId: Long get() = (published.snapshot as? MaxAuthSnapshot.Active)?.accountId ?: 0L

    val namespace: String? get() = (published.snapshot as? MaxAuthSnapshot.Active)?.namespace

    private fun authFailure() = IllegalStateException("Не удалось прочитать или сохранить данные входа")

    private fun createOwner(): MaxAuthOwnership {
        val context = ApplicationLoader.applicationContext
            ?: throw IllegalStateException("Application context unavailable")
        val preferences = context.getSharedPreferences("max_account", Context.MODE_PRIVATE)
        val backend = MaxAuthDiskBackend(
            authDirectory(context.noBackupFilesDir),
            { preferences.getString("token", null) }
        )
        return MaxAuthOwnership(backend) { UUID.randomUUID().toString() }.also { it.initialize() }
    }

    // Android may expose the app directory through /data/user/0 rather than /data/data.
    // Resolve only the Android-provided parent. The backend still rejects a redirected child.
    internal fun authDirectory(noBackupFilesDir: File): File =
        File(noBackupFilesDir.canonicalFile, "max_auth")
}
