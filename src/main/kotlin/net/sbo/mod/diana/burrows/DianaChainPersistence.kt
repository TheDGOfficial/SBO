package net.sbo.mod.diana.burrows

import net.sbo.mod.diana.guesses.ArrowGuessBurrow
import net.sbo.mod.diana.guesses.GuessEntry
import net.sbo.mod.settings.categories.Burrows
import net.sbo.mod.utils.HypixelModApi
import net.sbo.mod.utils.data.DataManager
import net.sbo.mod.utils.data.ProfileData
import net.sbo.mod.utils.data.SkyBlockProfile
import net.sbo.mod.utils.game.TabList
import net.sbo.mod.utils.game.World
import net.sbo.mod.utils.math.SboVec
import net.sbo.mod.utils.waypoint.Waypoint
import net.sbo.mod.utils.waypoint.WaypointManager
import org.slf4j.LoggerFactory
import java.util.concurrent.Future

/** The local restart snapshot. The diagnostic and waypoint trackers each restore their own evidence. */
internal object DianaChainPersistence {
    val waypointTypes = listOf("burrow", "guess", "arrow", "subGuess")
    private const val VERSION = 1
    private val logger = LoggerFactory.getLogger("sbo")

    internal data class SavedWaypoint(
        val type: String,
        val text: String,
        val pos: SboVec,
        val timesDug: Int,
        val confirmedByParticles: Boolean,
        val owners: Set<Int>,
        val observationExpiry: Long
    )

    internal data class SavedArrow(val candidates: List<SboVec>, val owner: Int?, val observationExpiry: Long)

    internal data class Snapshot(
        val version: Int,
        val started: StartedChainTracker.Snapshot,
        val waypointChains: ChainTracker.Snapshot,
        val waypoints: List<SavedWaypoint>,
        val arrows: List<SavedArrow>
    )

    internal data class Scope(val account: String, val profile: String, val alpha: Boolean) {
        val fileName get() = "diana-active-chains/${if (alpha) "alpha" else "main"}/$profile.json"
    }

    private val session = Session(
        read = { DataManager.readDianaChains(it.account, it.fileName, Snapshot::class.java) },
        write = { scope, snapshot -> DataManager.writeDianaChains(scope.account, scope.fileName, snapshot) }
    )
    private var warnedMissingProfile = false

    fun onProfile() {
        connect()
    }

    fun tick() {
        connect()
        save()
    }

    internal fun fallbackProfile(current: String, names: Map<String, String>, tab: String?): String? {
        val name = tab?.substringBefore(' ')?.takeIf { it.isNotEmpty() }
        if (name != null && names.isNotEmpty()) {
            // Never assume the last profile when the tab list identifies a different one.
            return names.entries.singleOrNull { it.value == name }?.key
        }
        return current.takeUnless { it == ProfileData.UNASSIGNED || it.isBlank() }
    }

    private fun connect() {
        if (!HypixelModApi.isOnHypixel) return
        val confirmed = SkyBlockProfile.id
        if (confirmed == null && !HypixelModApi.isOnSkyblock && !World.isInSkyblock()) return
        val profile = confirmed ?: fallbackProfile(ProfileData.current, DataManager.sboData.profileNames, TabList.findInfo("Profile: "))
        if (profile == null) {
            session.suspendIfActive()
            if (!warnedMissingProfile) logger.warn("Diana chains are waiting for a SkyBlock profile before saving or restoring")
            warnedMissingProfile = true
            return
        }
        warnedMissingProfile = false
        session.join(Scope(DataManager.dataDir, profile, HypixelModApi.isAlpha), fallback = confirmed == null)
    }

    fun disconnect() {
        warnedMissingProfile = false
        session.disconnect()
    }

    fun switchAccount() {
        disconnect()
        session.forget()
    }

    fun save() = session.save()

    /** Only the live scope writes to disk. A disconnected snapshot survives a failed write or a quick reconnect. */
    internal class Session(
        private val read: (Scope) -> Snapshot?,
        private val write: (Scope, Snapshot) -> Future<Boolean>
    ) {
        private var scope: Scope? = null
        private var suspended: Pair<Scope, Snapshot>? = null
        private var lastSnapshot: Snapshot? = null
        private var lastWrite: Future<Boolean>? = null
        private var newerVersion = false
        private var clock = DianaChainClock()

        fun join(next: Scope, fallback: Boolean = false, now: DianaChainClock? = null) {
            if (scope == next) return
            if (scope != null) disconnect()
            val cached = suspended?.takeIf { it.first == next }?.second
            forget()
            scope = next
            clock = now ?: DianaChainClock()
            if (fallback) logger.info("Using saved SkyBlock profile information for Diana chains (no profile ID received)")
            val saved = cached ?: read(next) ?: return
            if (saved.version != VERSION) {
                newerVersion = saved.version > VERSION
                logger.warn("Unsupported Diana chain snapshot version ${saved.version}")
                return
            }
            try {
                restore(saved, clock)
                logger.info("Restored Diana chains from ${if (cached != null) "memory" else "disk"}")
            } catch (e: RuntimeException) {
                logger.warn("Could not restore the saved Diana chains", e)
                BurrowDetector.clearChainState()
            }
        }

        fun suspendIfActive() {
            if (scope != null) disconnect()
        }

        fun disconnect() {
            val location = scope
            if (location != null) {
                save()
                suspended = lastSnapshot?.let { location to it }
            }
            scope = null
            lastSnapshot = null
            lastWrite = null
            newerVersion = false
            BurrowDetector.clearChainState()
        }

        fun forget() {
            suspended = null
        }

        fun save() {
            val location = scope ?: return
            if (newerVersion) return
            val snapshot = capture(clock)
            val previous = lastWrite
            if (snapshot == lastSnapshot && previous != null &&
                (!previous.isDone || runCatching { previous.get() }.getOrDefault(false))) return
            lastSnapshot = snapshot
            lastWrite = write(location, snapshot)
        }
    }

    internal fun capture(clock: DianaChainClock, now: Long = System.nanoTime()): Snapshot {
        val started = BurrowDetector.startedChains
        started.estimate(now)
        ChainTracker.expire(now)
        val waypoints = waypointTypes.flatMap { type ->
            WaypointManager.getWaypointsOfType(type).mapNotNull { waypoint ->
                val deadline = waypoint.observationDeadline()
                if (waypoint.dianaChainIds.isEmpty() && now - deadline >= 0) return@mapNotNull null
                SavedWaypoint(type, waypoint.text, waypoint.pos, waypoint.timesDug,
                    type == "burrow" && BurrowDetector.isParticleConfirmed(waypoint.pos),
                    waypoint.dianaChainIds, clock.save(deadline))
            }
        }
        val arrows = ArrowGuessBurrow.allGuesses.mapNotNull { arrow ->
            if (arrow.chainId == null && now - arrow.observationDeadline >= 0) return@mapNotNull null
            SavedArrow(arrow.getVisibleChain().toList(), arrow.chainId, clock.save(arrow.observationDeadline))
        }
        return Snapshot(VERSION, started.snapshot(clock), ChainTracker.snapshot(clock), waypoints, arrows)
    }

    internal fun restore(saved: Snapshot, clock: DianaChainClock) {
        BurrowDetector.clearChainState()
        BurrowDetector.startedChains.restore(saved.started, clock)
        ChainTracker.restore(saved.waypointChains, clock)

        for (entry in saved.waypoints) {
            if (entry.type !in waypointTypes || WaypointManager.getWaypointAt(entry.pos, entry.type) != null) continue
            val owners = entry.owners.filterTo(mutableSetOf(), ChainTracker::isActive)
            if (entry.owners.isNotEmpty() && owners.isEmpty()) continue
            val deadline = clock.restore(entry.observationExpiry)
            if (owners.isEmpty() && deadline == null) continue
            val pos = entry.pos
            val type = entry.type
            val text = if (type == "subGuess") {
                if (Burrows.showTextOnSubGuess) "Possible" else ""
            } else entry.text
            val waypoint = Waypoint(text, pos.x, pos.y, pos.z, type)
            waypoint.dianaChainIds = owners
            waypoint.dianaObservationDeadline = deadline
            waypoint.timesDug = entry.timesDug
            WaypointManager.addWaypoint(waypoint, playSound = false)
            if (type == "burrow") BurrowDetector.restoreBurrow(waypoint, entry.confirmedByParticles)
        }

        for (entry in saved.arrows) {
            val first = entry.candidates.firstOrNull() ?: continue
            if (entry.owner != null && !ChainTracker.isActive(entry.owner)) continue
            val deadline = clock.restore(entry.observationExpiry)
            if (entry.owner == null && deadline == null) continue
            val marker = WaypointManager.getWaypointAt(first, "arrow") ?: continue
            val candidates = listOf(first) + entry.candidates.drop(1).filter {
                WaypointManager.getWaypointAt(it, "subGuess") != null
            }
            ArrowGuessBurrow.allGuesses.add(GuessEntry(candidates.toMutableList(), entry.owner,
                deadline ?: marker.creationNs))
        }
    }
}
