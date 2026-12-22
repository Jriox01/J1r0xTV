package tv.j1r0x.app.ui.navigation

import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import tv.j1r0x.app.data.api.*

@Composable
fun SourceSettings(store: SourceStore, refresh: () -> Unit) {
    if (Build.VERSION.SDK_INT < 23) {
        Text("Для защищённого хранения источников требуется Android 6 или новее")
        return
    }
    val scope = rememberCoroutineScope()
    var list by remember { mutableStateOf<List<SourceConfiguration>?>(null) }
    var draft by remember { mutableStateOf<SourceConfiguration?>(null) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf<SourceConfiguration?>(null) }
    LaunchedEffect(store) {
        try { list = store.read() }
        catch (_: Exception) { message = "Не удалось открыть защищённое хранилище" }
    }
    fun runTask(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = "Подождите…"
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = "Не удалось выполнить операцию" }
            finally { busy = false }
        }
    }
    suspend fun persist(updated: List<SourceConfiguration>) {
        store.save(updated)
        list = updated
        draft = null
        message = "Сохранено"
    }
    val context = LocalContext.current
    var image by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runTask {
            try {
                val imported = withContext(Dispatchers.IO) {
                    require(uri.scheme == "content")
                    requireNotNull(context.contentResolver.openInputStream(uri)).use { SourceImport.read(it,image) }
                }
                draft = imported
                message = "Проверьте адрес и название. Данные доступа вводятся на устройстве."
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { message = "Не удалось прочитать QR или JSON v1. Проверьте формат и отсутствие секретов." }
        }
    }
    fun choose(qr: Boolean) {
        image = qr
        try { picker.launch(if (qr) arrayOf("image/png","image/jpeg") else arrayOf("application/json","text/plain","application/octet-stream")) }
        catch (_: android.content.ActivityNotFoundException) { message = "Нет системного выбора файлов. Используйте ручной ввод." }
    }
    val edit = draft
    BackHandler(edit != null) { if (!busy) { draft = null; message = "" } }
    Column(Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Источники контента", style = MaterialTheme.typography.headlineSmall)
        Text(message)
        val rows = list ?: return@Column
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (edit == null) {
                Row {
                    Button({ draft = SourceConfiguration(); message = "" }, enabled = !busy) { Text("Добавить API") }
                    TextButton(refresh, enabled = !busy) { Text("Обновить каталог") }
                }
                Row {
                    TextButton({ choose(true) }, enabled = !busy) { Text("QR из изображения") }
                    TextButton({ choose(false) }, enabled = !busy) { Text("Импорт JSON") }
                }
                rows.forEachIndexed { i, source ->
                    Text("${i+1}. ${source.name}")
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        TextButton({ draft = source; message = "" }, enabled = !busy) { Text("Изменить") }
                        TextButton({ runTask {
                            persist(rows.map { if (it == source) it.copy(enabled = !it.enabled) else it })
                        } }, enabled = !busy) { Text(if (source.enabled) "Отключить" else "Включить") }
                        TextButton({ runTask { persist(listOf(source) + (rows - source)) } }, enabled = !busy && i > 0) { Text("На первое место") }
                        TextButton({ remove = source }, enabled = !busy) { Text("Удалить") }
                    }
                }
            } else {
                Text("J1ROX Universal Media API v1")
                OutlinedTextField(edit.name,{ draft = edit.copy(name = it) },enabled = !busy,label = { Text("Название") },singleLine = true)
                OutlinedTextField(edit.base,{ draft = edit.copy(base = it.trim(),secret = "",login = "") },enabled = !busy,label = { Text("HTTPS Base URL") },singleLine = true)
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    Auth.entries.forEach { mode ->
                        FilterChip(edit.auth == mode,{ draft = edit.copy(auth = mode,login = "",secret = "") },
                            { Text(listOf("Без авторизации","Bearer","API Key","Basic")[mode.ordinal]) },enabled = !busy)
                    }
                }
                if (edit.auth == Auth.BASIC)
                    OutlinedTextField(edit.login,{ draft = edit.copy(login = it) },enabled = !busy,label = { Text("Логин") },singleLine = true)
                if (edit.auth != Auth.NONE)
                    OutlinedTextField(edit.secret,{ draft = edit.copy(secret = it) },enabled = !busy,
                        label = { Text(if (edit.auth == Auth.BASIC) "Пароль" else "Ключ или токен") },
                        singleLine = true,visualTransformation = PasswordVisualTransformation())
                Row {
                    listOf(false,true).forEach { save ->
                        Button({ runTask {
                            try { edit.request("info") }
                            catch (e: IllegalArgumentException) { message = e.message ?: "Проверьте поля"; return@runTask }
                            val status = try { UniversalApi.verify(edit) }
                            catch (e: CancellationException) { throw e }
                            catch (e: IllegalStateException) { message = e.message ?: "Ошибка API"; return@runTask }
                            catch (_: Exception) { message = "Проверьте поля и формат каталога"; return@runTask }
                            if (save) persist(if (rows.any { it.id == edit.id })
                                rows.map { if (it.id == edit.id) edit else it } else rows + edit)
                            message = if (save) "Сохранено • $status" else status
                        } },enabled = !busy) { Text(if (save) "Сохранить" else "Проверить подключение") }
                    }
                    TextButton({ draft = null; message = "" },enabled = !busy) { Text("Отмена") }
                }
            }
        }
        remove?.let { source ->
            AlertDialog(onDismissRequest = { remove = null },title = { Text("Удалить ${source.name}?") },
                confirmButton = { Button({ remove = null; runTask { persist(rows - source) } }) { Text("Удалить") } },
                dismissButton = { TextButton({ remove = null }) { Text("Отмена") } })
        }
    }
}
