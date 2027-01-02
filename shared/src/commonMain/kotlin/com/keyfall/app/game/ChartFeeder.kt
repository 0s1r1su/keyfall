package com.keyfall.app.game

import kotlin.random.Random

/**
 * Abstraction for chart tile spawning across built-in synth and audio-clocked custom tracks.
 */
interface ChartFeeder {
    fun reset()
    fun spawnUpTo(horizon: Float, tiles: MutableList<Tile>, nextTileId: () -> Long)
}

/**
 * Spawns deterministic synth chart tiles (finite tracks & endless balanced batches).
 */
class SynthChartFeeder(
    private var track: Track,
    private val random: Random,
) : ChartFeeder {
    private var synthEvents: List<SynthChartEvent> = emptyList()
    private var synthEventCursor = 0
    private var endlessLaneBalancer = ChartGenerator.LaneBalancer()
    var mirrorLanes: Boolean = false

    private fun mirrorLane(lane: Int): Int {
        val clamped = lane.coerceIn(0, GameEngine.LANE_COUNT - 1)
        return if (mirrorLanes) (GameEngine.LANE_COUNT - 1) - clamped else clamped
    }

    private fun mirrorHoldPath(path: List<HoldNode>): List<HoldNode> =
        if (mirrorLanes && path.isNotEmpty()) {
            path.map { node -> node.copy(lane = mirrorLane(node.lane)) }
        } else {
            path
        }

    fun setTrack(newTrack: Track) {
        track = newTrack
        reset()
    }

    override fun reset() {
        synthEventCursor = 0
        endlessLaneBalancer = ChartGenerator.LaneBalancer()
        synthEvents = generateBatchForCurrentTrack()
    }

    fun spawnStartTile(
        bottomY: Float,
        tiles: MutableList<Tile>,
        nextTileId: () -> Long,
    ): Tile {
        val event = nextSynthEvent()
        val startLane = if (event.lane in 1..2) event.lane else random.nextInt(1, 3)
        val startTile = Tile(
            id = nextTileId(),
            lane = startLane,
            topY = bottomY - GameEngine.BASE_TILE_HEIGHT,
            height = GameEngine.BASE_TILE_HEIGHT,
            midiNote = event.midiNote,
            isLong = false,
            isStartTile = true,
            isChord = false,
            countsTowardProgress = true,
        )
        tiles.add(startTile)
        return startTile
    }

    override fun spawnUpTo(
        horizon: Float,
        tiles: MutableList<Tile>,
        nextTileId: () -> Long,
    ) {
        spawnUpTo(horizon = horizon, tiles = tiles, startBottomY = 0.88f, nextTileId = nextTileId)
    }

    fun spawnUpTo(
        horizon: Float,
        tiles: MutableList<Tile>,
        startBottomY: Float,
        nextTileId: () -> Long,
    ) {
        var highestTopY = if (tiles.isEmpty()) {
            startBottomY
        } else {
            var minTop = Float.POSITIVE_INFINITY
            for (i in tiles.indices) {
                val top = tiles[i].topY
                if (top < minTop) minTop = top
            }
            minTop
        }
        while (highestTopY > horizon) {
            val spawned = spawnNextTile(bottomY = highestTopY, tiles = tiles, nextTileId = nextTileId)
            highestTopY = spawned.topY
        }
    }

    private fun spawnNextTile(
        bottomY: Float,
        tiles: MutableList<Tile>,
        nextTileId: () -> Long,
    ): Tile {
        val event = nextSynthEvent()
        val actualBottomY = bottomY - event.preGapY
        val tile = Tile(
            id = nextTileId(),
            lane = mirrorLane(event.lane),
            topY = actualBottomY - event.height,
            height = event.height,
            midiNote = event.midiNote,
            isLong = event.isLong,
            isStartTile = false,
            isChord = event.isChord,
            holdPath = if (event.isLong) mirrorHoldPath(event.holdPath) else emptyList(),
            countsTowardProgress = event.countsTowardMelodyProgress,
            isGold = event.isGold,
        )
        tiles.add(tile)

        if (event.isChord && !event.isLong && event.chordLane in 0 until GameEngine.LANE_COUNT) {
            tiles.add(
                Tile(
                    id = nextTileId(),
                    lane = mirrorLane(event.chordLane),
                    topY = actualBottomY - event.height,
                    height = event.height,
                    midiNote = event.chordMidiNote,
                    isLong = false,
                    isStartTile = false,
                    isChord = true,
                    countsTowardProgress = false,
                )
            )
        }

        if (event.isLong && event.accompanimentTaps.isNotEmpty()) {
            for (acc in event.accompanimentTaps) {
                val accCenterY = actualBottomY - acc.offsetFractionFromBottom * event.height
                val accTopY = (accCenterY - acc.height * 0.5f)
                    .coerceIn(actualBottomY - event.height, actualBottomY - acc.height)
                tiles.add(
                    Tile(
                        id = nextTileId(),
                        lane = mirrorLane(acc.lane),
                        topY = accTopY,
                        height = acc.height,
                        midiNote = acc.midiNote,
                        isLong = false,
                        isStartTile = false,
                        isChord = false,
                        countsTowardProgress = false,
                    )
                )
            }
        }

        return tile
    }

    private fun nextSynthEvent(): SynthChartEvent {
        if (synthEvents.isEmpty() || synthEventCursor >= synthEvents.size) {
            synthEvents = generateBatchForCurrentTrack()
            synthEventCursor = 0
        }
        return if (synthEvents.isNotEmpty()) {
            synthEvents[synthEventCursor++]
        } else {
            SynthChartEvent(
                index = 0,
                midiNote = 60,
                lane = random.nextInt(GameEngine.LANE_COUNT),
                height = GameEngine.BASE_TILE_HEIGHT,
                isLong = false,
            )
        }
    }

    private fun generateBatchForCurrentTrack(): List<SynthChartEvent> {
        return if (track.isEndless) {
            generateBalancedEndlessBatch(count = GameEngine.ENDLESS_NOTES_PER_LAP)
        } else {
            ChartGenerator.generateSynthChart(track, seed = track.id.hashCode().toLong())
        }
    }

    private fun generateBalancedEndlessBatch(count: Int): List<SynthChartEvent> {
        val baseEvents = ChartGenerator.generateSynthChart(track, seed = random.nextLong())
        if (baseEvents.isEmpty()) return emptyList()
        var prevChordLanes: Set<Int> = emptySet()
        return baseEvents.take(count).map { ev ->
            val forbidden = prevChordLanes
            val preGapY = if (prevChordLanes.isNotEmpty()) {
                maxOf(ev.preGapY, GameEngine.BASE_TILE_HEIGHT * 0.65f)
            } else {
                ev.preGapY
            }
            if (ev.isLong && ev.accompanimentTaps.isNotEmpty()) {
                val tapsOnLeft = endlessLaneBalancer.preferLeftHalfFor(ev.accompanimentTaps.size)
                val holdHalf = if (tapsOnLeft) setOf(2, 3) else setOf(0, 1)
                val holdLane = endlessLaneBalancer.pickLane(
                    preferredLane = ev.lane,
                    forbiddenLanes = ((0 until GameEngine.LANE_COUNT).toSet() - holdHalf) + forbidden,
                )
                val remappedPath = if (ev.holdPath.size >= 2) {
                    ev.holdPath.mapIndexed { idx, node ->
                        val l = if (idx == 0) {
                            holdLane
                        } else {
                            val minL = if (holdLane < 2) 0 else 2
                            val maxL = if (holdLane < 2) 1 else 3
                            node.lane.coerceIn(minL, maxL)
                        }
                        HoldNode(node.progress, l)
                    }
                } else {
                    emptyList()
                }
                val remappedTaps = ev.accompanimentTaps.map { tap ->
                    val tapLane = endlessLaneBalancer.pickLane(
                        preferredLane = tap.lane,
                        forbiddenLanes = holdHalf,
                    )
                    tap.copy(lane = tapLane)
                }
                prevChordLanes = emptySet()
                ev.copy(
                    lane = holdLane,
                    holdPath = remappedPath,
                    preGapY = preGapY,
                    accompanimentTaps = remappedTaps,
                )
            } else if (ev.isChord && ev.chordLane in 0 until GameEngine.LANE_COUNT) {
                val primaryLane = endlessLaneBalancer.pickLane(
                    preferredLane = ev.lane,
                    forbiddenLanes = forbidden,
                )
                val sameHalf = if (primaryLane < 2) setOf(0, 1) else setOf(2, 3)
                val secondLane = endlessLaneBalancer.pickLane(
                    preferredLane = ev.chordLane,
                    forbiddenLanes = sameHalf,
                    allowRepeat = true,
                )
                prevChordLanes = setOf(primaryLane, secondLane)
                ev.copy(
                    lane = primaryLane,
                    chordLane = secondLane,
                    preGapY = preGapY,
                )
            } else {
                val lane = endlessLaneBalancer.pickLane(
                    preferredLane = ev.lane,
                    forbiddenLanes = forbidden,
                )
                val remappedPath = if (ev.isLong && ev.holdPath.size >= 2) {
                    ev.holdPath.mapIndexed { idx, node ->
                        HoldNode(node.progress, if (idx == 0) lane else node.lane)
                    }
                } else {
                    ev.holdPath
                }
                prevChordLanes = emptySet()
                ev.copy(
                    lane = lane,
                    holdPath = remappedPath,
                    preGapY = preGapY,
                )
            }
        }
    }
}

/**
 * Spawns audio-clock-synced beat tiles for custom audio tracks.
 */
class AudioChartFeeder(
    private var track: Track,
) : ChartFeeder {
    private var nextTimedBeatIndex = 0
    var mirrorLanes: Boolean = false

    private fun mirrorLane(lane: Int): Int {
        val clamped = lane.coerceIn(0, GameEngine.LANE_COUNT - 1)
        return if (mirrorLanes) (GameEngine.LANE_COUNT - 1) - clamped else clamped
    }

    private fun mirrorHoldPath(path: List<HoldNode>): List<HoldNode> =
        if (mirrorLanes && path.isNotEmpty()) {
            path.map { node -> node.copy(lane = mirrorLane(node.lane)) }
        } else {
            path
        }

    fun setTrack(newTrack: Track) {
        track = newTrack
        nextTimedBeatIndex = 0
    }

    override fun reset() {
        nextTimedBeatIndex = 0
    }

    fun computeAudioLeadInSec(
        audioOffsetMs: Int,
        firstBeatTimeSec: Float = 0f,
        highwaySpeed: Float = track.baseSpeed,
    ): Float {
        val visualSpeed = highwaySpeed.coerceAtLeast(0.4f)
        val offsetSec = audioOffsetMs / 1000f
        val standardLead = -((GameEngine.HIT_ZONE_Y / visualSpeed) + 0.25f)
        val topEntryForFirstBeat = firstBeatTimeSec + offsetSec - ((GameEngine.HIT_ZONE_Y + 0.08f) / visualSpeed)
        return minOf(standardLead, topEntryForFirstBeat)
    }

    fun spawnStartTile(
        startLane: Int,
        tiles: MutableList<Tile>,
        nextTileId: () -> Long,
    ): Tile {
        val startTile = Tile(
            id = nextTileId(),
            lane = startLane,
            topY = 0.88f - GameEngine.BASE_TILE_HEIGHT,
            height = GameEngine.BASE_TILE_HEIGHT,
            midiNote = 60,
            isLong = false,
            isStartTile = true,
            countsTowardProgress = false,
        )
        tiles.add(startTile)
        return startTile
    }

    fun spawnForClock(
        effectiveClockSec: Float,
        highwaySpeed: Float = track.baseSpeed,
        tiles: MutableList<Tile>,
        nextTileId: () -> Long,
    ) {
        val lookahead = maxOf(
            GameEngine.AUDIO_LOOKAHEAD_SEC,
            1.5f / highwaySpeed.coerceAtLeast(0.3f),
        )
        spawnAtClockHorizon(
            effectiveClockSec = effectiveClockSec,
            horizon = effectiveClockSec + lookahead,
            highwaySpeed = highwaySpeed,
            tiles = tiles,
            nextTileId = nextTileId,
        )
    }

    override fun spawnUpTo(
        horizon: Float,
        tiles: MutableList<Tile>,
        nextTileId: () -> Long,
    ) {
        spawnAtClockHorizon(
            effectiveClockSec = horizon - GameEngine.AUDIO_LOOKAHEAD_SEC,
            horizon = horizon,
            highwaySpeed = track.baseSpeed,
            tiles = tiles,
            nextTileId = nextTileId,
        )
    }

    private fun spawnAtClockHorizon(
        effectiveClockSec: Float,
        horizon: Float,
        highwaySpeed: Float,
        tiles: MutableList<Tile>,
        nextTileId: () -> Long,
    ) {
        val beats = track.timedNotes
        val visualSpeed = highwaySpeed.coerceAtLeast(0.4f)

        while (nextTimedBeatIndex < beats.size && beats[nextTimedBeatIndex].timeSec <= horizon) {
            val note = beats[nextTimedBeatIndex++]
            val height = if (note.isLong) {
                (note.durationSec * visualSpeed).coerceIn(
                    GameEngine.BASE_TILE_HEIGHT * 1.35f,
                    GameEngine.BASE_TILE_HEIGHT * 5.0f,
                )
            } else {
                GameEngine.BASE_TILE_HEIGHT
            }
            val bottomY = GameEngine.HIT_ZONE_Y - (note.timeSec - effectiveClockSec) * visualSpeed
            val primaryLane = mirrorLane(note.lane)
            val countsPrimary = !note.isAccompaniment

            if (note.isChord && !note.isLong && note.chordLane in 0 until GameEngine.LANE_COUNT) {
                tiles.add(
                    Tile(
                        id = nextTileId(),
                        lane = primaryLane,
                        topY = bottomY - height,
                        height = height,
                        midiNote = 60,
                        isLong = false,
                        isChord = true,
                        beatTimeSec = note.timeSec,
                        beatDurationSec = 0f,
                        countsTowardProgress = countsPrimary,
                        isGold = note.isGold,
                    )
                )
                tiles.add(
                    Tile(
                        id = nextTileId(),
                        lane = mirrorLane(note.chordLane),
                        topY = bottomY - height,
                        height = height,
                        midiNote = 67,
                        isLong = false,
                        isChord = true,
                        beatTimeSec = note.timeSec,
                        beatDurationSec = 0f,
                        countsTowardProgress = false,
                    )
                )
            } else {
                tiles.add(
                    Tile(
                        id = nextTileId(),
                        lane = primaryLane,
                        topY = bottomY - height,
                        height = height,
                        midiNote = 60,
                        isLong = note.isLong,
                        isStartTile = false,
                        isChord = false,
                        beatTimeSec = note.timeSec,
                        beatDurationSec = if (note.isLong) note.durationSec else 0f,
                        holdPath = if (note.isLong) mirrorHoldPath(note.holdPath) else emptyList(),
                        countsTowardProgress = countsPrimary,
                        isGold = note.isGold && !note.isAccompaniment,
                    )
                )
            }
        }
    }
}
