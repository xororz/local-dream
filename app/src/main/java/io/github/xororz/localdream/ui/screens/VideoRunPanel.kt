package io.github.xororz.localdream.ui.screens

import android.content.Intent
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.xororz.localdream.R
import io.github.xororz.localdream.data.Model
import io.github.xororz.localdream.data.VideoModel
import io.github.xororz.localdream.service.BackgroundGenerationService.GenerationState
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VideoRunPanel(
    model: Model,
    video: VideoModel,
    width: Int,
    height: Int,
    seconds: Int,
    onSettingsChange: (Int, Int, Int) -> Unit,
    ready: Boolean,
    loading: Boolean,
    error: String?,
    state: GenerationState,
    prompt: PromptFieldController,
    seed: String,
    onSeedChange: (String) -> Unit,
    onBack: () -> Unit,
    onStop: () -> Unit,
    onGenerate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val running = state is GenerationState.Progress
    val fitsVsa = video.fitsVsa(width, height, seconds, prompt.text)
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(model.name) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(model.description, style = MaterialTheme.typography.bodyMedium)
            val result = state as? GenerationState.Complete
            result?.videoUri?.let { uri ->
                AndroidView(
                    factory = { ctx ->
                        VideoView(ctx).apply {
                            setMediaController(MediaController(ctx).also { it.setAnchorView(this) })
                            setVideoURI(uri)
                            setOnPreparedListener { it.seekTo(1) }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().aspectRatio(result.bitmap.width.toFloat() / result.bitmap.height),
                    onRelease = { it.stopPlayback() },
                )
                Text(stringResource(R.string.video_saved))
                OutlinedButton(onClick = {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "video/mp4"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(send, null))
                }) { Text(stringResource(R.string.share)) }
            }
            OutlinedTextField(
                value = prompt.fieldValue,
                onValueChange = { prompt.update(it) },
                label = { Text(stringResource(R.string.video_prompt)) },
                enabled = !running,
                minLines = 4,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = seed,
                onValueChange = { if (it.isEmpty() || it.toUIntOrNull() != null) onSeedChange(it) },
                label = { Text(stringResource(R.string.random_seed)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                enabled = !running,
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "${stringResource(R.string.resolution)}  $width × $height",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    IconButton(onClick = { onSettingsChange(height, width, seconds) }, enabled = !running) {
                        Icon(Icons.Default.SwapHoriz, stringResource(R.string.video_swap_size))
                    }
                    TextButton(
                        enabled = !running,
                        onClick = { onSettingsChange(video.defaultWidth, video.defaultHeight, video.defaultSeconds) },
                    ) { Text(stringResource(R.string.reset)) }
                }
                VideoSlider(stringResource(R.string.width), width, VideoModel.sizes, !running) {
                    onSettingsChange(it, height, seconds)
                }
                VideoSlider(stringResource(R.string.height), height, VideoModel.sizes, !running) {
                    onSettingsChange(width, it, seconds)
                }
                VideoSlider(stringResource(R.string.video_seconds), seconds, VideoModel.durations, !running) {
                    onSettingsChange(width, height, it)
                }
                val frames = video.framesForSeconds(seconds)
                Text(
                    stringResource(R.string.video_frames, frames, VideoModel.FPS, frames.toFloat() / VideoModel.FPS),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!fitsVsa) {
                    Text(stringResource(R.string.video_vsa_limit), color = MaterialTheme.colorScheme.error)
                }
            }
            if (loading) {
                Text(stringResource(R.string.loading_model))
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (state is GenerationState.Progress) {
                LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
                OutlinedButton(onClick = onStop, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.interrupt_generation))
                }
            } else {
                Button(
                    onClick = onGenerate,
                    enabled = ready && fitsVsa && prompt.text.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.generate_video)) }
            }
        }
    }
}

@Composable
private fun VideoSlider(
    label: String,
    value: Int,
    range: IntProgression,
    enabled: Boolean,
    onChange: (Int) -> Unit,
) {
    Text("$label  $value", style = MaterialTheme.typography.bodyMedium)
    Slider(
        value = value.toFloat(),
        onValueChange = { onChange((it / range.step).roundToInt() * range.step) },
        valueRange = range.first.toFloat()..range.last.toFloat(),
        steps = (range.last - range.first) / range.step - 1,
        enabled = enabled,
    )
}
