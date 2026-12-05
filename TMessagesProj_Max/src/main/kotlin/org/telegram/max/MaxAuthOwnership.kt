package org.telegram.max

/** Durable authentication values. Secret-bearing values deliberately redact toString(). */
sealed class MaxAuthSnapshot {
    object SignedOut : MaxAuthSnapshot() { override fun toString() = "SignedOut" }
    class MigratedToken(val token: String, val accountHint: Long? = null) : MaxAuthSnapshot() {
        override fun toString() = "MigratedToken([redacted])"
    }
    class Active(val token: String, val accountId: Long, val namespace: String) : MaxAuthSnapshot() {
        override fun toString() = "Active([redacted], accountId=$accountId, namespace=[opaque])"
    }
}

/** Opaque persistence operations. A thrown write is treated as possibly committed/uncertain. */
interface MaxAuthOwnershipBackend {
    fun readAuth(): MaxAuthSnapshot?
    fun writeAuth(snapshot: MaxAuthSnapshot)
    fun readRunMarker(): Boolean
    fun writeRunMarker()
    fun deleteRunMarker()
    fun readRetirementVeto(): Boolean
    fun writeRetirementVeto()
    fun deleteRetirementVeto()
    fun readLegacyToken(): String?
    /** Explicit destructive recovery only; storage enforces ordered reset under its lock. */
    fun resetToSignedOut()
}

enum class MaxAuthOwnershipPhase { UNINITIALIZED, SIGNED_OUT, MIGRATED, ACTIVE, RECOVERY_REQUIRED, RETIREMENT_REQUIRED, BLOCKED }

data class MaxAuthOwnershipView(
    val phase: MaxAuthOwnershipPhase,
    val accountId: Long?,
    val namespace: String?,
    val authGeneration: Long,
    val queueEligible: Boolean,
    val canReconnect: Boolean,
)

/** Synchronized auth/session owner. Queue safety is orthogonal to reconnectable auth identity. */
class MaxAuthOwnership(
    private val backend: MaxAuthOwnershipBackend,
    private val namespaceSupplier: () -> String,
) {
    private var auth: MaxAuthSnapshot = MaxAuthSnapshot.SignedOut
    private var initialized = false
    private var blocked = false
    private var veto = false
    private var runMarker = false
    private var needsRecovery = false
    private var queueArmedThisRun = false
    private var queueConfirmed = false
    private var authGeneration = 0L
    private var nextTicket = 1L
    private val tickets = HashMap<Long, Long>() // ticket -> physical session generation
    private var activePhysicalGeneration: Long? = null
    private var confirmedSession: Long? = null
    private var confirmedProof: Triple<Long, Long, Long>? = null // ticket, physical generation, auth generation

    @Synchronized fun initialize(): MaxAuthOwnershipView {
        check(!initialized) { "Already initialized" }
        try {
            val persisted = backend.readAuth()
            veto = backend.readRetirementVeto()
            runMarker = backend.readRunMarker()
            if (veto) {
                auth = persisted ?: MaxAuthSnapshot.SignedOut
                blocked = false
                initialized = true
                authGeneration++
                return view()
            }
            auth = if (persisted != null) persisted else {
                val legacy = backend.readLegacyToken()
                if (legacy.isNullOrEmpty()) MaxAuthSnapshot.SignedOut else MaxAuthSnapshot.MigratedToken(legacy)
            }
            validateAuth(auth)
            if (persisted == null) backend.writeAuth(auth) // persist even first-run SignedOut before legacy can reappear
            needsRecovery = runMarker
            queueArmedThisRun = false
            queueConfirmed = false
            authGeneration++
            initialized = true
            if (runMarker && auth is MaxAuthSnapshot.Active) needsRecovery = true
            else if (runMarker) blocked = true
            return view()
        } catch (_: Throwable) {
            blocked = true
            initialized = true
            authGeneration++
            return view()
        }
    }

    /** Capture a physical-session generation before starting a login/reconnect exchange. */
    @Synchronized fun beginSession(physicalSessionGeneration: Long): Long {
        ensureInitialized()
        require(physicalSessionGeneration > 0)
        if (activePhysicalGeneration != physicalSessionGeneration) {
            tickets.clear()
            confirmedSession = null
            confirmedProof = null
            activePhysicalGeneration = physicalSessionGeneration
        } else {
            // A newer auth exchange supersedes pending responses on this same socket,
            // but must not erase an already confirmed identity proof.
            tickets.clear()
        }
        return nextTicket++.also { tickets[it] = physicalSessionGeneration }
    }

    @Synchronized fun beginAuthentication(physicalSessionGeneration: Long): Long {
        ensureInitialized()
        require(physicalSessionGeneration > 0)
        tickets.clear()
        confirmedSession = null
        confirmedProof = null
        activePhysicalGeneration = physicalSessionGeneration
        val ticket = nextTicket++
        tickets[ticket] = physicalSessionGeneration
        return ticket
    }

    /** Successful explicit authentication creates a fresh namespace, even for the same account. */
    @Synchronized fun confirmLogin(ticket: Long, physicalSessionGeneration: Long, accountId: Long, token: String): Boolean {
        if (!validTicket(ticket, physicalSessionGeneration) || accountId == 0L || token.isEmpty() || veto || blocked) return false
        if (auth !is MaxAuthSnapshot.SignedOut) return false
        val namespace = try { namespaceSupplier().also { require(it.isNotBlank()) } } catch (_: Throwable) { block(); return false }
        if (!commitAuth(MaxAuthSnapshot.Active(token, accountId, namespace), ticket)) return false
        confirmedSession = physicalSessionGeneration
        confirmedProof = Triple(ticket, physicalSessionGeneration, authGeneration)
        needsRecovery = false
        return true
    }

    /** Migrated tokens have no proven identity/namespace; resolve them after real server identity. */
    @Synchronized fun confirmMigration(ticket: Long, physicalSessionGeneration: Long, accountId: Long, token: String): Boolean {
        if (!validTicket(ticket, physicalSessionGeneration) || accountId == 0L || token.isEmpty() || veto || blocked) return false
        if (auth !is MaxAuthSnapshot.MigratedToken) return false
        val namespace = try { namespaceSupplier().also { require(it.isNotBlank()) } } catch (_: Throwable) { block(); return false }
        if (!commitAuth(MaxAuthSnapshot.Active(token, accountId, namespace), ticket)) return false
        confirmedSession = physicalSessionGeneration
        confirmedProof = Triple(ticket, physicalSessionGeneration, authGeneration)
        needsRecovery = false
        return true
    }

    /** Credentials may reconnect/read while recovery is pending; this does not authorize queue work. */
    @Synchronized fun reconnectCredentials(): MaxAuthSnapshot? {
        ensureInitialized()
        if (blocked || veto) return null
        return when (val current = auth) {
            is MaxAuthSnapshot.Active -> MaxAuthSnapshot.Active(current.token, current.accountId, current.namespace)
            is MaxAuthSnapshot.MigratedToken -> MaxAuthSnapshot.MigratedToken(current.token, current.accountHint)
            else -> null
        }
    }

    /** Confirm a reconnect only for the ticket's physical session and exact stored account. */
    @Synchronized fun confirmReconnect(
        ticket: Long,
        physicalSessionGeneration: Long,
        serverAccountId: Long,
        rotatedToken: String? = null,
    ): Boolean {
        if (!validTicket(ticket, physicalSessionGeneration) || blocked || veto || serverAccountId == 0L) return false
        val active = auth as? MaxAuthSnapshot.Active ?: return false
        if (active.accountId != serverAccountId) {
            block()
            return false
        }
        if (rotatedToken != null && rotatedToken.isEmpty()) return false
        val next = if (rotatedToken == null || rotatedToken == active.token) active else MaxAuthSnapshot.Active(rotatedToken, active.accountId, active.namespace)
        val preserveQueue = queueArmedThisRun && queueConfirmed
        val sameToken = next.token == active.token
        if (!sameToken && !commitAuth(next, ticket, incrementGeneration = false)) return false
        if (sameToken) tickets.remove(ticket)
        confirmedSession = physicalSessionGeneration
        confirmedProof = Triple(ticket, physicalSessionGeneration, authGeneration)
        queueArmedThisRun = preserveQueue
        if (!needsRecovery) queueConfirmed = preserveQueue
        return true
    }

    /** Arm the durable run marker before queue admission; only once per process run. */
    @Synchronized fun armQueue(): Boolean {
        ensureInitialized()
        if (blocked || veto || auth !is MaxAuthSnapshot.Active || needsRecovery || queueArmedThisRun || !hasCurrentConfirmation()) return false
        try { backend.writeRunMarker() } catch (_: Throwable) { block(); return false }
        runMarker = true
        queueArmedThisRun = true
        queueConfirmed = true
        return true
    }

    /** Explicit action after reconnect; permits eligible queued records to resume, never unknown ones. */
    @Synchronized fun confirmRecovery(ticket: Long, physicalSessionGeneration: Long): Boolean {
        if (blocked || veto || !needsRecovery || confirmedSession != physicalSessionGeneration || activePhysicalGeneration != physicalSessionGeneration || confirmedProof?.second != physicalSessionGeneration || confirmedProof?.third != authGeneration || confirmedProof?.first != ticket) return false
        if (auth !is MaxAuthSnapshot.Active) return false
        needsRecovery = false
        queueConfirmed = false
        return armQueue()
    }

    /** Logout immediately invalidates runtime admission; only completeRetirement can permit relogin. */
    @Synchronized fun logout(): Boolean {
        ensureInitialized()
        invalidateRuntime()
        try { backend.writeRetirementVeto(); veto = true } catch (_: Throwable) { veto = true; return false }
        return completeRetirement()
    }

    /** Durable retirement order: SignedOut first, then clear run marker, then veto. */
    @Synchronized fun completeRetirement(): Boolean {
        ensureInitialized()
        invalidateRuntime()
        veto = true
        try {
            backend.resetToSignedOut()
        } catch (_: Throwable) {
            veto = true
            return false
        }
        auth = MaxAuthSnapshot.SignedOut
        veto = false
        runMarker = false
        needsRecovery = false
        queueArmedThisRun = false
        queueConfirmed = false
        blocked = false
        initialized = true
        authGeneration++
        return true
    }

    @Synchronized fun current(): MaxAuthSnapshot { ensureInitialized(); return copyAuth(auth) }
    @Synchronized fun view(): MaxAuthOwnershipView {
        val active = auth as? MaxAuthSnapshot.Active
        val phase = when {
            veto -> MaxAuthOwnershipPhase.RETIREMENT_REQUIRED
            blocked -> if (veto) MaxAuthOwnershipPhase.RETIREMENT_REQUIRED else MaxAuthOwnershipPhase.BLOCKED
            needsRecovery -> MaxAuthOwnershipPhase.RECOVERY_REQUIRED
            auth is MaxAuthSnapshot.Active -> MaxAuthOwnershipPhase.ACTIVE
            auth is MaxAuthSnapshot.MigratedToken -> MaxAuthOwnershipPhase.MIGRATED
            initialized -> MaxAuthOwnershipPhase.SIGNED_OUT
            else -> MaxAuthOwnershipPhase.UNINITIALIZED
        }
        val eligible = initialized && !blocked && !veto && !needsRecovery && queueArmedThisRun && queueConfirmed && auth is MaxAuthSnapshot.Active && hasCurrentConfirmation()
        val canReconnect = initialized && !blocked && !veto && (auth is MaxAuthSnapshot.Active || auth is MaxAuthSnapshot.MigratedToken)
        return MaxAuthOwnershipView(phase, active?.accountId, active?.namespace, authGeneration, eligible, canReconnect)
    }

    @Synchronized fun accepts(ticket: Long, physicalSessionGeneration: Long): Boolean = validTicket(ticket, physicalSessionGeneration) && !blocked && !veto

    private fun commitAuth(next: MaxAuthSnapshot.Active, ticket: Long, incrementGeneration: Boolean = true): Boolean {
        try { backend.writeAuth(next) } catch (_: Throwable) { block(); return false }
        auth = next
        tickets.remove(ticket)
        blocked = false
        if (incrementGeneration) authGeneration++
        return true
    }

    private fun validTicket(ticket: Long, physical: Long): Boolean = ticket > 0 && tickets[ticket] == physical
    private fun hasCurrentConfirmation(): Boolean = confirmedSession != null && confirmedSession == activePhysicalGeneration && confirmedProof?.second == confirmedSession && confirmedProof?.third == authGeneration
    private fun invalidateRuntime() {
        blocked = true
        veto = true
        tickets.clear()
        confirmedSession = null
        confirmedProof = null
        activePhysicalGeneration = null
        queueArmedThisRun = false
        queueConfirmed = false
        authGeneration++
    }
    private fun validateAuth(value: MaxAuthSnapshot) {
        when (value) {
            MaxAuthSnapshot.SignedOut -> Unit
            is MaxAuthSnapshot.MigratedToken -> require(value.token.isNotEmpty())
            is MaxAuthSnapshot.Active -> require(value.accountId != 0L && value.token.isNotEmpty() && value.namespace.isNotBlank())
        }
    }
    private fun block() { blocked = true; authGeneration++ }
    private fun copyAuth(value: MaxAuthSnapshot): MaxAuthSnapshot = when (value) {
        MaxAuthSnapshot.SignedOut -> MaxAuthSnapshot.SignedOut
        is MaxAuthSnapshot.MigratedToken -> MaxAuthSnapshot.MigratedToken(value.token, value.accountHint)
        is MaxAuthSnapshot.Active -> MaxAuthSnapshot.Active(value.token, value.accountId, value.namespace)
    }
    private fun ensureInitialized() { check(initialized) { "Not initialized" } }
}
