package com.example.audiobook

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.audiobook.data.BookImporter
import com.example.audiobook.data.BookMeta
import com.example.audiobook.data.BookStorage
import com.example.audiobook.player.PlaybackService
import com.example.audiobook.player.PlayerBus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                App()
            }
        }
    }
}

class LibraryViewModel(app: Application) : AndroidViewModel(app) {
    private val storage = BookStorage(app)

    private val _books = MutableStateFlow<List<BookMeta>>(emptyList())
    val books: StateFlow<List<BookMeta>> = _books

    private val _importing = MutableStateFlow(false)
    val importing: StateFlow<Boolean> = _importing

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message

    init {
        refresh()
    }

    private fun refresh() {
        viewModelScope.launch { _books.value = withContext(Dispatchers.IO) { storage.list() } }
    }

    fun clearMessage() {
        _message.value = null
    }

    fun import(uri: Uri) {
        viewModelScope.launch {
            _importing.value = true
            try {
                val book = withContext(Dispatchers.IO) {
                    BookImporter.import(getApplication(), uri).also { storage.save(it) }
                }
                refresh()
                _message.value = "Добавлено: ${book.title}"
            } catch (e: Exception) {
                _message.value = "Не удалось импортировать: ${e.message}"
            } finally {
                _importing.value = false
            }
        }
    }

    fun delete(id: String) {
        if (PlayerBus.state.value.bookId == id) {
            PlaybackService.send(getApplication(), PlaybackService.ACTION_STOP)
        }
        viewModelScope.launch {
            withContext(Dispatchers.IO) { storage.delete(id) }
            refresh()
        }
    }
}

@Composable
fun App(vm: LibraryViewModel = viewModel()) {
    val ctx = LocalContext.current
    var showPlayer by rememberSaveable { mutableStateOf(false) }

    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    if (showPlayer) {
        BackHandler { showPlayer = false }
        PlayerScreen(onBack = { showPlayer = false })
    } else {
        LibraryScreen(vm, onOpen = { id ->
            PlaybackService.send(ctx, PlaybackService.ACTION_OPEN) {
                putExtra(PlaybackService.EXTRA_BOOK_ID, id)
            }
            showPlayer = true
        })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(vm: LibraryViewModel, onOpen: (String) -> Unit) {
    val books by vm.books.collectAsStateWithLifecycle()
    val importing by vm.importing.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.import(uri)
    }

    LaunchedEffect(message) {
        message?.let {
            snackbar.showSnackbar(it)
            vm.clearMessage()
        }
    }

    Scaffold(
        topBar = { TopAppBar(title = { Text("Аудиокниги") }) },
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { picker.launch(arrayOf("*/*")) },
                icon = { Text("＋") },
                text = { Text("Добавить книгу") },
            )
        },
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            if (importing) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (books.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Добавьте книгу в формате FB2 или EPUB", modifier = Modifier.padding(24.dp))
                }
            } else {
                LazyColumn {
                    items(books, key = { it.id }) { b ->
                        ListItem(
                            headlineContent = { Text(b.title) },
                            supportingContent = { if (b.author.isNotBlank()) Text(b.author) },
                            trailingContent = { TextButton(onClick = { vm.delete(b.id) }) { Text("Удалить") } },
                            modifier = Modifier.clickable { onOpen(b.id) },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val s by PlayerBus.state.collectAsStateWithLifecycle()
    var showChapters by remember { mutableStateOf(false) }

    fun cmd(action: String, extra: Intent.() -> Unit = {}) = PlaybackService.send(ctx, action, extra)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(s.title.ifEmpty { "Загрузка…" }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { TextButton(onClick = onBack) { Text("←") } },
                actions = { TextButton(onClick = { showChapters = true }) { Text("Главы") } },
            )
        },
    ) { pad ->
        Column(
            Modifier.padding(pad).padding(16.dp).fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (s.author.isNotBlank()) Text(s.author, style = MaterialTheme.typography.bodyMedium)
            Text(
                s.chapterTitles.getOrNull(s.chapter).orEmpty(),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            LinearProgressIndicator(
                progress = { if (s.paragraphCount > 0) (s.paragraph + 1f) / s.paragraphCount else 0f },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                "Абзац ${s.paragraph + 1} из ${s.paragraphCount}",
                style = MaterialTheme.typography.labelMedium,
            )

            Card(Modifier.weight(1f).fillMaxWidth()) {
                Text(
                    s.currentText,
                    modifier = Modifier.padding(16.dp).verticalScroll(rememberScrollState()),
                    style = MaterialTheme.typography.bodyLarge,
                )
            }

            s.error?.let { err ->
                Text(err, color = MaterialTheme.colorScheme.error)
                Button(onClick = {
                    runCatching {
                        ctx.startActivity(
                            Intent("com.android.settings.TTS_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }) { Text("Настройки синтеза речи") }
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = { cmd(PlaybackService.ACTION_PREV_CHAPTER) }) { Text("⏮", fontSize = 24.sp) }
                IconButton(onClick = { cmd(PlaybackService.ACTION_PREV) }) { Text("⏪", fontSize = 24.sp) }
                FilledIconButton(onClick = { cmd(PlaybackService.ACTION_TOGGLE) }, modifier = Modifier.size(64.dp)) {
                    Text(if (s.playing) "⏸" else "▶", fontSize = 28.sp)
                }
                IconButton(onClick = { cmd(PlaybackService.ACTION_NEXT) }) { Text("⏩", fontSize = 24.sp) }
                IconButton(onClick = { cmd(PlaybackService.ACTION_NEXT_CHAPTER) }) { Text("⏭", fontSize = 24.sp) }
            }

            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(0.8f, 1f, 1.25f, 1.5f, 2f).forEach { sp ->
                    FilterChip(
                        selected = s.speed == sp,
                        onClick = { cmd(PlaybackService.ACTION_SPEED) { putExtra(PlaybackService.EXTRA_SPEED, sp) } },
                        label = { Text("${sp}x") },
                    )
                }
            }
        }
    }

    if (showChapters) {
        AlertDialog(
            onDismissRequest = { showChapters = false },
            confirmButton = { TextButton(onClick = { showChapters = false }) { Text("Закрыть") } },
            title = { Text("Главы") },
            text = {
                LazyColumn {
                    itemsIndexed(s.chapterTitles) { i, t ->
                        Text(
                            t,
                            fontWeight = if (i == s.chapter) FontWeight.Bold else FontWeight.Normal,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    cmd(PlaybackService.ACTION_SEEK) { putExtra(PlaybackService.EXTRA_CHAPTER, i) }
                                    showChapters = false
                                }
                                .padding(vertical = 12.dp),
                        )
                    }
                }
            },
        )
    }
}
