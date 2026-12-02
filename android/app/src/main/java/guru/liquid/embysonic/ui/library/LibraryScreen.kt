package guru.liquid.embysonic.ui.library

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import guru.liquid.embysonic.data.emby.AudioLibrary
import guru.liquid.embysonic.data.emby.DetailKind
import guru.liquid.embysonic.data.emby.LibraryItem
import guru.liquid.embysonic.data.emby.LibraryKind
import guru.liquid.embysonic.ui.brand.LiquidWaveLogo

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    contentPadding: PaddingValues = PaddingValues(),
    onOpenItem: (itemId: String, title: String, detailKind: DetailKind) -> Unit = { _, _, _ -> },
    onOpenNowPlaying: () -> Unit = {},
    onOpenSearch: () -> Unit = {},
    availableLibraries: List<AudioLibrary> = emptyList(),
    selectedLibraryId: String? = null,
    onSelectLibrary: (AudioLibrary) -> Unit = {},
    viewModel: LibraryViewModel = hiltViewModel(),
) {
    // Saveable so popping back from a detail screen restores the tab the user
    // left from (plain remember resets to Artists on every return).
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val listView by viewModel.listView.collectAsStateWithLifecycle()
    val selectionMode by viewModel.selectionMode.collectAsStateWithLifecycle()
    val selectedIds by viewModel.selectedIds.collectAsStateWithLifecycle()
    val refreshing by viewModel.refreshing.collectAsStateWithLifecycle()
    val tabTitles = viewModel.tabTitles
    val isMusic = viewModel.kind == LibraryKind.MUSIC
    val canMakePlaylistFromSelection = isMusic && selectedTab < 2
    val placeholderBook = !isMusic
    val selectedLibrary = availableLibraries.firstOrNull { it.id == selectedLibraryId }
        ?: availableLibraries.firstOrNull()

    val snackbarHostState = remember { SnackbarHostState() }
    var showNameDialog by remember { mutableStateOf(false) }
    var showLibraryPicker by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        viewModel.messages.collect { snackbarHostState.showSnackbar(it) }
    }
    LaunchedEffect(Unit) {
        viewModel.openNowPlaying.collect { onOpenNowPlaying() }
    }
    // Selection is per-tab (albums vs artists differ); leaving a tab clears it.
    LaunchedEffect(selectedTab) {
        viewModel.exitSelection()
        viewModel.loadTab(selectedTab)
    }

    Scaffold(
        modifier = Modifier.padding(bottom = contentPadding.calculateBottomPadding()),
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            if (selectionMode) {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = viewModel::exitSelection) {
                            Icon(Icons.Default.Close, contentDescription = "Cancel selection")
                        }
                    },
                    title = { Text("${selectedIds.size} selected") },
                    actions = {
                        IconButton(
                            onClick = { showNameDialog = true },
                            enabled = selectedIds.isNotEmpty(),
                        ) {
                            Icon(Icons.Default.Check, contentDescription = "Create playlist")
                        }
                    },
                )
            } else {
                TopAppBar(
                    navigationIcon = {
                        LiquidWaveLogo(
                            modifier = Modifier.size(40.dp),
                        )
                    },
                    title = {
                        if (availableLibraries.size > 1) {
                            TextButton(onClick = { showLibraryPicker = true }) {
                                Text(
                                    text = selectedLibrary?.name?.ifBlank { viewModel.title }
                                        ?: viewModel.title,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Icon(
                                    Icons.Default.ArrowDropDown,
                                    contentDescription = "Choose ${viewModel.title.lowercase()} library",
                                )
                            }
                        } else {
                            Text(viewModel.title)
                        }
                    },
                    actions = {
                        ViewToggleAction(listView = listView, onToggle = viewModel::toggleListView)
                        if (canMakePlaylistFromSelection) {
                            IconButton(onClick = viewModel::enterSelection) {
                                Icon(
                                    Icons.AutoMirrored.Filled.PlaylistAdd,
                                    contentDescription = "Make playlist",
                                )
                            }
                        }
                        IconButton(onClick = onOpenSearch) {
                            Icon(Icons.Default.Search, contentDescription = "Search")
                        }
                        // TODO(M2+): sort/filter overflow.
                        IconButton(onClick = {}) { Icon(Icons.Default.MoreVert, contentDescription = "More") }
                    },
                )
            }
        },
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            PrimaryTabRow(selectedTabIndex = selectedTab) {
                tabTitles.forEachIndexed { index, title ->
                    Tab(
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                        text = { Text(title) },
                    )
                }
            }
            // Tab 0 = Artists/Authors, Tab 1 = Albums/Books. Tapping a cell drills down,
            // or toggles selection while building a playlist.
            val detailKind = viewModel.kind.detailKindFor(selectedTab)
            val tabState = when (selectedTab) {
                0 -> state.artists
                1 -> state.albums
                else -> state.genres
            }
            // Each tab owns its scroll state. Without the holder both tabs flow
            // through one composable slot and share a single LazyGrid/List state,
            // so Albums inherits Artists' scroll offset (and vice versa).
            val tabStateHolder = rememberSaveableStateHolder()
            PullToRefreshBox(
                isRefreshing = refreshing,
                onRefresh = { viewModel.refreshTab(selectedTab) },
                modifier = Modifier.fillMaxSize(),
            ) {
            tabStateHolder.SaveableStateProvider(key = "library_tab_$selectedTab") {
                StateContent(tabState) { items ->
                    val onClick = { item: LibraryItem ->
                        if (selectionMode) viewModel.toggleSelected(item.id)
                        else onOpenItem(item.id, item.title, detailKind)
                    }
                    val onPlay = if (selectionMode) {
                        null
                    } else {
                        { item: LibraryItem ->
                            viewModel.playCollection(item, detailKind)
                        }
                    }
                    val selection = if (selectionMode) selectedIds else emptySet()
                    if (listView) {
                        CollectionList(items, placeholderBook, onClick, selection, onPlay)
                    } else {
                        CardGrid(items, placeholderBook, onClick, selection, onPlay)
                    }
                }
            }
            }
        }
    }

    if (showNameDialog) {
        val defaultName = "New playlist"
        var name by remember { mutableStateOf(defaultName) }
        AlertDialog(
            onDismissRequest = { showNameDialog = false },
            title = { Text("Save playlist") },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    singleLine = true,
                    label = { Text("Name") },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showNameDialog = false
                    viewModel.createPlaylistFromSelection(
                        name.ifBlank { defaultName },
                        areAlbums = selectedTab == 1,
                    )
                }) { Text("Create") }
            },
            dismissButton = {
                TextButton(onClick = { showNameDialog = false }) { Text("Cancel") }
            },
        )
    }

    if (showLibraryPicker) {
        ModalBottomSheet(onDismissRequest = { showLibraryPicker = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(bottom = 16.dp),
            ) {
                Text(
                    text = "Choose ${viewModel.title.lowercase()} library",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
                )
                availableLibraries.forEach { library ->
                    val selected = library.id == selectedLibrary?.id
                    ListItem(
                        headlineContent = {
                            Text(library.name.ifBlank { viewModel.title })
                        },
                        leadingContent = {
                            RadioButton(selected = selected, onClick = null)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                showLibraryPicker = false
                                onSelectLibrary(library)
                            },
                    )
                }
            }
        }
    }
}

/** Which drill-down a tapped cell opens, given the library kind and tab index. */
private fun LibraryKind.detailKindFor(tab: Int): DetailKind = when (this) {
    LibraryKind.MUSIC -> when (tab) {
        0 -> DetailKind.ARTIST_ALBUMS
        1 -> DetailKind.ALBUM_TRACKS
        else -> DetailKind.GENRE_TRACKS
    }
    LibraryKind.AUDIOBOOKS -> if (tab == 0) DetailKind.AUTHOR_BOOKS else DetailKind.BOOK_CHAPTERS
}
