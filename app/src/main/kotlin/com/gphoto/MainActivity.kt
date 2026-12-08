package com.gphoto

import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gphoto.core.ApplePhase
import com.gphoto.core.FailureReason
import com.gphoto.core.Photo
import com.gphoto.core.PhotoLibrary
import com.gphoto.core.PreviewSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val photos by viewModels<PhotoViewModel>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val colors = if (isSystemInDarkTheme()) darkColorScheme(
                primary = Color(0xFFA8DECE), surface = Color(0xFF13221F), surfaceContainer = Color(0xFF20342E),
            ) else lightColorScheme(
                primary = Color(0xFF205D50), onPrimary = Color.White, surface = Color(0xFFF9F7EE),
                surfaceContainer = Color(0xFFE9EDE2), secondaryContainer = Color(0xFFDAE9DC),
            )
            MaterialTheme(colorScheme = colors) { PhotoApp(photos) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PhotoApp(model: PhotoViewModel) {
    val state by model.state.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree(), model::saveTo)
    val back: (() -> Unit)? = when {
        state.selected != null -> if (state.busy == Action.Export) model::cancelExport else ({ model.select(null) })
        state.screen == Screen.Demo -> model::leaveDemo
        state.screen in listOf(Screen.Login, Screen.Verification) -> model::signOut
        else -> null
    }
    BackHandler(enabled = back != null) { back?.invoke() }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(when {
                    state.selected != null -> R.string.detail
                    state.screen == Screen.Demo -> R.string.demo_library
                    state.screen == Screen.Cloud -> R.string.library
                    state.screen == Screen.Verification -> R.string.two_factor
                    else -> R.string.app_name
                })) },
                navigationIcon = {
                    if (back != null) IconButton(onClick = back, enabled = state.busy == null) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.back))
                    }
                },
                actions = {
                    if (state.screen == Screen.Cloud && state.selected == null) {
                        TextButton(onClick = model::signOut, enabled = state.busy == null) {
                            Text(stringResource(R.string.sign_out))
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            state.busy?.let { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            when (state.screen) {
                Screen.Welcome, Screen.Login, Screen.Verification -> Landing(state, model)
                Screen.Demo, Screen.Cloud -> {
                    val photo = state.selected
                    if (photo == null) {
                        Gallery(state, model)
                    } else {
                        Details(state, model.library, photo, onExport = {
                            model.beginExport(photo)
                            picker.launch(null)
                        }, onCancel = model::cancelExport)
                    }
                }
            }
        }
    }
}

@Composable
private fun Landing(state: PhotoState, model: PhotoViewModel) {
    val enabled = state.busy == null
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 530.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            state.feedback?.let { FeedbackCard(it) }
            when (state.screen) {
                Screen.Welcome -> {
                    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(28.dp)) {
                        Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(stringResource(R.string.welcome_title), style = MaterialTheme.typography.displaySmall)
                            Text(stringResource(R.string.welcome_detail), style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                    Button(onClick = model::showDemo, enabled = enabled || state.busy == Action.Restore, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.open_demo))
                    }
                    OutlinedButton(onClick = model::showLogin, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.sign_in))
                    }
                    if (state.feedback?.action == Action.Restore && state.feedback.reason != FailureReason.Reauthenticate) {
                        TextButton(onClick = model::restore, enabled = enabled) { Text(stringResource(R.string.restore)) }
                    }
                }
                Screen.Login -> Login(enabled, model::login)
                Screen.Verification -> Verify(state, model)
                else -> Unit
            }
        }
    }
}

@Composable
private fun Login(enabled: Boolean, onLogin: (String, CharArray) -> Unit) {
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    Text(stringResource(R.string.sign_in), style = MaterialTheme.typography.headlineSmall)
    Text(stringResource(R.string.experimental))
    OutlinedTextField(
        value = username, onValueChange = { username = it }, singleLine = true, enabled = enabled,
        label = { Text(stringResource(R.string.account)) }, modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
    )
    OutlinedTextField(
        value = password, onValueChange = { password = it }, singleLine = true, enabled = enabled,
        label = { Text(stringResource(R.string.password)) }, modifier = Modifier.fillMaxWidth(),
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
    )
    Button(enabled = enabled && username.isNotBlank() && password.isNotEmpty(), onClick = {
        val secret = password.toCharArray()
        password = ""
        onLogin(username, secret)
    }) { Text(stringResource(R.string.sign_in)) }
}

@Composable
private fun Verify(state: PhotoState, model: PhotoViewModel) {
    var code by remember { mutableStateOf("") }
    val enabled = state.busy == null
    val challenge = state.challenge ?: return
    Text(stringResource(if (state.codeSent) R.string.enter_code else R.string.choose_code))
    if (challenge.supportsDevice) {
        OutlinedButton(onClick = { model.sendCode(null) }, enabled = enabled) { Text(stringResource(R.string.trusted_device)) }
    }
    challenge.phones.forEachIndexed { index, phone ->
        val label = phone.label ?: (index + 1).toString()
        OutlinedButton(onClick = { model.sendCode(phone.id) }, enabled = enabled) {
            Text(stringResource(R.string.send_sms, label))
        }
    }
    if (state.codeSent) {
        OutlinedTextField(
            value = code, onValueChange = { code = it.filter { digit -> digit in '0'..'9' }.take(6) },
            singleLine = true, enabled = enabled, modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.code)) },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
        )
        Button(onClick = {
            val secret = code.toCharArray()
            code = ""
            model.verify(secret)
        }, enabled = enabled && code.length == 6) { Text(stringResource(R.string.verify)) }
    }
    TextButton(onClick = model::signOut, enabled = enabled) { Text(stringResource(R.string.cancel_sign_in)) }
}

@Composable
private fun Gallery(state: PhotoState, model: PhotoViewModel) {
    val photos = state.page.photos
    LazyVerticalGrid(
        columns = GridCells.Adaptive(116.dp), contentPadding = PaddingValues(16.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column(Modifier.padding(bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.screen == Screen.Demo) Text(stringResource(R.string.demo_detail), style = MaterialTheme.typography.bodyMedium)
                else if (photos.isNotEmpty() && state.feedback == null) {
                    TextButton(onClick = model::refresh, enabled = state.busy == null) { Text(stringResource(R.string.refresh)) }
                }
                state.feedback?.let { feedback ->
                    FeedbackCard(feedback)
                    if (feedback.reason == FailureReason.ApprovalRequired || feedback.reason == FailureReason.WebAccess) {
                        Button(onClick = model::approve, enabled = state.busy == null) {
                            Text(stringResource(R.string.approve))
                        }
                    }
                }
            }
        }
        items(photos, key = Photo::id) { photo ->
            val shape = RoundedCornerShape(9.dp)
            Box(
                Modifier.fillMaxWidth().aspectRatio(1f).clip(shape).background(MaterialTheme.colorScheme.surfaceContainer)
                    .clickable(enabled = state.busy == null, onClickLabel = stringResource(R.string.detail)) { model.select(photo) },
                contentAlignment = Alignment.Center,
            ) {
                if (photo.isVideo) {
                    Text(stringResource(R.string.video), color = MaterialTheme.colorScheme.primary)
                } else {
                    Preview(model.library, photo, PreviewSize.Thumbnail)
                }
            }
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                when {
                    state.busy != null -> Text(stringResource(state.busy.title))
                    state.feedback?.reason in setOf(FailureReason.ApprovalRequired, FailureReason.WebAccess) -> Unit
                    state.feedback != null -> TextButton(onClick = model::nextPage) { Text(stringResource(R.string.retry)) }
                    state.page.nextCursor != null -> OutlinedButton(onClick = model::nextPage) {
                        Text(stringResource(R.string.load_more))
                    }
                    photos.isEmpty() -> Text(stringResource(R.string.empty))
                }
            }
        }
    }
}

@Composable
private fun Details(state: PhotoState, library: PhotoLibrary, photo: Photo, onExport: () -> Unit, onCancel: () -> Unit) {
    val filename = photo.filename ?: stringResource(R.string.unnamed_photo)
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 700.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                Modifier.fillMaxWidth().aspectRatio(1.13f).clip(RoundedCornerShape(18.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainer),
                contentAlignment = Alignment.Center,
            ) {
                if (photo.isVideo) Text(stringResource(R.string.video_detail))
                else Preview(library, photo, PreviewSize.Detail)
            }
            Text(filename, style = MaterialTheme.typography.headlineSmall)
            if (!photo.isVideo) {
                Button(onClick = onExport, enabled = state.busy == null && state.pendingExport == null) {
                    Text(stringResource(R.string.export))
                }
            }
            if (state.busy == Action.Export) {
                Text(stringResource(R.string.exporting))
                TextButton(onClick = onCancel) { Text(stringResource(R.string.cancel_export)) }
            }
            if (state.exported) Text(stringResource(R.string.export_done), color = MaterialTheme.colorScheme.primary)
            state.feedback?.let { FeedbackCard(it) }
        }
    }
}

private data class PreviewResult(val image: Bitmap? = null, val failure: Feedback? = null, val loaded: Boolean = false)

@Composable
private fun Preview(library: PhotoLibrary, photo: Photo, size: PreviewSize) {
    val result by produceState(PreviewResult(), library, photo, size) {
        value = PreviewResult()
        value = try {
            val bytes = library.preview(photo, size)
            val bitmap = bytes?.let {
                withContext(Dispatchers.Default) { decodePreview(it, if (size == PreviewSize.Thumbnail) 480 else 1600) }
            }
            PreviewResult(bitmap, loaded = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            PreviewResult(failure = Feedback(Action.Preview, failure), loaded = true)
        }
    }
    val bitmap = result.image
    when {
        bitmap != null -> Image(
            bitmap.asImageBitmap(), photo.filename ?: stringResource(R.string.unnamed_photo), Modifier.fillMaxSize(),
            contentScale = if (size == PreviewSize.Thumbnail) ContentScale.Crop else ContentScale.Fit,
        )
        !result.loaded && size == PreviewSize.Detail -> CircularProgressIndicator(Modifier.size(28.dp))
        result.failure != null && size == PreviewSize.Detail -> FeedbackCard(requireNotNull(result.failure))
        result.loaded -> Text(stringResource(R.string.no_preview), Modifier.padding(8.dp), style = MaterialTheme.typography.labelMedium)
    }
}

private fun decodePreview(bytes: ByteArray, limit: Int): Bitmap? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    var sample = 1
    while (maxOf(options.outWidth, options.outHeight) / sample > limit) sample *= 2
    options.inSampleSize = sample
    options.inJustDecodeBounds = false
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
}

@Composable
private fun FeedbackCard(feedback: Feedback) {
    val context = LocalContext.current
    val operation = stringResource(feedback.action.title)
    val phase = feedback.phase?.let { stringResource(when (it) {
        ApplePhase.Setup -> R.string.phase_setup
        ApplePhase.SignIn -> R.string.sign_in
        ApplePhase.Verification -> R.string.verify
        ApplePhase.Trust -> R.string.phase_trust
        ApplePhase.Restore -> R.string.restore
        ApplePhase.Photos -> R.string.library
        ApplePhase.Approval -> R.string.approve
        ApplePhase.Media -> R.string.phase_media
    }) } ?: operation
    val message = stringResource(when (feedback.reason) {
        FailureReason.SignInRejected -> R.string.error_sign_in
        FailureReason.AccountConfirmation -> R.string.error_account
        FailureReason.InvalidCode -> R.string.error_code
        FailureReason.Reauthenticate -> R.string.error_reauth
        FailureReason.WebAccess -> R.string.error_web_access
        FailureReason.ApprovalRequired -> R.string.error_approval
        FailureReason.PhotoAccessDenied -> R.string.error_denied
        FailureReason.ServiceUnavailable -> R.string.error_service
        FailureReason.InvalidResponse -> R.string.error_response
        FailureReason.Network -> R.string.error_network
        null -> if (feedback.action == Action.Export) R.string.error_export else R.string.error_generic
    })
    val status = feedback.status?.let { stringResource(R.string.diagnosis_http, it) }
    val diagnosis = listOfNotNull(
        stringResource(R.string.diagnosis_operation, operation), stringResource(R.string.diagnosis_phase, phase), status,
    ).joinToString("\n")
    val label = stringResource(R.string.copy_diagnosis)
    Surface(
        modifier = Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer, shape = RoundedCornerShape(14.dp),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
            Text(message)
            if (status != null) Text(status, style = MaterialTheme.typography.labelMedium)
            TextButton(onClick = {
                context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(label, diagnosis))
            }) { Text(label) }
        }
    }
}
