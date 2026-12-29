package io.github.hdclark.justplayback

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.view.Menu
import android.view.MenuItem
import android.widget.EditText
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SearchView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.appbar.AppBarLayout
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.util.Locale
import java.util.Random
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : AppCompatActivity() {

    companion object {
        /** Bottom padding for the file list, in dp, to give breathing room at the end of the list. */
        private const val LIST_BOTTOM_PADDING_DP = 8
        private const val LEGACY_PLAYLIST_DIR = "playlists"
        private const val ACTION_TAG_SHUFFLE = "io.github.hdclark.justplayback.action.TAG_SHUFFLE"
        private const val STATE_PENDING_TRASH = "pending_trash"
        private const val STATE_TRASH_URI = "pending_trash_uri"
        private const val STATE_SHUFFLE_ALL = "pending_shuffle_all"
        private const val STATE_TAG_SHUFFLE = "pending_tag_shuffle"
        private const val ACTION_PLAY_SHUFFLE_ALL = "io.github.hdclark.justplayback.action.PLAY_SHUFFLE_ALL"
    }

    private lateinit var recyclerView: RecyclerView
    private lateinit var swipeRefresh: SwipeRefreshLayout
    private lateinit var adapter: MusicAdapter
    private lateinit var playlistBackCallback: OnBackPressedCallback

    private var musicService: MusicService? = null
    private var bound = false
    private var bindingRequested = false
    private var tagLibrary = TagLibrary()
    private var pendingTrash: MusicFile? = null
    private var pendingTrashUri: String? = null
    private val pendingQueueRemovals = mutableListOf<MusicFile>()
    private var pendingLabel: String? = null
    private var pendingFile: MusicFile? = null
    private var pendingAllFiles: List<MusicFile> = emptyList()
    private var libraryAudioFiles: List<MusicFile> = emptyList()
    private var libraryFiles: List<MusicFile> = emptyList()
    private var playlistViewFiles: List<MusicFile>? = null
    private var playlistViewTitle: String? = null
    private var displayedFiles: List<MusicFile> = emptyList()
    private var searchQuery = ""
    private var shouldPlayShuffleAll = false
    private var shouldShowTagShuffle = false
    private var notificationPermissionRequested = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            val binder = service as MusicService.MusicBinder
            musicService = binder.getService()
            bound = true
            pendingQueueRemovals.forEach { musicService?.removeFromQueue(it) }
            pendingQueueRemovals.clear()
            pendingFile?.let { file ->
                musicService?.play(file, pendingAllFiles, pendingLabel)
                pendingFile = null
                pendingAllFiles = emptyList()
                pendingLabel = null
            }
            maybePlayShuffleAll()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            musicService = null
            bound = false
        }
    }

    private val trashLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val file = pendingTrash
        val trashUri = pendingTrashUri
        pendingTrash = null
        pendingTrashUri = null
        if (result.resultCode == Activity.RESULT_OK && file != null) {
            completeTrash(file, trashUri)
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { finishStorageRefresh() }

    private val manageStoragePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (hasManageExternalStoragePermission()) {
            checkPermissionsAndRefresh()
        } else {
            Toast.makeText(this, R.string.backup_unavailable, Toast.LENGTH_LONG).show()
            swipeRefresh.isRefreshing = false
            maybeShowTagShuffle()
            maybeRequestNotificationPermission()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        shouldPlayShuffleAll = savedInstanceState?.getBoolean(STATE_SHUFFLE_ALL)
            ?: (intent?.action == ACTION_PLAY_SHUFFLE_ALL)
        shouldShowTagShuffle = savedInstanceState?.getBoolean(STATE_TAG_SHUFFLE)
            ?: (intent?.action == ACTION_TAG_SHUFFLE)
        @Suppress("DEPRECATION")
        pendingTrash = savedInstanceState?.getSerializable(STATE_PENDING_TRASH) as? MusicFile
        pendingTrashUri = savedInstanceState?.getString(STATE_TRASH_URI)
        tagLibrary = Prefs.loadTags(this)

        setContentView(R.layout.activity_main)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setSupportActionBar(findViewById(R.id.toolbar))

        recyclerView = findViewById(R.id.recycler_view)
        swipeRefresh = findViewById(R.id.swipe_refresh)

        val appBarLayout = findViewById<AppBarLayout>(R.id.app_bar_layout)
        ViewCompat.setOnApplyWindowInsetsListener(appBarLayout) { view, insets ->
            val statusBars = insets.getInsets(WindowInsetsCompat.Type.statusBars())
            view.setPadding(view.paddingLeft, statusBars.top, view.paddingRight, view.paddingBottom)
            insets
        }

        val initialBottomPad = (LIST_BOTTOM_PADDING_DP * resources.displayMetrics.density + 0.5f).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(recyclerView) { view, insets ->
            val navBars = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            view.setPadding(
                view.paddingLeft,
                view.paddingTop,
                view.paddingRight,
                initialBottomPad + navBars.bottom
            )
            insets
        }

        adapter = MusicAdapter(
            files = emptyList(),
            onClick = { file -> if (file.isM3u) playM3u(file) else playFile(file) },
            onLongClick = { file -> showLongPressMenu(file) }
        )

        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = adapter

        swipeRefresh.setOnRefreshListener { checkPermissionsAndRefresh() }

        playlistBackCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                closePlaylistView()
            }
        }
        onBackPressedDispatcher.addCallback(this, playlistBackCallback)

        // Read the shared backup before rendering cached settings or launching a shuffle.
        val hasBackupAccess = Prefs.hasBackupStorageAccess(this)
        val backup = if (hasBackupAccess) synchronizeSettings() else BackupStatus.UNAVAILABLE
        if (hasBackupAccess) migratePrivatePlaylists()
        loadAndDisplayFromPrefs()

        val shortcutNeedsLibrary = (shouldPlayShuffleAll || shouldShowTagShuffle) && libraryAudioFiles.isEmpty()
        val shouldAskStorage = !Prefs.hasAskedStorageSetup(this)
        val needsRefresh = !Prefs.hasCachedFiles(this) || shortcutNeedsLibrary || backup == BackupStatus.RESTORED
        if (savedInstanceState == null &&
            (shouldAskStorage || shortcutNeedsLibrary || (needsRefresh && hasBackupAccess))) {
            swipeRefresh.isRefreshing = true
            checkPermissionsAndRefresh()
        } else if (savedInstanceState == null) {
            maybeShowTagShuffle()
            maybeRequestNotificationPermission()
        }
    }

    private fun maybeRequestNotificationPermission() {
        if (!notificationPermissionRequested && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionRequested = true
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun maybeShowTagShuffle() {
        if (!shouldShowTagShuffle) return
        shouldShowTagShuffle = false
        showTagShuffle()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == ACTION_TAG_SHUFFLE) {
            shouldPlayShuffleAll = false
            shouldShowTagShuffle = true
            if (playlistViewFiles != null) closePlaylistView()
            if (libraryAudioFiles.isEmpty()) {
                swipeRefresh.isRefreshing = true
                checkPermissionsAndRefresh()
            } else {
                if (synchronizeSettings() == BackupStatus.RESTORED && hasMediaReadPermission()) {
                    swipeRefresh.isRefreshing = true
                    refreshFromMediaStore()
                } else {
                    maybeShowTagShuffle()
                }
            }
        } else if (intent.action == ACTION_PLAY_SHUFFLE_ALL) {
            shouldShowTagShuffle = false
            shouldPlayShuffleAll = true
            if (Prefs.hasBackupStorageAccess(this) && synchronizeSettings() == BackupStatus.RESTORED) {
                swipeRefresh.isRefreshing = true
                checkPermissionsAndRefresh()
                return
            }
            maybePlayShuffleAll()
            if (libraryAudioFiles.isEmpty()) {
                swipeRefresh.isRefreshing = true
                checkPermissionsAndRefresh()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putSerializable(STATE_PENDING_TRASH, pendingTrash)
        outState.putString(STATE_TRASH_URI, pendingTrashUri)
        outState.putBoolean(STATE_SHUFFLE_ALL, shouldPlayShuffleAll)
        outState.putBoolean(STATE_TAG_SHUFFLE, shouldShowTagShuffle)
    }

    override fun onStart() {
        super.onStart()
        bindPlaybackService()
    }

    private fun bindPlaybackService() {
        if (!bindingRequested) {
            bindingRequested = bindService(Intent(this, MusicService::class.java), serviceConnection, Context.BIND_AUTO_CREATE)
        }
    }

    override fun onStop() {
        super.onStop()
        if (bindingRequested) {
            unbindService(serviceConnection)
            bindingRequested = false
            bound = false
            musicService = null
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main_menu, menu)
        val searchView = menu.findItem(R.id.action_search).actionView as SearchView
        searchView.queryHint = getString(R.string.action_search)
        searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String?): Boolean = true

            override fun onQueryTextChange(newText: String?): Boolean {
                searchQuery = newText.orEmpty()
                renderCurrentList()
                return true
            }
        })
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.action_tag_shuffle -> {
                showTagShuffle()
                return true
            }
            R.id.action_manage_tags -> {
                if (prepareSettingsEdit()) showManageTags()
                return true
            }
            R.id.action_check_backup -> {
                val status = synchronizeSettings(showSuccess = true)
                if (status == BackupStatus.RESTORED && hasMediaReadPermission()) {
                    swipeRefresh.isRefreshing = true
                    refreshFromMediaStore()
                }
                return true
            }
        }
        val sortOrder = when (item.itemId) {
            R.id.sort_by_time -> Prefs.SORT_TIME
            R.id.sort_by_name -> Prefs.SORT_ALPHA
            R.id.sort_by_size -> Prefs.SORT_SIZE
            else -> return super.onOptionsItemSelected(item)
        }
        if (prepareSettingsEdit()) {
            reportBackupStatus(Prefs.saveSortOrder(this, sortOrder))
            renderCurrentList()
        }
        return true
    }

    private fun loadAndDisplayFromPrefs() {
        val excluded = Prefs.loadExcluded(this)
        libraryAudioFiles = Prefs.loadFiles(this).filter { it.uri !in excluded }
        libraryFiles = libraryAudioFiles + loadPublicPlaylists()
        if (playlistViewFiles == null) {
            renderCurrentList()
        }
    }

    private fun loadPublicPlaylists(): List<MusicFile> {
        val musicDir = getPublicPlaylistDirectory() ?: return emptyList()
        return musicDir.walkTopDown()
            .filter { it.isFile && it.extension.lowercase(Locale.ROOT) in setOf("m3u", "m3u8") }
            .map { playlistFile(it) }
            .toList()
    }

    private fun sortFiles(files: List<MusicFile>, order: Int): List<MusicFile> {
        return files.sortedWith { left, right ->
            when {
                left.isM3u != right.isM3u -> right.isM3u.compareTo(left.isM3u)
                order == Prefs.SORT_ALPHA -> left.name.lowercase(Locale.ROOT)
                    .compareTo(right.name.lowercase(Locale.ROOT))
                order == Prefs.SORT_SIZE -> right.size.compareTo(left.size)
                else -> right.lastModified.compareTo(left.lastModified)
            }
        }
    }

    private fun renderCurrentList() {
        val source = playlistViewFiles ?: sortFiles(libraryFiles, Prefs.loadSortOrder(this))
        val query = searchQuery.trim().lowercase(Locale.ROOT)
        val filtered = if (query.isEmpty()) {
            source
        } else {
            source.filter { it.name.lowercase(Locale.ROOT).contains(query) }
        }
        displayedFiles = filtered
        adapter.updateFiles(filtered, tagLibrary)
        supportActionBar?.title = playlistViewTitle ?: getString(R.string.app_name)
        playlistBackCallback.isEnabled = playlistViewFiles != null
    }

    private fun reportBackupStatus(status: BackupStatus, showSuccess: Boolean = false) {
        val message = when (status) {
            BackupStatus.READY -> if (showSuccess) R.string.backup_ready else return
            BackupStatus.RESTORED -> R.string.backup_restored
            BackupStatus.UNAVAILABLE -> R.string.backup_unavailable
            BackupStatus.INVALID -> R.string.backup_invalid
            BackupStatus.CONFLICT -> R.string.backup_conflict
            BackupStatus.SAVE_FAILED -> R.string.backup_save_failed
        }
        if (showSuccess && !status.success) {
            AlertDialog.Builder(this)
                .setTitle(R.string.action_check_backup)
                .setMessage(message)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        } else {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun synchronizeSettings(showSuccess: Boolean = false): BackupStatus {
        val status = Prefs.syncBackup(this)
        if (status.success) {
            val restoredTags = Prefs.loadTags(this)
            if (status == BackupStatus.RESTORED || restoredTags != tagLibrary) {
                tagLibrary = restoredTags
                loadAndDisplayFromPrefs()
                renderCurrentList()
            }
        }
        reportBackupStatus(status, showSuccess)
        return status
    }

    // Do not start a settings edit before reading a possible backup from a previous install.
    // Playback itself never depends on backup availability.
    private fun prepareSettingsEdit(): Boolean {
        val status = synchronizeSettings()
        if (status == BackupStatus.RESTORED && hasMediaReadPermission()) {
            // A restored exclusion list may differ from the current cached index.
            swipeRefresh.isRefreshing = true
            refreshFromMediaStore()
        }
        return status.success
    }

    private fun checkPermissionsAndRefresh() {
        Prefs.markAskedStorageSetup(this)
        if (!hasManageExternalStoragePermission()) {
            requestManageExternalStoragePermission()
            return
        }

        val missing = mutableListOf<String>()
        if (!hasMediaReadPermission()) missing.add(storagePermission())
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (missing.isEmpty()) finishStorageRefresh()
        else permissionLauncher.launch(missing.toTypedArray())
    }

    private fun finishStorageRefresh() {
        // Reconcile as soon as permissions arrive, before scanning or filtering the library.
        synchronizeSettings()
        if (Prefs.hasBackupStorageAccess(this)) migratePrivatePlaylists()
        if (hasMediaReadPermission()) {
            refreshFromMediaStore()
        } else {
            Toast.makeText(this, R.string.permission_denied, Toast.LENGTH_LONG).show()
            swipeRefresh.isRefreshing = false
            maybeShowTagShuffle()
        }
        maybeRequestNotificationPermission()
    }

    private fun refreshFromMediaStore() {
        val dirs = listOfNotNull(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PODCASTS),
            @Suppress("DEPRECATION")
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_AUDIOBOOKS),
        ).map { it.absolutePath }.toTypedArray()

        if (dirs.isEmpty()) {
            queryMediaStoreAndUpdateList()
            return
        }

        val pending = AtomicInteger(dirs.size)
        MediaScannerConnection.scanFile(this, dirs, null) { _, _ ->
            if (pending.decrementAndGet() == 0) {
                runOnUiThread { queryMediaStoreAndUpdateList() }
            }
        }
    }

    private fun queryMediaStoreAndUpdateList() {
        val uri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        @Suppress("DEPRECATION")
        val dataColumn = MediaStore.Audio.Media.DATA
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DATE_MODIFIED,
            dataColumn,
        )
        val selection = "${MediaStore.Audio.Media.IS_MUSIC} = ?"
        val selectionArgs = arrayOf("1")
        val files = mutableListOf<MusicFile>()

        contentResolver.query(uri, projection, selection, selectionArgs, null)?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
            val modCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_MODIFIED)
            val pathCol = cursor.getColumnIndexOrThrow(dataColumn)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val name = cursor.getString(nameCol)?.trim().orEmpty()
                if (name.isEmpty()) continue
                files.add(
                    MusicFile(
                        id = id,
                        name = name,
                        uri = android.content.ContentUris.withAppendedId(uri, id).toString(),
                        path = cursor.getString(pathCol),
                        size = cursor.getLong(sizeCol),
                        lastModified = cursor.getLong(modCol)
                    )
                )
            }
        }

        val excluded = Prefs.loadExcluded(this)
        libraryAudioFiles = files.filter { it.uri !in excluded }
        Prefs.saveFiles(this, libraryAudioFiles)
        libraryFiles = libraryAudioFiles + loadPublicPlaylists()
        if (playlistViewFiles == null) {
            renderCurrentList()
        }
        swipeRefresh.isRefreshing = false
        maybePlayShuffleAll()
        maybeShowTagShuffle()
    }

    private fun startQueue(first: MusicFile, allFiles: List<MusicFile>, label: String? = null) {
        shouldPlayShuffleAll = false
        ensureServiceStarted()
        if (bound && musicService != null) {
            musicService?.play(first, allFiles, label)
        } else {
            pendingFile = first
            pendingAllFiles = allFiles
            pendingLabel = label
        }
    }

    private fun playFile(file: MusicFile) {
        val allFiles = if (playlistViewFiles != null) displayedFiles else libraryAudioFiles
        if (allFiles.isEmpty()) return
        startQueue(file, allFiles)
    }

    private fun playM3u(file: MusicFile) {
        val resolved = resolveM3u(file)
        if (resolved.isEmpty()) {
            Toast.makeText(this, R.string.m3u_empty, Toast.LENGTH_SHORT).show()
            return
        }
        val shuffled = resolved.shuffled(Random())
        startQueue(shuffled.first(), shuffled)
    }

    private fun resolveM3u(file: MusicFile): List<MusicFile> {
        val result = mutableListOf<MusicFile>()
        try {
            val playlistPath = file.path ?: file.uri.removePrefix("file://")
            val baseDir = File(playlistPath).parentFile
            val libraryByPath = libraryAudioFiles.mapNotNull { item ->
                item.path?.let { path -> path to item }
            }.toMap()
            val libraryByUri = libraryAudioFiles.associateBy { it.uri }

            var pendingTitle: String? = null
            var index = 0
            BufferedReader(InputStreamReader(File(playlistPath).inputStream())).use { reader ->
                reader.forEachLine { raw ->
                    val line = raw.trim()
                    when {
                        line.startsWith("#EXTINF:") -> {
                            pendingTitle = line.substringAfter(",", "").takeIf { it.isNotEmpty() }
                        }
                        line.startsWith("#") || line.isEmpty() -> Unit
                        else -> {
                            resolvePlaylistEntry(line, baseDir, libraryByPath, libraryByUri, index, pendingTitle)
                                ?.let(result::add)
                            pendingTitle = null
                            index++
                        }
                    }
                }
            }
        } catch (_: Exception) {
            Toast.makeText(this, R.string.error_playlist, Toast.LENGTH_SHORT).show()
        }
        return result
    }

    private fun showLongPressMenu(file: MusicFile) {
        if (file.isM3u) {
            openPlaylistView(file)
            return
        }

        val indexed = libraryAudioFiles.firstOrNull { it.sameTrack(file) }
        val canTrash = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !indexed?.path.isNullOrBlank()
        val items = mutableListOf(
            getString(R.string.action_remove_from_list),
            getString(R.string.action_add_to_playlist),
            getString(R.string.action_edit_tags)
        )
        if (canTrash) items.add(getString(R.string.action_trash))
        AlertDialog.Builder(this)
            .setTitle(file.name)
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    0 -> if (prepareSettingsEdit()) removeFromList(file)
                    1 -> addToPlaylist(file)
                    2 -> if (prepareSettingsEdit()) showTagEditor(file)
                    3 -> if (prepareSettingsEdit()) indexed?.let(::confirmTrash)
                }
            }
            .show()
    }

    private fun tagLabels(tags: List<MusicTag>): Array<CharSequence> = tags.map { tag ->
        android.text.SpannableString("●  ${tag.name}").apply {
            setSpan(android.text.style.ForegroundColorSpan(tag.color), 0, 1,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }.toTypedArray<CharSequence>()

    private fun saveTags() {
        reportBackupStatus(Prefs.saveTags(this, tagLibrary))
        renderCurrentList()
    }

    private fun showTagEditor(file: MusicFile, selected: Set<String> = tagLibrary.namesFor(file)) {
        val tags = tagLibrary.tags
        val checked = BooleanArray(tags.size) { tags[it].name in selected }
        fun selection() = tags.filterIndexed { index, _ -> checked[index] }.map { it.name }.toSet()
        AlertDialog.Builder(this)
            .setTitle(R.string.action_edit_tags)
            .setMultiChoiceItems(tagLabels(tags), checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton(android.R.string.ok) { _, _ ->
                tagLibrary = tagLibrary.withAssignment(file, selection())
                saveTags()
            }
            .setNeutralButton(R.string.new_tag) { _, _ ->
                promptNewTag(file, selection())
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun promptNewTag(file: MusicFile, selected: Set<String>) {
        val input = EditText(this).apply {
            hint = getString(R.string.tag_name_hint)
            filters = arrayOf(android.text.InputFilter.LengthFilter(40))
            setSingleLine()
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.new_tag)
            .setView(input)
            .setPositiveButton(R.string.action_create, null)
            .setNegativeButton(android.R.string.cancel) { _, _ -> showTagEditor(file, selected) }
            .setOnCancelListener { showTagEditor(file, selected) }
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = input.text.toString().trim()
                if (name.isEmpty() || tagLibrary.tags.any { it.name.equals(name, ignoreCase = true) }) {
                    input.error = getString(R.string.invalid_tag_name)
                    return@setOnClickListener
                }
                tagLibrary = tagLibrary.addTag(name).withAssignment(file, selected + name)
                saveTags()
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun showTagShuffle() {
        val tags = tagLibrary.tags
        if (tags.isEmpty()) {
            Toast.makeText(this, R.string.no_tags, Toast.LENGTH_LONG).show()
            return
        }
        val checked = BooleanArray(tags.size)
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.action_tag_shuffle)
            .setMultiChoiceItems(tagLabels(tags), checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton(R.string.shuffle_only, null)
            .setNeutralButton(R.string.shuffle_skip, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        fun begin(exclude: Boolean) {
            val selected = tags.filterIndexed { index, _ -> checked[index] }.map { it.name }.toSet()
            if (selected.isEmpty()) {
                Toast.makeText(this, R.string.choose_tags, Toast.LENGTH_SHORT).show()
                return
            }
            val candidates = if (playlistViewFiles != null) playlistViewFiles.orEmpty() else libraryAudioFiles
            val shuffled = tagLibrary.filtered(candidates, selected, exclude).shuffled()
            if (shuffled.isEmpty()) {
                Toast.makeText(this, R.string.no_tag_matches, Toast.LENGTH_SHORT).show()
                return
            }
            val label = getString(
                if (exclude) R.string.shuffle_skip_label else R.string.shuffle_only_label,
                selected.joinToString()
            )
            startQueue(shuffled.first(), shuffled, label)
            dialog.dismiss()
        }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { begin(false) }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { begin(true) }
        }
        dialog.show()
    }

    private fun showManageTags() {
        val tags = tagLibrary.tags
        if (tags.isEmpty()) {
            Toast.makeText(this, R.string.no_tags, Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.action_manage_tags)
            .setItems(tagLabels(tags)) { _, which ->
                val tag = tags[which]
                AlertDialog.Builder(this)
                    .setTitle(R.string.delete_tag)
                    .setMessage(getString(R.string.delete_tag_message, tag.name))
                    .setPositiveButton(R.string.delete_tag) { _, _ ->
                        tagLibrary = tagLibrary.withoutTag(tag.name)
                        saveTags()
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmTrash(file: MusicFile) {
        AlertDialog.Builder(this)
            .setTitle(R.string.action_trash)
            .setMessage(getString(R.string.trash_message, file.name))
            .setPositiveButton(R.string.action_trash) { _, _ -> requestTrash(file) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun requestTrash(file: MusicFile) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || pendingTrash != null) return
        try {
            val uri = Uri.parse(file.uri)
            // Revalidate the cached row and use the concrete storage volume URI.
            // Never issue a destructive request for a stale MediaStore ID.
            @Suppress("DEPRECATION")
            val projection = arrayOf(MediaStore.Audio.Media.DATA, MediaStore.Audio.Media.VOLUME_NAME)
            val itemUri = contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val path = cursor.getString(0)
                val volume = cursor.getString(1)
                if (path.isNullOrBlank() || file.path.isNullOrBlank() || volume.isNullOrBlank() ||
                    File(path).canonicalPath != File(file.path).canonicalPath) return@use null
                ContentUris.withAppendedId(MediaStore.Audio.Media.getContentUri(volume),
                    ContentUris.parseId(uri))
            } ?: throw IllegalStateException("MediaStore row changed")
            val request = MediaStore.createTrashRequest(contentResolver, listOf(itemUri), true)
            pendingTrash = file
            pendingTrashUri = itemUri.toString()
            trashLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build())
        } catch (_: Exception) {
            pendingTrash = null
            pendingTrashUri = null
            Toast.makeText(this, R.string.trash_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun completeTrash(file: MusicFile, trashUri: String?) {
        // The system operation is complete before RESULT_OK is delivered.
        if (bound && musicService != null) musicService?.removeFromQueue(file)
        else pendingQueueRemovals.add(file)
        pendingAllFiles = pendingAllFiles.filterNot { it.sameTrack(file) }
        if (pendingFile?.sameTrack(file) == true) {
            pendingFile = null
            pendingAllFiles = emptyList()
            pendingLabel = null
        }
        libraryAudioFiles = libraryAudioFiles.filterNot { it.sameTrack(file) }
        // Work from the stored cache so a removal does not accidentally drop other entries.
        Prefs.saveFiles(this, Prefs.loadFiles(this).filterNot { it.sameTrack(file) })
        tagLibrary = tagLibrary.withAssignment(file, emptySet())
        val backupStatus = Prefs.saveTags(this, tagLibrary)
        playlistViewFiles = playlistViewFiles?.filterNot { it.sameTrack(file) }

        var failures = 0
        val root = getPublicPlaylistDirectory()
        if (root == null) {
            failures++
        } else {
            try {
                val rootPath = root.canonicalFile.toPath()
                root.canonicalFile.walkTopDown()
                    .onEnter { dir ->
                        val safe = runCatching { dir.canonicalFile == dir.absoluteFile }.getOrDefault(false)
                        if (!safe) failures++
                        safe
                    }
                    .onFail { _, _ -> failures++ }
                    .filter { it.isFile && it.extension.lowercase(Locale.ROOT) in setOf("m3u", "m3u8") }
                    .forEach { playlist ->
                        try {
                            if (!playlist.canonicalFile.toPath().startsWith(rootPath) ||
                                playlist.canonicalFile != playlist.absoluteFile) {
                                failures++
                            } else if (prunePlaylistFile(playlist, file, trashUri)) {
                                MediaScannerConnection.scanFile(this, arrayOf(playlist.absolutePath), null, null)
                            }
                        } catch (_: Exception) {
                            failures++
                        }
                    }
            } catch (_: Exception) {
                failures++
            }
        }
        libraryFiles = libraryAudioFiles + loadPublicPlaylists()
        renderCurrentList()
        Toast.makeText(this,
            if (failures == 0) getString(R.string.trashed)
            else getString(R.string.trashed_playlist_warning, failures),
            Toast.LENGTH_LONG).show()
        reportBackupStatus(backupStatus)
    }

    private fun removeFromList(file: MusicFile) {
        val excluded = Prefs.loadExcluded(this).toMutableSet()
        excluded.add(file.uri)
        val backupStatus = Prefs.saveExcluded(this, excluded)
        loadAndDisplayFromPrefs()
        playlistViewFiles = playlistViewFiles?.filter { it.uri != file.uri }
        if (playlistViewFiles != null) {
            renderCurrentList()
        }
        Toast.makeText(this, R.string.removed_from_list, Toast.LENGTH_SHORT).show()
        reportBackupStatus(backupStatus)
    }

    private fun addToPlaylist(file: MusicFile) {
        val playlistDir = getPublicPlaylistDirectory() ?: return
        playlistDir.mkdirs()
        val existing = playlistDir.listFiles { candidate ->
            candidate.extension.lowercase(Locale.ROOT) in setOf("m3u", "m3u8")
        }?.sortedBy { it.name } ?: emptyList()

        val options = mutableListOf(getString(R.string.new_playlist))
        existing.forEach { options.add(it.nameWithoutExtension) }

        AlertDialog.Builder(this)
            .setTitle(R.string.action_add_to_playlist)
            .setItems(options.toTypedArray()) { _, which ->
                if (which == 0) {
                    promptNewPlaylistName(file, playlistDir)
                } else {
                    appendToPlaylist(file, existing[which - 1])
                }
            }
            .show()
    }

    private fun promptNewPlaylistName(file: MusicFile, dir: File) {
        val input = EditText(this).apply { hint = getString(R.string.playlist_name_hint) }
        AlertDialog.Builder(this)
            .setTitle(R.string.new_playlist)
            .setView(input)
            .setPositiveButton(R.string.action_create) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    appendToPlaylist(file, File(dir, "$name.m3u"))
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun appendToPlaylist(file: MusicFile, playlist: File) {
        try {
            val entryPath = file.path
            val playlistLine = if (entryPath != null) {
                runCatching {
                    playlist.parentFile?.toPath()?.relativize(File(entryPath).toPath())?.toString()
                }.getOrNull() ?: entryPath
            } else {
                file.uri
            }
            val entry = "#EXTINF:-1,${file.name}\n$playlistLine\n"
            if (!playlist.exists()) {
                playlist.writeText("#EXTM3U\n$entry")
            } else {
                val separator = if (playlist.length() > 0L && !endsWithLineBreak(playlist)) "\n" else ""
                playlist.appendText("$separator$entry")
            }
            MediaScannerConnection.scanFile(this, arrayOf(playlist.absolutePath), null, null)
            loadAndDisplayFromPrefs()
            Toast.makeText(
                this,
                getString(R.string.added_to_playlist, playlist.nameWithoutExtension),
                Toast.LENGTH_SHORT
            ).show()
        } catch (_: Exception) {
            Toast.makeText(this, R.string.error_playlist, Toast.LENGTH_SHORT).show()
        }
    }

    private fun endsWithLineBreak(file: File): Boolean {
        return RandomAccessFile(file, "r").use { playlist ->
            playlist.seek(playlist.length() - 1L)
            playlist.readByte().toInt().toChar() == '\n'
        }
    }

    private fun ensureServiceStarted() {
        val intent = Intent(this, MusicService::class.java)
        startForegroundService(intent)
        bindPlaybackService()
    }

    private fun openPlaylistView(file: MusicFile) {
        val resolved = resolveM3u(file)
        if (resolved.isEmpty()) {
            Toast.makeText(this, R.string.m3u_empty, Toast.LENGTH_SHORT).show()
            return
        }
        playlistViewFiles = resolved
        playlistViewTitle = getString(R.string.playlist_view_title, file.name)
        renderCurrentList()
    }

    private fun closePlaylistView() {
        playlistViewFiles = null
        playlistViewTitle = null
        renderCurrentList()
    }

    private fun maybePlayShuffleAll() {
        if (!shouldPlayShuffleAll || !bound) return
        val allFiles = libraryAudioFiles.shuffled(Random())
        if (allFiles.isEmpty()) return
        shouldPlayShuffleAll = false
        ensureServiceStarted()
        musicService?.play(allFiles.first(), allFiles)
    }

    private fun migratePrivatePlaylists() {
        val privateDir = getExternalFilesDir(LEGACY_PLAYLIST_DIR) ?: return
        val publicDir = getPublicPlaylistDirectory() ?: return
        val privateFiles = privateDir.listFiles { file ->
            file.extension.lowercase(Locale.ROOT) in setOf("m3u", "m3u8")
        } ?: return
        publicDir.mkdirs()

        val migratedPaths = mutableListOf<String>()
        privateFiles.forEach { source ->
            val destination = File(publicDir, source.name)
            if (!destination.exists()) {
                runCatching { source.copyTo(destination) }
                    .onSuccess { migratedPaths.add(destination.absolutePath) }
            }
        }

        if (migratedPaths.isNotEmpty()) {
            MediaScannerConnection.scanFile(this, migratedPaths.toTypedArray(), null, null)
        }
    }

    private fun getPublicPlaylistDirectory(): File? {
        val musicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
        return if (musicDir.exists() || musicDir.mkdirs()) musicDir else null
    }

    private fun playlistFile(file: File): MusicFile = MusicFile(
        id = file.absolutePath.hashCode().toLong(),
        name = file.name,
        uri = Uri.fromFile(file).toString(),
        path = file.absolutePath,
        size = file.length(),
        lastModified = file.lastModified() / 1000L,
        isM3u = true
    )

    private fun resolvePlaylistEntry(
        rawLine: String,
        baseDir: File?,
        libraryByPath: Map<String, MusicFile>,
        libraryByUri: Map<String, MusicFile>,
        index: Int,
        pendingTitle: String?
    ): MusicFile? {
        libraryByUri[rawLine]?.let {
            return it.copy(id = index.toLong(), name = pendingTitle ?: it.name)
        }

        val resolvedPath = when {
            rawLine.startsWith("content://") -> null
            rawLine.startsWith("file://") -> Uri.parse(rawLine).path
            File(rawLine).isAbsolute -> rawLine
            baseDir != null -> File(baseDir, rawLine).path
            else -> rawLine
        }

        val normalizedPath = resolvedPath?.let { path ->
            runCatching { File(path).canonicalPath }.getOrDefault(path)
        }
        if (normalizedPath != null) {
            libraryByPath[normalizedPath]?.let {
                return it.copy(id = index.toLong(), name = pendingTitle ?: it.name)
            }

            val resolvedFile = File(normalizedPath)
            if (resolvedFile.exists()) {
                return MusicFile(
                    id = index.toLong(),
                    name = pendingTitle ?: resolvedFile.name,
                    uri = Uri.fromFile(resolvedFile).toString(),
                    path = normalizedPath,
                    size = resolvedFile.length(),
                    lastModified = resolvedFile.lastModified() / 1000L
                )
            }
        }

        return null
    }

    private fun hasMediaReadPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, storagePermission()) == PackageManager.PERMISSION_GRANTED
    }

    private fun hasManageExternalStoragePermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()
    }

    private fun requestManageExternalStoragePermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val intent = Intent(
            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            Uri.parse("package:$packageName")
        )
        manageStoragePermissionLauncher.launch(intent)
    }

    private fun storagePermission(): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
    }
}
