package io.github.xororz.localdream.ui.screens

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.system.Os
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.xororz.localdream.R
import io.github.xororz.localdream.data.DitEngine
import io.github.xororz.localdream.data.Model
import io.github.xororz.localdream.data.ModelRepository
import io.github.xororz.localdream.data.ModelStorage
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * One DiT model type the import dialog offers. [marker] is the file the model
 * scanner looks for; [needsVision] types also load llm_vision.gguf.
 */
data class DitImportKind(
    val ditKind: String,
    val label: String,
    val marker: String,
    val needsVision: Boolean = false,
)

val DIT_IMPORT_KINDS = listOf(
    DitImportKind("animadit", "Anima", "ANIMA_DIT"),
    DitImportKind("zimage", "Z-Image", "ZIMAGE"),
    DitImportKind("klein", "FLUX.2 Klein", "KLEIN"),
    DitImportKind("qwen21", "Qwen Image 2.1", "QWEN_IMAGE_2_1", needsVision = true),
    DitImportKind("krea2turbo", "Krea 2 Turbo", "KREA_2_TURBO", needsVision = true),
)

/** The files a DiT model directory holds besides the DiT weights. */
enum class DitSupportFile(val fileName: String) {
    LLM("llm.gguf"),
    LLM_VISION("llm_vision.gguf"),
    VAE("vae.safetensors"),
    TOKENIZER("tokenizer.json"),
}

private fun supportFilesFor(kind: DitImportKind): List<DitSupportFile> = buildList {
    add(DitSupportFile.LLM)
    if (kind.needsVision) add(DitSupportFile.LLM_VISION)
    add(DitSupportFile.VAE)
    add(DitSupportFile.TOKENIZER)
}

/**
 * Another installed model of the same type (built-in or imported) that already
 * has [file], so the user only has to pick the DiT weights for a fine-tune.
 */
internal fun findReusableFile(modelsDir: File, kind: DitImportKind, file: DitSupportFile): File? {
    // Klein 4B, 9B and FLUX.3 share a marker and VAE, but use different text encoders.
    if (kind.ditKind == "klein" && file != DitSupportFile.VAE) return null
    val dirs = modelsDir.listFiles() ?: return null
    return dirs.asSequence()
        .filter { it.isDirectory && File(it, kind.marker).isFile }
        .map { File(it, file.fileName) }
        .firstOrNull { it.isFile && it.length() > 0L }
}

internal fun ditModelNameError(modelsDir: File, id: String, ignoreCase: Boolean): Int? = when {
    id.isBlank() || id == "." || id == ".." || id.any { it == '/' || it == '\\' || it.isISOControl() } ->
        R.string.custom_dit_invalid_name

    ModelRepository.isReservedModelId(id, ignoreCase) -> R.string.custom_model_id_reserved

    Files.exists(File(modelsDir, id).toPath(), LinkOption.NOFOLLOW_LINKS) -> R.string.rename_name_exists

    else -> null
}

/**
 * Adds a DiT model from separate files: the DiT weights (required) plus the
 * text encoder, VAE and tokenizer, each of which can instead be reused from an
 * installed model of the same type.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CustomDitModelDialog(
    context: Context,
    onDismiss: () -> Unit,
    onModelAdded: (DitImportRequest) -> Unit,
) {
    var modelName by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf(DIT_IMPORT_KINDS.first()) }
    var kindMenuOpen by remember { mutableStateOf(false) }
    var ditUri by remember { mutableStateOf<Uri?>(null) }
    var ditFileName by remember { mutableStateOf<String?>(null) }
    var convRot by remember { mutableStateOf(false) }
    val supportUris = remember { mutableStateMapOf<DitSupportFile, Uri>() }
    var pendingSupport by remember { mutableStateOf<DitSupportFile?>(null) }

    val modelId = modelName.replace(" ", "")
    val modelsDir = remember(context) { Model.getModelsDir(context) }
    val nameError = remember(modelsDir, modelId) {
        if (modelId.isEmpty()) null else ditModelNameError(modelsDir, modelId, ModelStorage.ignoresCase(context))
    }

    val ditPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let {
            ditUri = it
            val name = getFileNameFromUri(context, it)
            ditFileName = name
            if (name != null) {
                if (modelName.isBlank()) modelName = name.substringBeforeLast(".")
                convRot = DitEngine.usesConvRotWeights() && name.contains("convrot", ignoreCase = true)
            }
        }
    }
    val supportPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val target = pendingSupport
        if (uri != null && target != null) supportUris[target] = uri
        pendingSupport = null
    }

    val needed = supportFilesFor(kind)
    val reusable = remember(modelsDir, kind) {
        needed.associateWith { findReusableFile(modelsDir, kind, it) }
    }
    val missing = needed.filter { supportUris[it] == null && reusable[it] == null }
    val ditIsGguf = ditFileName?.endsWith(".gguf", ignoreCase = true) == true
    val canAdd = modelId.isNotEmpty() && nameError == null && ditUri != null && missing.isEmpty()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.add_custom_dit_model)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.custom_dit_model_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                OutlinedTextField(
                    value = modelName,
                    onValueChange = { modelName = it },
                    label = { Text(stringResource(R.string.custom_model_name)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text(stringResource(R.string.custom_model_name_hint)) },
                    isError = nameError != null,
                    supportingText = nameError?.let { { Text(stringResource(it)) } },
                )

                ExposedDropdownMenuBox(
                    expanded = kindMenuOpen,
                    onExpandedChange = { kindMenuOpen = it },
                ) {
                    OutlinedTextField(
                        value = kind.label,
                        onValueChange = {},
                        readOnly = true,
                        label = { Text(stringResource(R.string.custom_dit_model_type)) },
                        trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = kindMenuOpen) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
                    )
                    ExposedDropdownMenu(
                        expanded = kindMenuOpen,
                        onDismissRequest = { kindMenuOpen = false },
                    ) {
                        DIT_IMPORT_KINDS.forEach { option ->
                            DropdownMenuItem(
                                text = { Text(option.label) },
                                onClick = {
                                    if (kind != option) supportUris.clear()
                                    kind = option
                                    kindMenuOpen = false
                                },
                            )
                        }
                    }
                }

                PickFileButton(
                    label = stringResource(R.string.custom_dit_weights),
                    selectedName = ditUri?.let { ditFileName ?: it.lastPathSegment },
                    onClick = { ditPicker.launch("application/octet-stream") },
                )

                if (DitEngine.usesConvRotWeights() && !ditIsGguf) {
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Checkbox(checked = convRot, onCheckedChange = { convRot = it })
                        Text(
                            text = stringResource(R.string.custom_dit_convrot),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }

                needed.forEach { file ->
                    val picked = supportUris[file]
                    val reuse = reusable[file]
                    PickFileButton(
                        label = file.fileName,
                        selectedName = picked?.let { getFileNameFromUri(context, it) ?: it.lastPathSegment },
                        fallbackNote = if (picked == null && reuse != null) {
                            stringResource(R.string.custom_dit_reuse_from, reuse.parentFile?.name ?: "")
                        } else {
                            null
                        },
                        isError = picked == null && reuse == null,
                        onClick = {
                            pendingSupport = file
                            supportPicker.launch("*/*")
                        },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = canAdd,
                onClick = {
                    val dit = ditUri ?: return@TextButton
                    onModelAdded(
                        DitImportRequest(
                            modelId = modelId,
                            kind = kind,
                            ditUri = dit,
                            ditTargetName = when {
                                ditIsGguf -> "dit.gguf"
                                convRot -> DitEngine.CONVROT_DIT
                                else -> "dit.safetensors"
                            },
                            ditSourceName = ditFileName.orEmpty(),
                            supportUris = needed.mapNotNull { f -> supportUris[f]?.let { f to it } }.toMap(),
                            reuseFiles = needed.filter { supportUris[it] == null }
                                .mapNotNull { f -> reusable[f]?.let { f to it } }.toMap(),
                        ),
                    )
                },
            ) {
                Text(stringResource(R.string.add_model))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}

@Composable
private fun PickFileButton(
    label: String,
    selectedName: String?,
    onClick: () -> Unit,
    fallbackNote: String? = null,
    isError: Boolean = false,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        FilledTonalButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
            Icon(
                imageVector = Icons.Default.Folder,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(label)
        }
        val note = selectedName ?: fallbackNote ?: stringResource(R.string.custom_dit_file_required)
        Text(
            text = note,
            style = MaterialTheme.typography.bodySmall,
            color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp, start = 4.dp),
        )
    }
}

data class DitImportRequest(
    val modelId: String,
    val kind: DitImportKind,
    val ditUri: Uri,
    val ditTargetName: String,
    val ditSourceName: String,
    val supportUris: Map<DitSupportFile, Uri>,
    val reuseFiles: Map<DitSupportFile, File>,
)

/**
 * Copies the picked files into a new model directory, links or copies the
 * reused ones, writes default settings for Anima and finally the marker, so a
 * half-copied directory is never picked up as a model.
 */
suspend fun importDitModel(
    context: Context,
    request: DitImportRequest,
    onProgress: (String) -> Unit,
    onByteProgress: (copiedBytes: Long, totalBytes: Long, fraction: Float) -> Unit,
    onStart: () -> Unit,
    onSuccess: () -> Unit,
    onError: (String) -> Unit,
) = withContext(Dispatchers.IO) {
    var staging: File? = null
    try {
        withContext(Dispatchers.Main) {
            onStart()
            onProgress(context.getString(R.string.custom_dit_copying))
        }
        val modelsDir = Model.getModelsDir(context)
        ditModelNameError(modelsDir, request.modelId, ModelStorage.ignoresCase(context))?.let {
            throw IOException(context.getString(it))
        }
        // Keep unfinished imports outside the scanner, on the same volume as the destination.
        val scratch = ModelStorage.tempDownloadsDir(context).apply { mkdirs() }
        val modelDir = Files.createTempDirectory(scratch.toPath(), "dit-").toFile()
        staging = modelDir

        val copies = buildList {
            add(request.ditUri to request.ditTargetName)
            request.supportUris.forEach { (file, uri) -> add(uri to file.fileName) }
        }
        val sizes = buildMap {
            copies.forEach { (uri, name) -> put(name, sizeOf(context, uri)) }
            request.reuseFiles.forEach { (file, source) -> put(file.fileName, source.length()) }
        }
        val totalBytes = sizes.values.sumOf { it.coerceAtLeast(0L) }
        var copied = 0L
        var lastReported = 0L
        val buffer = ByteArray(1 shl 20)

        fun report(force: Boolean = false) {
            if (!force && copied - lastReported < (16L shl 20)) return
            lastReported = copied
            val fraction = if (totalBytes > 0) (copied.toFloat() / totalBytes).coerceIn(0f, 1f) else 0f
            onByteProgress(copied, totalBytes, fraction)
        }

        fun verify(file: File) {
            if (!isCompleteDitFile(file, sizes.getValue(file.name))) {
                throw IOException(context.getString(R.string.custom_dit_incomplete_file, file.name))
            }
        }

        for ((uri, name) in copies) {
            val target = File(modelDir, name)
            val input = context.contentResolver.openInputStream(uri)
                ?: throw Exception(context.getString(R.string.cannot_open_file))
            input.use { ins ->
                target.outputStream().buffered().use { out ->
                    while (true) {
                        val n = ins.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        copied += n
                        report()
                    }
                }
            }
            verify(target)
        }

        // Reused files: a hard link costs no space when the storage allows it
        // (app-private storage does); otherwise fall back to a copy.
        for ((file, source) in request.reuseFiles) {
            val target = File(modelDir, file.fileName)
            val linked = try {
                Os.link(source.absolutePath, target.absolutePath)
                true
            } catch (e: Exception) {
                Log.i("DitImport", "link ${source.name} failed, copying: ${e.message}")
                false
            }
            if (!linked) source.copyTo(target)
            verify(target)
            copied += target.length()
            report(force = true)
        }

        report(force = true)
        if (request.kind.ditKind == "animadit") {
            writeAnimaDefaults(modelDir, request.ditSourceName)
        }
        Files.createFile(File(modelDir, request.kind.marker).toPath())
        // No REPLACE_EXISTING: another import may have claimed the name during the copy.
        Files.move(modelDir.toPath(), File(modelsDir, request.modelId).toPath())
        staging = null

        withContext(Dispatchers.Main) { onSuccess() }
    } catch (e: Exception) {
        Log.e("DitImport", "import failed", e)
        staging?.deleteRecursively()
        withContext(Dispatchers.Main) {
            onError(e.message ?: context.getString(R.string.unknown_error))
        }
    }
}

internal fun isCompleteDitFile(file: File, expected: Long): Boolean {
    val actual = file.length()
    return file.isFile && actual > 0 && (expected < 0 || expected == actual)
}

private fun sizeOf(context: Context, uri: Uri): Long {
    val resolver = context.contentResolver
    // A provider can stream through a pipe but still advertise the size in its metadata.
    val size = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            val column = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (column >= 0 && cursor.moveToFirst() && !cursor.isNull(column)) cursor.getLong(column) else null
        }
    }.getOrNull()
    if (size != null && size >= 0) return size
    return runCatching { resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } }.getOrNull() ?: -1L
}

/**
 * Anima turbo checkpoints are distilled for 8 steps at CFG 1; the base model
 * wants more steps and real CFG. Guess from the file name, the user can still
 * change both on the run screen.
 */
private fun writeAnimaDefaults(modelDir: File, sourceName: String) {
    val turbo = sourceName.contains("turbo", ignoreCase = true)
    val json = JSONObject()
        .put("default_prompt", "masterpiece, best quality, 1girl, solo, looking at viewer,")
        .put("default_negative_prompt", if (turbo) "" else "worst quality, low quality, blurry,")
        .put("default_steps", if (turbo) 8 else 30)
        .put("default_cfg", if (turbo) 1.0 else 4.0)
        .put("default_scheduler", "euler")
    File(modelDir, "config.json").writeText(json.toString(2))
}
