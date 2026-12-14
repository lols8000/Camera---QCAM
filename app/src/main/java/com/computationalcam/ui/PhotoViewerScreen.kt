package com.computationalcam.ui

import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class LoadedPhotoState(
    val bitmap: Bitmap?,
    val displayName: String,
    val resolutionLabel: String,
    val error: String? = null
)

@Composable
fun PhotoViewerScreen(
    photoUri: Uri?,
    onBack: () -> Unit,
    onPhotoDeleted: () -> Unit
) {
    BackHandler(onBack = onBack)

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var statusMessage by remember { mutableStateOf<String?>(null) }

    var scale by remember(photoUri) { mutableFloatStateOf(1f) }
    var offset by remember(photoUri) { mutableStateOf(Offset.Zero) }

    val loadedState by produceState<LoadedPhotoState?>(initialValue = null, key1 = photoUri) {
        value = if (photoUri == null) {
            LoadedPhotoState(null, "Sem foto", "", "Nenhuma foto disponível.")
        } else {
            loadPhotoForViewer(context, photoUri)
        }
    }

    val deleteLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            onPhotoDeleted()
            onBack()
        } else {
            statusMessage = "Exclusão cancelada."
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        when (val state = loadedState) {
            null -> {
                CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center),
                    color = MaterialTheme.colorScheme.primary
                )
            }
            else -> {
                val bmp = state.bitmap
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = state.displayName,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(photoUri) {
                                detectTapGestures(
                                    onDoubleTap = {
                                        if (scale > 1.05f) {
                                            scale = 1f
                                            offset = Offset.Zero
                                        } else {
                                            scale = 2.5f
                                        }
                                    }
                                )
                            }
                            .pointerInput(photoUri) {
                                detectTransformGestures { _, pan, zoom, _ ->
                                    val newScale = (scale * zoom).coerceIn(1f, 5f)
                                    scale = newScale
                                    if (newScale <= 1.02f) {
                                        offset = Offset.Zero
                                    } else {
                                        val maxOffsetX = (size.width * (newScale - 1f)) / 2f
                                        val maxOffsetY = (size.height * (newScale - 1f)) / 2f
                                        offset = Offset(
                                            x = (offset.x + pan.x).coerceIn(-maxOffsetX, maxOffsetX),
                                            y = (offset.y + pan.y).coerceIn(-maxOffsetY, maxOffsetY)
                                        )
                                    }
                                }
                            }
                            .graphicsLayer(
                                scaleX = scale,
                                scaleY = scale,
                                translationX = offset.x,
                                translationY = offset.y
                            )
                            .testTag("photo_viewer_image")
                    )
                } else {
                    Text(
                        text = state.error ?: "Não foi possível abrir esta foto.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.copy(alpha = 0.8f),
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(24.dp)
                    )
                }
            }
        }

        // Top translucent bar
        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color(0xDD000000), Color.Transparent)
                    )
                )
                .statusBarsPadding()
                .padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("viewer_back_button")
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.back_cd),
                    tint = Color.White
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = loadedState?.displayName ?: "Carregando...",
                    style = MaterialTheme.typography.titleSmall,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val res = loadedState?.resolutionLabel.orEmpty()
                if (res.isNotEmpty()) {
                    Text(
                        text = res,
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White.copy(alpha = 0.72f)
                    )
                }
            }
        }

        // Optional status message
        statusMessage?.let { msg ->
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 92.dp, start = 16.dp, end = 16.dp)
            ) {
                Text(
                    text = msg,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                )
            }
        }

        // Bottom Action Bar: Open in Gallery | Share | Delete
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color.Transparent, Color(0xE6000000))
                    )
                )
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            ViewerActionButton(
                icon = Icons.Default.PhotoLibrary,
                label = "Galeria",
                testTag = "viewer_open_gallery_button",
                enabled = photoUri != null,
                onClick = {
                    val uri = photoUri ?: return@ViewerActionButton
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "image/jpeg")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    runCatching {
                        context.startActivity(Intent.createChooser(intent, "Abrir na Galeria"))
                    }.onFailure {
                        statusMessage = "Nenhum aplicativo de galeria encontrado."
                    }
                }
            )

            ViewerActionButton(
                icon = Icons.Default.Share,
                label = "Compartilhar",
                testTag = "viewer_share_button",
                enabled = photoUri != null,
                onClick = {
                    val uri = photoUri ?: return@ViewerActionButton
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "image/jpeg"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    runCatching {
                        context.startActivity(Intent.createChooser(intent, "Compartilhar foto"))
                    }.onFailure {
                        statusMessage = "Falha ao abrir menu de compartilhamento."
                    }
                }
            )

            ViewerActionButton(
                icon = Icons.Default.Delete,
                label = "Excluir",
                testTag = "viewer_delete_button",
                tint = MaterialTheme.colorScheme.error,
                enabled = photoUri != null,
                onClick = {
                    val uri = photoUri ?: return@ViewerActionButton
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        runCatching {
                            val pending = MediaStore.createDeleteRequest(
                                context.contentResolver,
                                listOf(uri)
                            )
                            deleteLauncher.launch(
                                IntentSenderRequest.Builder(pending.intentSender).build()
                            )
                        }.onFailure {
                            statusMessage = "Erro ao solicitar exclusão: ${it.message}"
                        }
                    } else {
                        scope.launch(Dispatchers.IO) {
                            try {
                                val deleted = context.contentResolver.delete(uri, null, null)
                                withContext(Dispatchers.Main) {
                                    if (deleted > 0) {
                                        onPhotoDeleted()
                                        onBack()
                                    } else {
                                        statusMessage = "Não foi possível excluir a foto."
                                    }
                                }
                            } catch (e: RecoverableSecurityException) {
                                withContext(Dispatchers.Main) {
                                    deleteLauncher.launch(
                                        IntentSenderRequest.Builder(e.userAction.actionIntent.intentSender).build()
                                    )
                                }
                            } catch (t: Throwable) {
                                withContext(Dispatchers.Main) {
                                    statusMessage = "Erro ao excluir: ${t.message}"
                                }
                            }
                        }
                    }
                }
            )
        }
    }
}

@Composable
private fun ViewerActionButton(
    icon: ImageVector,
    label: String,
    testTag: String,
    enabled: Boolean,
    tint: Color = Color.White,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        IconButton(
            onClick = onClick,
            enabled = enabled,
            modifier = Modifier
                .size(48.dp)
                .testTag(testTag)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (enabled) tint else tint.copy(alpha = 0.35f)
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (enabled) tint else tint.copy(alpha = 0.35f)
        )
    }
}

private suspend fun loadPhotoForViewer(context: Context, uri: Uri): LoadedPhotoState =
    withContext(Dispatchers.IO) {
        runCatching {
            val resolver = context.contentResolver
            var displayName = "Foto FireRAW"
            var metaW = 0
            var metaH = 0

            resolver.query(
                uri,
                arrayOf(
                    MediaStore.Images.Media.DISPLAY_NAME,
                    MediaStore.Images.Media.WIDTH,
                    MediaStore.Images.Media.HEIGHT
                ),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
                    val wIdx = cursor.getColumnIndex(MediaStore.Images.Media.WIDTH)
                    val hIdx = cursor.getColumnIndex(MediaStore.Images.Media.HEIGHT)
                    if (nameIdx >= 0) displayName = cursor.getString(nameIdx) ?: displayName
                    if (wIdx >= 0) metaW = cursor.getInt(wIdx)
                    if (hIdx >= 0) metaH = cursor.getInt(hIdx)
                }
            }

            // Bounds pass to cap memory usage cleanly (~16 MB max on 4 GB RAM devices)
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, boundsOpts)
            }
            val rawW = if (boundsOpts.outWidth > 0) boundsOpts.outWidth else metaW
            val rawH = if (boundsOpts.outHeight > 0) boundsOpts.outHeight else metaH
            var sampleSize = 1
            val maxEdge = maxOf(rawW, rawH)
            while (maxEdge / sampleSize > 2048) {
                sampleSize *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bitmap = resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)
            }

            val resLabel = if (rawW > 0 && rawH > 0) "${rawW}×${rawH} • JPEG" else ""
            LoadedPhotoState(
                bitmap = bitmap,
                displayName = displayName,
                resolutionLabel = resLabel,
                error = if (bitmap == null) "Arquivo não encontrado ou removido." else null
            )
        }.getOrElse { err ->
            LoadedPhotoState(
                bitmap = null,
                displayName = "Foto FireRAW",
                resolutionLabel = "",
                error = "Erro ao abrir imagem: ${err.message}"
            )
        }
    }
