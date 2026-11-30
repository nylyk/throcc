package cc.thro.throcc

import android.Manifest
import android.os.Build
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import cc.thro.throcc.core.BlockedPerson
import cc.thro.throcc.core.Command
import cc.thro.throcc.core.Connection
import cc.thro.throcc.core.Core
import cc.thro.throcc.core.CoreException
import cc.thro.throcc.core.CoreState
import cc.thro.throcc.core.Event
import cc.thro.throcc.core.IdentityExport
import cc.thro.throcc.core.Invite
import cc.thro.throcc.core.KnownServer
import cc.thro.throcc.core.Listener
import cc.thro.throcc.core.Palette
import cc.thro.throcc.core.Profile
import cc.thro.throcc.core.QrFrame
import cc.thro.throcc.core.ScreenSource
import cc.thro.throcc.core.StartedOver
import cc.thro.throcc.core.User
import cc.thro.throcc.core.VerifiedPerson
import cc.thro.throcc.core.Voice
import cc.thro.throcc.core.connectionNotice
import cc.thro.throcc.core.customThemeName
import cc.thro.throcc.core.defaultShareChoice
import cc.thro.throcc.core.isIdentityExport
import cc.thro.throcc.core.maxExportBytes
import cc.thro.throcc.core.parseInviteLink
import cc.thro.throcc.core.permissionsOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Screen {
    Servers, AddServer, Rooms, Settings, Profile, Voice, Appearance, Verified, Blocked, About, Server, Members, Invites, Keys,
    ExportQr, ExportCode,

    /** Our room, which a narrow window shows in front of the pages. It is never on the model's stack. */
    Room;

    val isExport get() = this == ExportQr || this == ExportCode
}

/** How saving the server's name and picture went. */
sealed interface ServerSave {
    data object Saving : ServerSave
    data object Saved : ServerSave
    data class Refused(val reason: String) : ServerSave
}

/** Why signing in to a server failed where the user has a choice to make. */
sealed interface SignInProblem {
    class KeyChanged(val address: String, val expected: ByteArray, val actual: ByteArray) : SignInProblem

    data class IdentityMissing(val address: String, val invite: String?) : SignInProblem
}

/** How starting over with a new identity goes. */
sealed interface StartingOver {
    data object Running : StartingOver
    data class Done(val started: StartedOver) : StartingOver
    data class Failed(val reason: String) : StartingOver
}

/** Where bringing in an identity from another device has got to, at onboarding. */
sealed interface Importing {
    data class Choosing(val problem: String? = null) : Importing
    data object Scanning : Importing
    data class EnteringCode(
        val file: ByteArray,
        val busy: Boolean = false,
        val failure: String? = null,
        /** A code scanned with the export, imported with at once. */
        val scanned: String? = null,
    ) : Importing
}

/** The samples that show onboarding, so the mock starts without a profile. */
val ONBOARDING_SAMPLES = setOf("onboarding", "importidentity", "importscan", "importcode")

/** The name of the theme made of the user's own colours. */
val CUSTOM = customThemeName()

/** Whether a session holds on to the server at `address`, so picking it only shows it. */
fun CoreState.holdsSessionWith(address: String) = holdsSession && server?.address == address

val CoreState.permissions get() = role?.let(::permissionsOf)

/** What went wrong, in words for the user. */
val CoreException.explained
    get() = when (this) {
        is CoreException.Failed -> reason
        is CoreException.PinMismatch -> "This server’s key changed."
        is CoreException.IdentityMissing -> "Your identity is missing."
        is CoreException.Cancelled -> "Connecting was cancelled."
        is CoreException.NeedsInvite -> "This server needs an invite code."
    }

/** Whether `address`, a host with or without a port, is on the local network. */
fun isLocalAddress(address: String): Boolean {
    val host = when {
        address.startsWith('[') -> address.drop(1).substringBefore(']')
        address.count { it == ':' } == 1 -> address.substringBefore(':')
        else -> address
    }.substringBefore('%').trimEnd('.').lowercase()
    val octets = host.split('.').mapNotNull { it.toIntOrNull()?.takeIf { octet -> octet in 0..255 } }
    val group = host.substringBefore(':').toIntOrNull(16)
    return when {
        ':' in host -> group != null && ((group and 0xffc0) == 0xfe80 || (group and 0xfe00) == 0xfc00)
        octets.size == 4 && host.count { it == '.' } == 3 -> {
            val (first, second) = octets
            first == 10 || first == 172 && second in 16..31 || first == 192 && second == 168 ||
                first == 169 && second == 254
        }
        else -> '.' !in host || host.endsWith(".local")
    }
}

/** How the room's sound opens: with the mic `withMic`, through the system's echo canceller where
 *  `cancelOtherApps`. */
private data class Sound(val withMic: Boolean, val cancelOtherApps: Boolean)

/** The permissions a room's sound and its notification need. */
private val ROOM_PERMISSIONS = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
    listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
} else {
    listOf(Manifest.permission.RECORD_AUDIO)
}

/** The permissions reaching the server at `address` needs. */
private fun networkPermissions(address: String) =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN && isLocalAddress(address)) {
        listOf(Manifest.permission.ACCESS_LOCAL_NETWORK)
    } else {
        emptyList()
    }

class AppModel(val core: Core, val mock: Boolean, sample: String?) {
    private val scope = MainScope()
    private val shown = MutableStateFlow(core.state())
    val state = shown.asStateFlow()

    /** The pages opened on top of the server list, the last one in front. */
    val stack = mutableStateListOf(Screen.Servers)

    /** Whether a narrow window shows our room in front of the pages. */
    var roomInFront by mutableStateOf(false)

    var sheetPerson by mutableStateOf<ULong?>(null)

    /** The share shown over the whole window, if any. */
    var fullscreenShare by mutableStateOf<ULong?>(null)

    /** Whether the window is a picture in picture of [fullscreenShare]. */
    var pictureInPicture by mutableStateOf(false)

    /** The share that was fullscreen before picture in picture, shown again after it. */
    var fullscreenBeforePictureInPicture: ULong? = null

    var profile by mutableStateOf(core.profile())
        private set
    var voice by mutableStateOf(core.voice())
        private set
    var theme by mutableStateOf(core.theme())
        private set
    var servers by mutableStateOf(emptyList<KnownServer>())
        private set

    /** Everyone verified on this install, once read. */
    var verified by mutableStateOf<List<VerifiedPerson>?>(null)
        private set

    /** Everyone blocked on this install, once read. */
    var blocked by mutableStateOf<List<BlockedPerson>?>(null)
        private set

    var connectingTo by mutableStateOf<String?>(null)
        private set

    /** Why the last sign-in failed, where the user has a choice to make. */
    var signInProblem by mutableStateOf<SignInProblem?>(null)
    var startingOver by mutableStateOf<StartingOver?>(null)
        private set

    /** The address the Add Server page starts with. */
    var addingAddress by mutableStateOf("")
        private set

    /** Whether the Add Server page asks for an invite code, as its server doesn't know us. */
    var addingNeedsInvite by mutableStateOf(false)
        private set

    /** The invite code the Add Server page starts with. */
    var addingCode by mutableStateOf("")
        private set

    /** An invite link opened before onboarding was through, filled in once it is. */
    private var pendingInvite: Invite? = null

    /** The identity export the export pages show, while they are open. */
    var export by mutableStateOf<IdentityExport?>(null)

    /** The code of [export] as a QR code, once its QR codes were shown and Next chosen. */
    var exportCodeQr by mutableStateOf<QrFrame?>(null)
        private set

    private val exporting get() = stack.any { it.isExport }

    var importing by mutableStateOf<Importing?>(null)
        private set

    /** Why what this install keeps couldn't be read, so the app started without it. */
    val storeProblems = core.storeProblems()

    var users by mutableStateOf(emptyList<User>())
        private set
    var invite by mutableStateOf<String?>(null)
        private set
    var passwordRefused by mutableStateOf<String?>(null)

    var serverSaved by mutableStateOf<ServerSave?>(null)

    val notices = Channel<String>(Channel.BUFFERED)
    val snackbars = SnackbarHostState()

    /** Whether the room's sound runs without the mic, which the user has not allowed. */
    var micDenied by mutableStateOf(false)

    /** What our next share asks for, and whether its settings are open. */
    var shareChoice by mutableStateOf(defaultShareChoice())
    var shareAudio by mutableStateOf(true)
    var shareSettings by mutableStateOf(false)

    /** The permissions to ask the user for. `answered` takes the answer to each list. */
    val asks = Channel<List<String>>(Channel.BUFFERED)
    private val asked = mutableSetOf<String>()
    private var afterAnswer: (() -> Unit)? = null

    /** What the room's sound is to become: open as [Sound] says, or closed with null. A newer wish takes the
     *  place of one that still waits. */
    private val sound = Channel<Sound?>(Channel.CONFLATED)

    private val pictures = mutableStateMapOf<String, Picture>()
    private var serverPictures by mutableStateOf(emptyMap<String, Picture>())
    private var blockedPictures by mutableStateOf(emptyMap<String, Picture>())
    private var verifiedPictures by mutableStateOf(emptyMap<String, Picture>())

    /** The connection a sample shows in place of the mock's. */
    private var sampleConnection: Connection? = null

    private val listener = object : Listener {
        override fun state(state: CoreState) {
            loadPictures(state)
            scope.launch { show(state) }
        }

        override fun event(event: Event) {
            if (event is Event.AvatarReady) {
                loadPicture(event.hash)
            } else {
                scope.launch { handle(event) }
            }
        }
    }

    init {
        core.setListener(listener)
        scope.launch { loadServers() }
        scope.launch(Dispatchers.IO) {
            for (wish in sound) {
                try {
                    if (wish == null) core.closeAudio() else core.openAudio(wish.withMic, wish.cancelOtherApps)
                } catch (failure: CoreException) {
                    notices.trySend("The room has no sound: ${failure.explained}")
                }
            }
        }
        sample?.let(::showSample)
    }

    fun open(screen: Screen) {
        roomInFront = false
        if (screen == Screen.Server) serverSaved = null
        if (screen !in stack) stack += screen
    }

    fun back() {
        if (stack.size > 1) stack.removeAt(stack.lastIndex)
        if (!exporting) dropExport()
    }

    /** Seals the identity under a new code for the export pages, and returns it, or null where that failed. */
    suspend fun startExport(): IdentityExport? {
        export = ask { core.exportIdentity() }
        return export
    }

    /** Hides the QR codes of the export and shows its code, also as a QR code where `scannable`. */
    fun showExportCode(scannable: Boolean) {
        exportCodeQr = if (scannable) export?.codeQr() else null
        stack.remove(Screen.ExportQr)
        open(Screen.ExportCode)
    }

    fun finishExport() {
        stack.removeAll { it.isExport }
        dropExport()
    }

    private fun dropExport() {
        export = null
        exportCodeQr = null
    }

    fun startImport() {
        importing = Importing.Choosing()
    }

    fun scanImport() {
        importing = Importing.Scanning
    }

    /** Goes one step back in bringing in an identity, or out of it from the first. */
    fun importBack() {
        importing = when (val step = importing) {
            null, is Importing.Choosing -> null
            Importing.Scanning -> Importing.Choosing()
            is Importing.EnteringCode -> if (step.busy) step else Importing.Choosing()
        }
    }

    /**
     * Asks for the code of `file`, the export scanned or picked, or imports it at once with a `scanned` code, or says
     * why it can't be one; null for unreadable.
     */
    fun openImport(file: ByteArray?, scanned: String? = null) {
        importing = when {
            file == null -> Importing.Choosing("Couldn’t read that file.")
            file.size.toULong() > maxExportBytes() || !isIdentityExport(file) ->
                Importing.Choosing("That isn’t an identity exported from throcc.")
            else -> Importing.EnteringCode(file, scanned = scanned)
        }
    }

    /** Opens the export being imported with `code` and makes its identity this install's, or says why not. */
    fun importIdentity(code: String) {
        val entering = importing as? Importing.EnteringCode ?: return
        if (entering.busy) return
        importing = entering.copy(busy = true, failure = null)
        scope.launch {
            val failure = withContext(Dispatchers.IO) {
                try {
                    core.importIdentity(entering.file, code)
                    null
                } catch (failure: CoreException) {
                    failure.explained
                }
            }
            if (failure != null) {
                importing = entering.copy(failure = failure)
                return@launch
            }
            importing = null
            profile = ask { core.profile() }
            openPendingInvite()
            loadServers()
        }
    }

    /**
     * Opens the rooms of the server at `address`, signing in unless a session holds on to it.
     * Opening the server being signed in to cancels that sign-in.
     */
    fun openServer(address: String) {
        when {
            state.value.holdsSessionWith(address) -> open(Screen.Rooms)
            connectingTo == address -> cancelConnect()
            else -> connect(address)
        }
    }

    /** Gives up the sign-in under way. */
    fun cancelConnect() {
        connectingTo = null
        core.cancelConnect()
    }

    /** Opens the Add Server page, with `address` typed in, at the invite code when `needsInvite`. */
    fun addServer(address: String = "", needsInvite: Boolean = false, code: String = "") {
        addingAddress = address
        addingNeedsInvite = needsInvite
        addingCode = code
        open(Screen.AddServer)
    }

    /** Fills in Add Server from the invite `link`, once onboarding is through. */
    fun openInviteLink(link: String) {
        pendingInvite = parseInviteLink(link) ?: return
        openPendingInvite()
    }

    private fun openPendingInvite() {
        val invite = pendingInvite ?: return
        if (profile == null) return
        pendingInvite = null
        addServer(invite.address, needsInvite = true, code = invite.code)
    }

    /** Signs in again where the last sign-in failed. */
    fun tryAgain(problem: SignInProblem.IdentityMissing) {
        signInProblem = null
        connect(problem.address, problem.invite)
    }

    /** Makes a new identity, unless the keychain holds the old one again by now. */
    fun startOver() {
        if (startingOver == StartingOver.Running) return
        startingOver = StartingOver.Running
        scope.launch {
            startingOver = withContext(Dispatchers.IO) {
                try {
                    StartingOver.Done(core.startOver())
                } catch (failure: CoreException) {
                    StartingOver.Failed(failure.explained)
                }
            }
            loadServers()
        }
    }

    /** Signs in at `address` and opens its rooms, or says why it couldn't. It takes over from a sign-in under way. */
    fun connect(address: String, invite: String? = null) {
        withPermissions(networkPermissions(address)) {
            scope.launch {
                connectingTo = address
                val failure = signIn(address, invite)
                if (failure is CoreException.Cancelled) return@launch
                connectingTo = null
                // The dialog opens only once this sign-in is over, so its Try Again never finds it under way.
                when (failure) {
                    null -> showPages(Screen.Rooms)
                    is CoreException.PinMismatch ->
                        signInProblem = SignInProblem.KeyChanged(address, failure.expected, failure.actual)
                    is CoreException.IdentityMissing -> {
                        startingOver = null
                        signInProblem = SignInProblem.IdentityMissing(address, invite)
                    }
                    is CoreException.NeedsInvite -> {
                        addingAddress = address
                        addingNeedsInvite = true
                        showPages(Screen.AddServer)
                    }
                    is CoreException.Failed -> notices.trySend(failure.reason)
                    is CoreException.Cancelled -> {}
                }
                if (failure != null && Screen.Rooms in stack) showPages()
            }
        }
    }

    /** `join`, which moves us into a room, is sent once the user has answered for the mic and notifications. */
    fun join(join: Command) = withPermissions(ROOM_PERMISSIONS) { core.command(join) }

    /** What waited for the user's answer about permissions carries on. */
    fun answered() {
        afterAnswer?.invoke()
        afterAnswer = null
    }

    /** The room's sound opens anew, with the mic `withMic` through the system's echo canceller where
     *  `cancelOtherApps`, once the open or close under way has finished. */
    fun openAudio(withMic: Boolean, cancelOtherApps: Boolean) {
        sound.trySend(Sound(withMic, cancelOtherApps))
    }

    /** Shares `screen`, `width`×`height` pixels, as [shareChoice] asks, with its sound if `audio`. */
    fun shareScreen(screen: ScreenSource, width: Int, height: Int, audio: Boolean) =
        core.shareScreen(screen, width.toUInt(), height.toUInt(), shareChoice, audio)

    fun closeAudio() {
        sound.trySend(null)
    }

    fun reconnect() {
        sampleConnection = null
        core.command(Command.Reconnect)
        show(core.state())
    }

    /** Ends the connection and returns to the server list. */
    fun disconnect() {
        if (connectingTo != null) cancelConnect()
        showPages()
        scope.launch {
            ask { core.disconnect() }
            loadServers()
        }
    }

    fun forgetServer(address: String) {
        scope.launch {
            ask { core.forgetServer(address) }
            loadServers()
        }
    }

    /** Our name and picture are kept and the profile page closes, or a notice says why not. */
    fun saveProfile(name: String, picture: ByteArray?) {
        scope.launch {
            val saved = ask { core.setProfile(Profile(name, picture)) } != null
            profile = ask { core.profile() }
            openPendingInvite()
            if (saved) stack.remove(Screen.Profile)
        }
    }

    /** Applies `voice` to the call at once, and keeps it when `keep`. */
    fun setVoice(voice: Voice, keep: Boolean) {
        this.voice = voice
        try {
            core.setVoice(voice, keep)
        } catch (failure: CoreException) {
            notices.trySend(failure.explained)
        }
    }

    /** Picks the preset called `name`, or with `CUSTOM` the user's own colours. */
    fun pickTheme(name: String) {
        changeTheme { if (name == CUSTOM) core.setCustomTheme(core.customPalette()) else core.setTheme(name) }
    }

    fun pickCustomTheme(palette: Palette) {
        changeTheme { core.setCustomTheme(palette) }
    }

    fun loadVerified() {
        scope.launch {
            val kept = verifiedPictures
            val (people, peoplePictures) = ask {
                val people = core.verified()
                people to decoded(people.map { it.key to it.picture }, kept)
            } ?: return@launch
            verified = people
            verifiedPictures = peoplePictures
        }
    }

    fun unverify(key: ByteArray) {
        scope.launch {
            ask { core.unverify(key) }
            loadVerified()
        }
    }

    fun loadBlocked() {
        scope.launch {
            val kept = blockedPictures
            val (people, peoplePictures) = ask {
                val people = core.blocked()
                people to decoded(people.map { it.key to it.picture }, kept)
            } ?: return@launch
            blocked = people
            blockedPictures = peoplePictures
        }
    }

    fun unblock(key: ByteArray) {
        scope.launch {
            ask { core.unblock(key) }
            loadBlocked()
        }
    }

    /** The decoded picture behind `hash`, once it has arrived. */
    fun picture(hash: ByteArray?): ImageBitmap? = hash?.let { pictures[it.toHexString()]?.image }

    /** The picture file behind `hash`, once it has arrived. */
    fun pictureFile(hash: ByteArray?): ByteArray? = hash?.let { pictures[it.toHexString()]?.file }

    fun picture(server: KnownServer): ImageBitmap? = serverPictures[server.fingerprint.toHexString()]?.image

    fun picture(person: BlockedPerson): ImageBitmap? = blockedPictures[person.key.toHexString()]?.image

    fun picture(person: VerifiedPerson): ImageBitmap? = verifiedPictures[person.key.toHexString()]?.image

    /** What `action` gave off the main thread, or null where it failed, which shows as a notice. */
    private suspend fun <T> ask(action: () -> T): T? = withContext(Dispatchers.IO) {
        try {
            action()
        } catch (failure: CoreException) {
            notices.trySend(failure.explained)
            null
        }
    }

    /** `then` runs once the user has answered for those of `permissions` not asked for before in this run. */
    private fun withPermissions(permissions: List<String>, then: () -> Unit) {
        val unasked = if (mock) emptyList() else permissions - asked
        if (unasked.isEmpty()) return then()
        asked += unasked
        afterAnswer = then
        asks.trySend(unasked)
    }

    private fun changeTheme(change: () -> Unit) {
        scope.launch {
            ask(change)
            ask { core.theme() }?.let { theme = it }
        }
    }

    private fun show(state: CoreState) {
        if (state.current?.room != shown.value.current?.room) roomInFront = state.current != null
        if (state.people.none { it.user == sheetPerson }) sheetPerson = null
        shown.value = sampleConnection?.let { state.copy(connection = it, notice = connectionNotice(it)) } ?: state
    }

    private fun handle(event: Event) {
        when (event) {
            is Event.Invite -> invite = event.code
            is Event.Users -> users = event.users
            is Event.Notice -> notices.trySend(event.text)
            is Event.RemovedFromServer -> {
                notices.trySend(event.reason)
                disconnect()
            }
            Event.LeftServer -> disconnect()
            is Event.PasswordRefused -> passwordRefused = event.reason
            Event.ServerProfileSaved -> if (serverSaved == ServerSave.Saving) serverSaved = ServerSave.Saved
            is Event.ServerProfileRefused -> serverSaved = ServerSave.Refused(event.reason)
            is Event.ProfileRefused -> notices.trySend(event.reason)
            Event.ProfileSaved, is Event.AvatarReady -> {}
        }
    }

    /** Leaves only `pages` open on top of the server list. */
    private fun showPages(vararg pages: Screen) {
        stack.removeRange(1, stack.size)
        stack += pages
        if (!exporting) dropExport()
    }

    /** Signs in at `address`, and returns why that failed, if it did. */
    private suspend fun signIn(address: String, invite: String?): CoreException? {
        sampleConnection = null
        users = emptyList()
        this.invite = null
        val failure = withContext(Dispatchers.IO) {
            try {
                core.connect(address, invite)
                null
            } catch (failure: CoreException) {
                failure
            }
        }
        show(core.state())
        loadServers()
        return failure
    }

    private suspend fun loadServers() {
        val kept = serverPictures
        val (listed, listedPictures) = ask {
            val listed = core.servers()
            listed to decoded(listed.map { it.fingerprint to it.picture }, kept)
        } ?: return
        servers = listed
        serverPictures = listedPictures
    }

    private fun loadPictures(state: CoreState) {
        val named = (state.people.map { it.avatar } + state.server?.avatar).filterNotNull()
        pictures.keys.retainAll(named.map { it.toHexString() }.toSet())
        named.forEach(::loadPicture)
    }

    private fun loadPicture(hash: ByteArray) {
        val key = hash.toHexString()
        if (key in pictures) return
        core.avatar(hash)?.let { pictures[key] = Picture(it) }
    }

    /** Opens the sample `name` over the mock's server, as the `screen` extra asks. */
    private fun showSample(name: String) {
        stack += when (name) {
            "addserver" -> listOf(Screen.AddServer)
            "addserverinvite" -> {
                addingAddress = "owls.thro.cc"
                addingNeedsInvite = true
                listOf(Screen.AddServer)
            }
            "invitelink" -> {
                openInviteLink("https://thro.cc/join#owls.thro.cc+K7Q-M2XPD")
                emptyList()
            }
            "rooms", "room", "blocked", "person", "personblocked", "reconnect", "elsewhere", "share", "sharefull",
            "startshare", "sharing" ->
                listOf(Screen.Rooms)
            "settings" -> listOf(Screen.Settings)
            "profile" -> listOf(Screen.Settings, Screen.Profile)
            "voice" -> listOf(Screen.Settings, Screen.Voice)
            "appearance" -> listOf(Screen.Settings, Screen.Appearance)
            "verified" -> listOf(Screen.Settings, Screen.Verified)
            "blockedpeople" -> listOf(Screen.Settings, Screen.Blocked)
            "server" -> listOf(Screen.Rooms, Screen.Server)
            "members" -> listOf(Screen.Rooms, Screen.Members)
            "invites" -> listOf(Screen.Rooms, Screen.Invites)
            "keys" -> listOf(Screen.Rooms, Screen.Keys)
            else -> emptyList()
        }
        when (name) {
            "pinmismatch" -> signInProblem =
                SignInProblem.KeyChanged("owls.thro.cc", ByteArray(32) { 0x2c }, ByteArray(32) { 0xb8.toByte() })
            "identitymissing" -> signInProblem = SignInProblem.IdentityMissing("owls.thro.cc", null)
            "importidentity" -> startImport()
            "importscan" -> scanImport()
            "importcode" -> scope.launch { ask { core.exportIdentity().file() }?.let(::openImport) }
            "exportqr", "exportcode", "exportcodeqr" -> scope.launch {
                startExport()
                exportCodeQr = if (name == "exportcodeqr") export?.codeQr() else null
                val shown = if (name == "exportqr") Screen.ExportQr else Screen.ExportCode
                stack += listOf(Screen.Settings, Screen.Profile, shown)
            }
        }
        if (name in ONBOARDING_SAMPLES + listOf("servers", "addserver", "addserverinvite", "invitelink", "pinmismatch", "identitymissing")) return
        scope.launch {
            signIn("owls.thro.cc", null)
            if (name in listOf("room", "blocked", "person", "personblocked", "share", "sharefull", "startshare", "sharing")) {
                core.command(Command.Join(1u))
            }
            if (name in listOf("share", "sharefull")) core.watchOnly(4u)
            if (name in listOf("blocked", "personblocked", "blockedpeople")) core.command(Command.Block(3u))
            when (name) {
                "person" -> sheetPerson = 4u
                "personblocked" -> sheetPerson = 3u
                "sharefull" -> {
                    // Once the mock shows the share watched, which fullscreen waits for.
                    while (state.value.current?.watching?.contains(4u) != true) delay(20)
                    fullscreenShare = 4u
                }
                "startshare" -> shareSettings = true
                "sharing" -> core.command(Command.StartShare(shareChoice, shareAudio))
                "invites" -> core.command(Command.CreateInvite)
                "reconnect" -> sampleConnection = Connection.AwaitingReconnect
                "elsewhere" -> sampleConnection = Connection.SignedInElsewhere
            }
            show(core.state())
        }
    }
}
