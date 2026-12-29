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

data class Msg(val fromUser: Boolean, val text: String, val info: String = "")

class ChatVm(app: Application) : AndroidViewModel(app) {
    private val engine = AiChat.getInferenceEngine(app)
    private val dir = File(app.filesDir, "models").apply { mkdirs() }
    private var job: Job? = null

    var models by mutableStateOf(scan()); private set
    var current by mutableStateOf<File?>(null); private set
    var status by mutableStateOf<String?>(null); private set
    var generating by mutableStateOf(false); private set
    val chat = mutableStateListOf<Msg>()

    private fun scan() = dir.listFiles { f -> !f.name.endsWith(".part") }.orEmpty().sorted()

    private fun task(label: String, block: suspend () -> Unit) {
        status = label
        viewModelScope.launch {
            job?.cancelAndJoin()
            try { block() } catch (e: Exception) {
                chat += Msg(false, "Не получилось: ${e.message ?: "модель не поддерживается или повреждена"}")
            }
            models = scan()
            status = null
        }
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
        var name = "model.gguf"
        var size = 0L
        resolver.query(uri, null, null, null, null)?.use {
            if (it.moveToFirst()) {
                name = it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
                size = it.getLong(it.getColumnIndexOrThrow(OpenableColumns.SIZE))
            }
        }
        val part = File(dir, "$name.part")
        try {
            resolver.openInputStream(uri)!!.use { input ->
                val head = input.readNBytes(4)
                require(String(head) == "GGUF") { "это не GGUF-файл" }
                part.outputStream().use { out ->
                    out.write(head)
                    val buf = ByteArray(1 shl 20)
                    var done = 4L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (size > 0) status = "Копирую модель: ${done * 100 / size}%"
                    }
                }
            }
            return File(dir, name).also { check(part.renameTo(it)) { "не удалось сохранить файл" } }
        } finally {
            part.delete()
        }
    }

    fun send(text: String) {
        chat += Msg(true, text)
        chat += Msg(false, "")
        generating = true
        job = viewModelScope.launch {
            var count = 0
            var start = 0L
            try {
                engine.sendUserPrompt(text).collect {
                    if (count++ == 0) start = System.nanoTime()
                    chat[chat.lastIndex] = chat.last().copy(text = chat.last().text + it)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                chat += Msg(false, "Ошибка генерации: ${e.message}")
            } finally {
                generating = false
                if (count > 1) {
                    val speed = (count - 1) * 1e9 / (System.nanoTime() - start)
                    chat[chat.lastIndex] = chat.last().copy(info = "%.1f ток/с".format(speed))
                }
            }
        }
    }

    fun stop() { job?.cancel() }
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
    val idle = vm.status == null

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
                        vm.current?.let { f ->
                            item("Новый чат") { vm.load(f) }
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
