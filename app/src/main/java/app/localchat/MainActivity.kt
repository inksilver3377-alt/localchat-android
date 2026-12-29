package app.localchat

import android.app.Application
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.arm.aichat.AiChat
import com.arm.aichat.InferenceEngine.State
import kotlinx.coroutines.*
import java.io.File
import java.io.IOException
import java.util.UUID

data class Msg(val fromUser: Boolean, val text: String, val info: String = "")

class ChatVm(app: Application) : AndroidViewModel(app) {
    private val engine = AiChat.getInferenceEngine(app)
    private val dir = File(app.filesDir, "models").apply { mkdirs() }
    private var generationJob: Job? = null
    private var operationJob: Job? = null

    var models by mutableStateOf(scan()); private set
    var current by mutableStateOf<File?>(null); private set
    var status by mutableStateOf<String?>(null); private set
    var generating by mutableStateOf(false); private set
    val chat = mutableStateListOf<Msg>()

    private fun scan() = dir.listFiles { f ->
        f.isFile && f.extension.equals("gguf", ignoreCase = true)
    }.orEmpty().sortedBy { it.name.lowercase() }

    private fun task(label: String, block: suspend () -> Unit) {
        val previous = operationJob
        val next = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                previous?.cancelAndJoin()
                generationJob?.cancelAndJoin()
                generating = false
                status = label
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                chat += Msg(false, "Не получилось: ${e.message ?: "модель не поддерживается или повреждена"}")
            } finally {
                if (operationJob === coroutineContext[Job]) {
                    models = scan()
                    status = null
                }
            }
        }
        operationJob = next
        status = label
        next.start()
    }

    private suspend fun unload() = withContext(Dispatchers.IO) {
        val s = engine.state.value
        if (s is State.ModelReady || s is State.Error) engine.cleanUp()
        current = null
    }

    private suspend fun open(file: File) {
        status = "Загружаю модель…"
        chat.clear()
        unload()
        engine.loadModel(file.path)
        current = file
    }

    fun load(file: File) = task("Загружаю модель…") { open(file) }

    fun delete() = task("Удаляю…") {
        val file = current
        unload()
        file?.delete()
        chat.clear()
    }

    fun import(uri: Uri) = task("Копирую модель…") {
        val file = withContext(Dispatchers.IO) { copy(uri) }
        open(file)
    }

    private fun copy(uri: Uri): File {
        val resolver = getApplication<Application>().contentResolver
        var displayName = "model.gguf"
        var size = 0L
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameColumn >= 0) cursor.getString(nameColumn)?.takeIf { it.isNotBlank() }?.let {
                    displayName = it
                }
                val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) size = cursor.getLong(sizeColumn)
            }
        }

        // Provider display names are untrusted; prevent path traversal and unsafe file names.
        displayName = displayName.replace('\\', '/').substringAfterLast('/').trim()
        displayName = displayName
            .filterNot { it.isISOControl() }
            .replace(Regex("[<>:\\\"|?*]"), "_")
            .take(115)
            .ifBlank { "model" }
        if (!displayName.endsWith(".gguf", ignoreCase = true)) displayName += ".gguf"

        val part = File(dir, ".${UUID.randomUUID()}.part")
        try {
            val input = resolver.openInputStream(uri)
                ?: throw IOException("не удалось открыть выбранный файл")
            input.use { source ->
                // Avoid InputStream.readNBytes(), which is unavailable on Android 11.
                val header = ByteArray(4)
                var headerSize = 0
                while (headerSize < header.size) {
                    val count = source.read(header, headerSize, header.size - headerSize)
                    if (count < 0) break
                    headerSize += count
                }
                require(headerSize == 4 && String(header, Charsets.US_ASCII) == "GGUF") {
                    "это не GGUF-файл"
                }
                part.outputStream().buffered().use { output ->
                    output.write(header)
                    val buffer = ByteArray(1 shl 20)
                    var copied = 4L
                    while (true) {
                        val count = source.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        copied += count
                        if (size > 0L) {
                            val percent = (copied * 100 / size).coerceIn(0L, 99L)
                            status = "Копирую модель: ${percent}%"
                        }
                    }
                }
            }

            val baseName = displayName.dropLast(5)
            var destination = File(dir, "$baseName.gguf")
            var suffix = 2
            while (destination.exists()) {
                destination = File(dir, "$baseName ($suffix).gguf")
                suffix++
            }
            if (!part.renameTo(destination)) throw IOException("не удалось сохранить файл модели")
            return destination
        } finally {
            part.delete()
        }
    }

    fun send(text: String) {
        val prompt = text.trim()
        if (prompt.isEmpty() || current == null || generating || status != null) return

        chat += Msg(true, prompt)
        chat += Msg(false, "")
        val assistantIndex = chat.lastIndex
        generating = true
        generationJob = viewModelScope.launch {
            var chunks = 0
            var start = 0L
            try {
                engine.sendUserPrompt(prompt).collect { chunk ->
                    if (chunks++ == 0) start = System.nanoTime()
                    if (assistantIndex in chat.indices) {
                        chat[assistantIndex] = chat[assistantIndex].copy(
                            text = chat[assistantIndex].text + chunk
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (assistantIndex in chat.indices) {
                    chat[assistantIndex] = chat[assistantIndex].copy(
                        text = chat[assistantIndex].text.ifBlank { "Ошибка генерации: ${e.message}" }
                    )
                }
            } finally {
                generating = false
                if (chunks > 1 && assistantIndex in chat.indices) {
                    val elapsed = (System.nanoTime() - start).coerceAtLeast(1L)
                    val speed = (chunks - 1) * 1e9 / elapsed
                    chat[assistantIndex] = chat[assistantIndex].copy(info = "%.1f ток/с".format(speed))
                }
            }
        }
    }

    fun stop() {
        generationJob?.cancel()
    }

    fun newChat() {
        chat.clear()
    }

    override fun onCleared() {
        generationJob?.cancel()
        operationJob?.cancel()
        super.onCleared()
    }
}

class MainActivity : ComponentActivity() {
    private val vm: ChatVm by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val colors = if (isSystemInDarkTheme()) dynamicDarkColorScheme(this)
                         else dynamicLightColorScheme(this)
            MaterialTheme(colors) { ChatScreen(vm) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(vm: ChatVm) {
    var input by remember { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        it?.let(vm::import)
    }
    val add = { picker.launch(arrayOf("*/*")) }
    val idle = vm.status == null && !vm.generating

    Scaffold(
        modifier = Modifier.imePadding(),
        topBar = {
            TopAppBar(
                title = { Text(vm.current?.name ?: "Локальный чат", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                actions = {
                    TextButton({ menu = true }, enabled = idle) { Text("Модели") }
                    DropdownMenu(menu, { menu = false }) {
                        @Composable fun item(label: String, action: () -> Unit) =
                            DropdownMenuItem({ Text(label) }, { menu = false; action() })
                        vm.models.forEach { f -> item(f.name) { vm.load(f) } }
                        item("Добавить .gguf…", add)
                        vm.current?.let {
                            item("Новый чат") { vm.newChat() }
                            item("Удалить эту модель") { vm.delete() }
                        }
                    }
                }
            )
        },
        bottomBar = {
            Row(Modifier.navigationBarsPadding().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    input, { if (it.length <= 4000) input = it },
                    Modifier.weight(1f), placeholder = { Text("Сообщение") }, maxLines = 5
                )
                Spacer(Modifier.width(8.dp))
                if (vm.generating) FilledTonalButton(vm::stop) { Text("Стоп") }
                else Button(
                    { vm.send(input.trim()); input = "" },
                    enabled = idle && vm.current != null && input.isNotBlank()
                ) { Text("Отправить") }
            }
        }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            vm.status?.let {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text(it, Modifier.padding(16.dp))
            }
            if (vm.chat.isEmpty() && vm.current == null && idle) {
                Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text("Модель работает прямо на телефоне, без интернета.", style = MaterialTheme.typography.headlineSmall)
                    Text("Выберите .gguf-файл или модель из меню «Модели». Для начала подойдёт 0,5–2 ГБ в квантовании Q4_K_M.")
                    Button(add) { Text("Добавить .gguf") }
                }
            }
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(), reverseLayout = true,
                contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(vm.chat.asReversed()) { m ->
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = if (m.fromUser) Alignment.End else Alignment.Start) {
                        Surface(
                            color = if (m.fromUser) MaterialTheme.colorScheme.primaryContainer
                                    else MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(16.dp)
                        ) {
                            SelectionContainer { Text(m.text.ifEmpty { "…" }, Modifier.padding(12.dp)) }
                        }
                        if (m.info.isNotEmpty()) Text(m.info, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}
