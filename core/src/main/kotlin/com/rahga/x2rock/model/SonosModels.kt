package com.rahga.x2rock.model

import com.google.gson.annotations.SerializedName

data class Group(
    val id: String,
    val name: String,
    val coordinatorId: String,
    val playerIds: List<String>,
    /**
     * Nullable because the wire really does omit it: a `groups:1` *subscribe event* carries
     * no `playbackState`, though the `getGroups` *reply* does. Declaring it non-null let
     * Gson write null straight past the Kotlin type and crash the first recomposition after
     * a group formed. `SonosHousehold` fills it in, so consumers normally see a value.
     */
    val playbackState: String? = null
)

data class Player(
    val id: String,
    val name: String,
    /**
     * What this speaker can do, e.g. `PLAYBACK`, `AIRPLAY`, `HT_PLAYBACK`. The last is how
     * a soundbar is told apart from a speaker — a room has a TV input to offer when any of
     * its members reports it, which need not be the one coordinating the group.
     */
    val capabilities: List<String> = emptyList(),
    /**
     * `wss://<ip>:1443/websocket/api`, and so the only place a player's address is reported.
     */
    val websocketUrl: String? = null,
    /**
     * Every speaker this player answers for: itself, then whatever is bonded to it — a stereo
     * pair's second speaker, a Sub, surrounds. Those are never players of their own while bonded,
     * so this is the only place their ids appear in the topology. Nullable, as Gson leaves it
     * when a payload has none.
     */
    val deviceIds: List<String>? = null,
)

data class GroupsResponse(
    val groups: List<Group>,
    val players: List<Player>
)

data class TrackArtist(val name: String?)
data class TrackAlbum(val name: String?)

/**
 * How Sonos names a piece of a service's catalogue: which service, which of the household's
 * accounts on it, and the item itself. Present on a queued track from a real service (a
 * Custom/Artist-Radio track, a Plex library item); **absent, field and all, on a Live
 * broadcast's track** — there is nothing dynamic to report about a song with no per-listener
 * identity, only the station container has one. This is what a rating button gates on.
 */
data class MusicObjectId(
    val objectId: String,
    val serviceId: String? = null,
    val accountId: String? = null,
) {
    /**
     * A player reports `objectId: "-1"` for a container it has nothing to say about. Verified
     * against a real household: a Live station's track carries no `id` at all (so this class
     * is simply absent), while a Custom Station track carries a real one — the two cases this
     * exists to tell apart.
     */
    val isReal: Boolean get() = objectId.isNotEmpty() && objectId != "-1"
}

data class Track(
    val name: String?,
    val artist: TrackArtist?,
    val album: TrackAlbum?,
    val imageUrl: String?,
    val durationMillis: Long = 0,
    /** Alternate art for the same track; `imageUrl` is the one to prefer. */
    val images: List<SonosImage> = emptyList(),
    /** See [MusicObjectId] — what `rateItem` needs, and absent wherever it cannot be sent. */
    val id: MusicObjectId? = null,
    /** The service this track is playing from, as the player names it: `Deezer`, `Plex`. */
    val service: ServiceRef? = null,
    /** How it is being delivered, where the player says: see [TrackQuality]. */
    val quality: TrackQuality? = null,
)

/**
 * How a track is delivered, as `playbackMetadata:1` puts it on `track.quality` (`trackQuality`).
 * Captured three ways: **empty** on a Plex album (the object and no fields), **lossy 16-bit 24 kHz**
 * on an iHeartRadio station, **lossless 16-bit 44.1 kHz** on Apple Music (Media Room, 2026-11-05,
 * `event.losslessMetadataStatus.json`), **lossy 16-bit 44.1 kHz** on Spotify Connect cast from the
 * Spotify app (the same day, `event.spotifyMetadataStatus.json`). `immersive` has only ever been seen false. Asked for by a
 * tester (issue #2), who plays from Spotify Connect.
 */
data class TrackQuality(
    val bitDepth: Int? = null,
    /** In Hz: 44100. */
    val sampleRate: Int? = null,
    val lossless: Boolean? = null,
    val immersive: Boolean? = null,
) {
    /**
     * "Lossless · 16-bit · 44.1 kHz", "Compressed · 24 kHz", or null where the player said nothing
     * of it. A lossy stream's bit depth is its decoder's, not the music's, so it is not named. An
     * immersive track is said in the field's own word, "Immersive": none has been seen, and the
     * format it stands for (Dolby Atmos, presumably) is not named in the reply.
     */
    fun summary(): String? {
        val kind = when (lossless) {
            true -> "Lossless"
            false -> "Compressed"
            null -> null
        }
        val depth = bitDepth?.takeIf { lossless == true && it > 0 }?.let { "$it-bit" }
        val rate = sampleRate?.takeIf { it > 0 }?.let {
            java.math.BigDecimal(it).movePointLeft(3).stripTrailingZeros().toPlainString() + " kHz"
        }
        val parts = listOfNotNull("Immersive".takeIf { immersive == true }, kind, depth, rate)
        return if (kind == null && immersive != true) null else parts.joinToString(" · ")
    }
}

/**
 * A music service as a track or container names it, `{"name": "Plex", "id": "212"}` in every
 * captured `playbackMetadata` event. Its `images` came empty in every capture, so they are not read.
 */
data class ServiceRef(val name: String? = null, val id: String? = null)
data class CurrentItem(val track: Track?)
data class SonosImage(val url: String? = null)

/**
 * What a soundbar is receiving over HDMI, which is not what the source claims to send: a TV
 * that has quietly dropped to stereo still reports its codec with two channels and no LFE.
 */
data class HomeTheaterFormat(
    val numGroundChannels: Int = 0,
    /**
     * The player spells this `numLFEChannels`. That is not the casing a camelCase
     * convention derives from the field name, so it has to be named exactly.
     */
    @SerializedName("numLFEChannels") val numLfeChannels: Int = 0,
    val numHeightChannels: Int = 0,
    /** The codec: `Dolby Digital`, `PCM`, `Silence`, `No Signal`. */
    val streamDescription: String? = null,
) {
    /** The layout as people write it: `2.0`, `5.1`, `5.1.2`. */
    val channels: String
        get() = "$numGroundChannels.$numLfeChannels" +
            if (numHeightChannels > 0) ".$numHeightChannels" else ""

    /** True when nothing is arriving at all — the television off, or between sources. */
    val isSilent: Boolean
        get() = numGroundChannels == 0 && numLfeChannels == 0 && numHeightChannels == 0

    /**
     * Codec and layout together — the pair that shows a source has fallen back, "Dolby
     * Digital 2.0" rather than "Dolby Digital 5.1".
     *
     * With the television off a player reports `No Signal` and no channels at all, and
     * "No Signal 0.0" reads worse than "No Signal", so a silent input names only its codec.
     */
    fun summary(): String {
        val codec = streamDescription?.takeIf { it.isNotEmpty() }
        return when {
            codec != null && isSilent -> codec
            codec != null -> "$codec $channels"
            isSilent -> ""
            else -> channels
        }
    }
}

/**
 * The two soundbar settings the Sonos app puts on its TV screen: Night Sound and Speech
 * Enhancement.
 *
 * `playerVolume:1` does not carry them and no event announces them, so they are read from
 * `settings:1 getPlayerSettings` and nowhere else. Read-only over the Control API — writing
 * answers `ERROR_NO_PERMISSION` and goes over UPnP instead; see `Upnp.setEqValue`.
 *
 * The block is present on every player and inert on anything without an HDMI socket, so it
 * is worth reading only for a soundbar.
 */
data class HomeTheaterOptions(
    val nightMode: Boolean = false,
    val enhanceDialog: Boolean = false,
    /**
     * The strength behind [enhanceDialog], which the Sonos app itself shows only as on or
     * off.
     *
     * Read and reported, but not written back. `DialogLevel` is documented as 1-4 on devices
     * that grade it, and on newer ones the on/off half moves to a separate
     * `SpeechEnhanceEnabled`; a Beam does neither, reading level 1 while enhancement is on,
     * which is why 0/1 is the right write *for this hardware* and the toggle is honest here.
     * Widening it would need a device that grades the level, which is not one we have — so
     * the field is kept visible rather than acted on. See `x2rock`'s `docs/architecture.md`,
     * `DialogLevel` section, which is the more careful statement of this.
     */
    val enhanceDialogLevel: Int = 0,
)

/**
 * `settings:1 getPlayerSettings` — player-scoped, and answered without an account, unlike
 * `getSettings`, which wants a `userId` this account-less model has no way to supply.
 *
 * Read here: the home-theatre block, the tone and the volume limit. The object carries more
 * (room name, volume mode, spatial audio) that nothing here has a use for.
 */
data class PlayerSettings(
    val homeTheater: HomeTheaterOptions? = null,
    val eq: EqSettings? = null,
    /**
     * The speaker's volume limit, 0.0–1.0 — the Sonos app's Volume Limit; absent is none. **It
     * scales, it does not clamp**: the level keeps 0–100 and reads back as set, and the speaker
     * plays it scaled, so under 0.5 a level of 100 sounds as 50 did (x2rock). **Read only here**:
     * `setPlayerSettings` with it is refused `ERROR_NO_PERMISSION` to this unsigned connection
     * (Kitchen, from the emulator, 2026-10-10), where x2rock — signed in — sets it.
     */
    val volumeScalingFactor: Double? = null,
)

/**
 * A speaker's tone, as `settings:1 getPlayerSettings` reads it. Read-only there — a write is
 * `ERROR_NO_PERMISSION` — so writes go over UPnP RenderingControl. Per speaker, not per group;
 * bonded members follow the visible player.
 */
data class EqSettings(val bass: Int = 0, val treble: Int = 0, val loudness: Boolean = false)

/**
 * A room's Sub and surrounds as the Sonos app's Sub audio and Surround audio set them: on or off,
 * and a level of −15..15 ([com.rahga.x2rock.lan.Upnp.SATELLITE_RANGE]). Each is `null` where the
 * room has no such speaker, or it would not say.
 */
data class Satellites(
    val subOn: Boolean? = null,
    val subLevel: Int? = null,
    val surroundsOn: Boolean? = null,
    /** While the room plays its TV. */
    val tvLevel: Int? = null,
    /** While it plays music. */
    val musicLevel: Int? = null,
)

/** TruePlay, from RenderingControl's room calibration. Only read, and turned off or on. */
data class TruePlay(val enabled: Boolean, val available: Boolean)

data class ContainerMetadata(
    val name: String? = null,
    /** e.g. `album`, `station`, `linein.homeTheater.hdmi`. */
    val type: String? = null,
    val imageUrl: String? = null,
    /** Alternate art for the same container; `imageUrl` is the one to prefer. */
    val images: List<SonosImage> = emptyList(),
    /** Present only while a soundbar is on its TV input — its presence *is* the signal. */
    val htInputFormat: HomeTheaterFormat? = null,
    /** The container's service — what a station is played from, whose track names none. */
    val service: ServiceRef? = null,
)
/**
 * A `playback:1` event saying the room could not play something, rather than what state it is
 * in. Same namespace as a status, told apart only by its type: read as a status, every field
 * is absent and it vanishes as "nothing changed" — x2rock lost them exactly that way.
 *
 * Every field is optional because the player treats them so. Captured off a One SL playing a
 * URL that does not resolve: `errorCode` and `reason`, `serviceId: -1`, and no track at all.
 * x2rock's capture of an expired stream carried `trackName` and `itemId`, and a second error
 * three seconds later carried no `itemId`.
 *
 * A queue from a lapsed Saavn subscription (office One SL, 2026-10-23): one error per track as the
 * player walked the queue by itself, each naming the service, the track and the `queueVersion`
 * (`ERROR_LOST_CONNECTION`), then a last one naming neither (`ERROR_NO_PLAYABLE_CONTENT`,
 * `serviceId: -1`) as it gave up. See [givingUpOn].
 */
data class PlaybackError(
    val errorCode: String? = null,
    val reason: String? = null,
    val trackName: String? = null,
    val serviceName: String? = null,
    val queueVersion: String? = null,
) {
    /** What to tell someone holding a remote: the reason in words, and the track or service if named. */
    fun describe(): String {
        val code = reason ?: errorCode
        val why = when (code) {
            "ERROR_CANT_REACH_SERVER" -> "couldn't reach its server"
            "ERROR_NO_PLAYABLE_CONTENT", "ERROR_PLAYBACK_NO_PLAYABLE_CONTENT" -> "found nothing it could play"
            LOST_CONNECTION -> "lost the connection"
            null -> "failed"
            else -> code.removePrefix("ERROR_").lowercase().replace('_', ' ')
        }
        val from = serviceName?.takeUnless { it.isBlank() }?.let { " from $it" } ?: ""
        if (trackName.isNullOrBlank() && from.isNotEmpty() && code == LOST_CONNECTION) return "Couldn't play$from: it $LOST_OR_LAPSED"
        return when {
            !trackName.isNullOrBlank() -> "Couldn't play $trackName$from: $why"
            from.isNotEmpty() -> "Couldn't play$from: $why"
            else -> "Couldn't play this: $why"
        }
    }

    /** Why a press that named its own item came to nothing, where the error names the service; else null. */
    fun serviceFailure(): String? = serviceName?.takeUnless { it.isBlank() }?.let { service ->
        if ((reason ?: errorCode) == LOST_CONNECTION) "$service $LOST_OR_LAPSED" else "$service wouldn't play it"
    }

    /**
     * What the room says as the player walks a queue it cannot play. Each error names its track, and
     * a second track failing means it is not about the track; the last may name neither service nor
     * track, and would bury the ones that did. Either way, one from the same queue version keeps the
     * service and drops the track.
     */
    fun givingUpOn(standing: PlaybackError?): PlaybackError {
        if (standing?.serviceName == null || queueVersion == null || queueVersion != standing.queueVersion) return this
        return when {
            serviceName == null && trackName.isNullOrBlank() -> standing.copy(trackName = null)
            serviceName == standing.serviceName && trackName != standing.trackName -> copy(trackName = null)
            else -> this
        }
    }

    private companion object {
        const val LOST_CONNECTION = "ERROR_LOST_CONNECTION"

        /** All a player says of a lapsed Saavn account and a cancelled TIDAL one is that it lost the connection. */
        const val LOST_OR_LAPSED = "lost the connection, or its account has lapsed"
    }
}

/**
 * What the *source* permits, which is not a property of the speaker: a queue of tracks allows
 * skip, seek and shuffle, while a live stream refuses all three — and refuses pause too,
 * offering only stop. Verified on hardware: pausing an internet radio stream leaves the room
 * IDLE rather than PAUSED, so `canPause: false` is a statement of fact and not a hint.
 *
 * Defaults are permissive so that a payload without the block leaves every control drawn,
 * which is what the app did before it read this at all.
 */
data class PlaybackActions(
    val canPlay: Boolean = true,
    val canPause: Boolean = true,
    val canStop: Boolean = false,
    val canSkip: Boolean = true,
    val canSkipToPrevious: Boolean = true,
    val canSeek: Boolean = true,
    val canRepeat: Boolean = true,
    val canShuffle: Boolean = true,
    val canCrossfade: Boolean = true,
) {
    /**
     * Whether a Prev control belongs on screen. Not [canSkipToPrevious] alone: the player says
     * false wherever there is no previous *item* — on a queue's first track, and with shuffle
     * on always, since a shuffled queue is renumbered so the current track is item 1 (seen on
     * the office One SL, 2026-10-05). The Sonos app still draws Prev there, as "back to the
     * start of this track", which needs only a seek.
     */
    val canGoBack: Boolean get() = canSkipToPrevious || canSeek
}

data class PlaybackMetadata(
    val currentItem: CurrentItem? = null,
    /**
     * What plays after [currentItem], when the player knows: a queue names it, a station does
     * not (neither captured station carries the field at all).
     */
    val nextItem: CurrentItem? = null,
    val container: ContainerMetadata? = null,
    /**
     * What the station says is on right now — and the only now-playing a service-less stream
     * has. A stream loaded by URL carries no `currentItem` and no track object at all, so
     * without this a room playing internet radio can say nothing but its own state.
     *
     * Deliberately left whole. "Artist - Title" is an Icecast convention rather than a
     * format — stations put a show name, a slogan, or nothing in the same field — so
     * splitting it on a hyphen would invent an artist wherever the guess happened to fit.
     */
    val streamInfo: String? = null,
)

data class GroupVolume(
    val volume: Int,
    val muted: Boolean,
    val fixed: Boolean
)

/**
 * The group that is the same room as one that had [coordinatorId] and [playerIds], after a
 * regroup minted new ids: the one holding the coordinator first, else any that holds one of its
 * speakers. The coordinator before any member because, if something else on the network splits
 * the group, matching any shared player would pick whichever fragment comes first in household
 * order — the selection, a screen's room and the room panel all follow by this one rule.
 */
fun List<Group>.followingRoom(coordinatorId: String, playerIds: Collection<String>): Group? =
    firstOrNull { coordinatorId in it.playerIds } ?: firstOrNull { g -> g.playerIds.any { it in playerIds } }

data class PlayModeState(
    val repeat: String = RepeatModes.NONE,
    val shuffle: Boolean = false,
    val crossfade: Boolean = false
)
data class QueueItem(
    val id: String = "",
    val track: Track? = null,
)
data class QueueResponse(
    val items: List<QueueItem> = emptyList(),
    val totalItems: Int = 0,
    /** The browse's `UpdateID`: the queue's version as UPnP counts it, moving on every edit. */
    val updateId: String? = null,
)

data class Favorite(
    val id: String,
    val name: String,
    val description: String? = null,
    val imageUrl: String? = null,
    val service: FavoriteService? = null,
    val resource: FavoriteResource? = null,
    /**
     * Saved by the Sonos app as a shortcut to a service's album, artist, song or playlist, read off
     * UPnP because the Control API lists none and loads none (`parseFavoriteShortcuts`).
     */
    val shortcut: Boolean = false,
) {
    /**
     * Whether the household can still play this. Not a field the player sends — x2rock's
     * inference, which the Sonos app's greying agrees with: a favourite whose service was
     * removed decays into a shell with neither a service nor a content type, and loading one
     * fails. It cannot catch a live service that recycled an id, only one with nothing left.
     */
    val playable: Boolean get() = service?.name != null || resource?.type != null
}
data class FavoriteService(val id: String? = null, val name: String? = null)
/**
 * [type] is `STREAM`, `PLAYLIST`, `ALBUM`, `TRACK`, `PROGRAM` — when given — and `ARTIST` for a
 * shortcut. [id] names it in its service: the `objectId` is the same id that service's SMAPI browse
 * takes, which is how an album favourite opens on its tracks.
 */
data class FavoriteResource(val type: String? = null, val id: MusicObjectId? = null)
/**
 * One Sonos playlist: a saved queue, what the Sonos app lists under its own playlists. A
 * different thing from a favourite, in a different namespace. **The id is bare** (`"6"`),
 * where UPnP's `SaveQueue` answers `SQ:6`; `loadPlaylist` refuses the prefixed form.
 */
data class Playlist(
    val id: String,
    val name: String,
    val trackCount: Int? = null,
)
data class PlaylistsResponse(val playlists: List<Playlist> = emptyList())

/**
 * One thing the household played lately — the Sonos app's "Recently played". An album, a
 * playlist, a station or a radio program; rarely a track. Named by the triple
 * `playback:1 loadContent` takes back, so it can be played again knowing nothing of its
 * service. It can name something gone: a playlist since deleted, or an account no longer held.
 */
data class HistoryItem(
    val name: String,
    /** `album`, `playlist`, `stream`, `program`, `container`, `track`. */
    val type: String,
    val id: MusicObjectId,
    val images: List<SonosImage> = emptyList(),
    /** The player's own word on whether this can be played again; every captured item said yes. */
    val playable: Boolean = true,
)
data class HistoryResponse(val resources: List<HistoryItem> = emptyList())

data class FavoritesResponse(
    val items: List<Favorite> = emptyList(),
    val totalItems: Int = 0
)
object PlaybackStates {
    const val IDLE = "PLAYBACK_STATE_IDLE"
    const val BUFFERING = "PLAYBACK_STATE_BUFFERING"
    const val PAUSED = "PLAYBACK_STATE_PAUSED"
    const val PLAYING = "PLAYBACK_STATE_PLAYING"
}

object RepeatModes {
    const val NONE = "REPEAT_NONE"
    const val ALL = "REPEAT_ALL"
    const val ONE = "REPEAT_ONE"
}

/** Sound is coming out, so the position is moving. What a press does is [isPlayingOrBuffering]. */
fun String.isPlaying() = this == PlaybackStates.PLAYING

/**
 * Playing, or about to: the state a Pause acts on. A player takes `pause` and `togglePlayPause`
 * while BUFFERING and stops there, a queue PAUSED and a station IDLE (Bedroom, 2027-01-01).
 */
fun String.isPlayingOrBuffering() = isPlaying() || this == PlaybackStates.BUFFERING

/** False only when the group is idle, i.e. there is no track worth asking the API about. */
fun String.hasLoadedContent() = this != PlaybackStates.IDLE

