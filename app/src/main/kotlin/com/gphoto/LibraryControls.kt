package com.gphoto

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.gphoto.core.PhotoDateRange
import java.time.LocalDate
import java.time.Month
import java.time.ZoneId
import java.time.format.TextStyle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LibraryNavigation(
    zoom: GalleryZoom, enabled: Boolean, canJump: Boolean, onZoom: (GalleryZoom) -> Unit, onJump: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SingleChoiceSegmentedButtonRow(Modifier.weight(1f)) {
            val views = listOf(
                GalleryZoom.Years to R.string.library_years,
                GalleryZoom.Months to R.string.library_months,
                GalleryZoom.Standard to R.string.library_all,
            )
            views.forEachIndexed { index, (view, title) ->
                val selected = zoom == view || view == GalleryZoom.Standard && zoom == GalleryZoom.Large
                SegmentedButton(
                    shape = SegmentedButtonDefaults.itemShape(index, views.size),
                    selected = selected, enabled = enabled,
                    onClick = { if (!selected) onZoom(view) },
                    icon = {},
                    label = { Text(stringResource(title), maxLines = 1) },
                )
            }
        }
        IconButton(onClick = onJump, enabled = canJump) {
            Icon(Icons.Filled.DateRange, stringResource(R.string.library_jump))
        }
    }
}

@Composable
internal fun LibraryDateDialog(initialYear: Int, enabled: Boolean, onDismiss: () -> Unit, onJump: (PhotoDateRange) -> Unit) {
    val locale = LocalConfiguration.current.locales[0]
    var year by rememberSaveable { mutableStateOf(initialYear.toString()) }
    var month by rememberSaveable { mutableIntStateOf(0) }
    var menuOpen by remember { mutableStateOf(false) }
    val validYear = year.toIntOrNull()?.takeIf { it in 1..9999 }
    val monthNames = Month.entries.map { it.getDisplayName(TextStyle.FULL_STANDALONE, locale) }
    val labels = listOf(stringResource(R.string.library_all_months)) + monthNames
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.library_jump)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = year,
                    onValueChange = { year = it.filter { digit -> digit in '0'..'9' }.take(4) },
                    label = { Text(stringResource(R.string.library_year)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                )
                Box {
                    OutlinedButton(onClick = { menuOpen = true }) { Text(labels[month]) }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        labels.forEachIndexed { index, label ->
                            DropdownMenuItem(text = { Text(label) }, onClick = { month = index; menuOpen = false })
                        }
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            TextButton(
                enabled = validYear != null && enabled,
                onClick = {
                    val date = LocalDate.of(requireNotNull(validYear), month.coerceAtLeast(1), 1)
                    val end = if (month == 0) date.plusYears(1) else date.plusMonths(1)
                    val zone = ZoneId.systemDefault()
                    onJump(PhotoDateRange(date.atStartOfDay(zone).toInstant(), end.atStartOfDay(zone).toInstant()))
                },
            ) { Text(stringResource(R.string.library_jump_confirm)) }
        },
    )
}

@Composable
internal fun LibrarySearchBar(
    search: LibrarySearch, enabled: Boolean, onSearch: (LibraryQuery) -> Unit, onClose: () -> Unit,
) {
    val locale = LocalConfiguration.current.locales[0]
    val focus = LocalFocusManager.current
    var draft by rememberSaveable { mutableStateOf(search.query?.text.orEmpty()) }
    val media = search.query?.media ?: MediaFilter.All
    fun submit(filter: MediaFilter) {
        if (!enabled) return
        focus.clearFocus()
        onSearch(LibraryQuery(draft.trim(), filter, locale))
    }
    Surface(color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.fillMaxWidth().statusBarsPadding()) {
            Row(
                Modifier.fillMaxWidth().padding(end = 16.dp, top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onClose) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.library_close_search))
                }
                OutlinedTextField(
                    value = draft, onValueChange = { draft = it }, modifier = Modifier.weight(1f),
                    enabled = enabled, singleLine = true, label = { Text(stringResource(R.string.library_search_label)) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { submit(media) }),
                    trailingIcon = {
                        IconButton(onClick = { submit(media) }, enabled = enabled) {
                            Icon(Icons.Filled.Search, stringResource(R.string.library_search))
                        }
                    },
                )
            }
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MediaFilter.entries.forEach { filter ->
                    FilterChip(
                        selected = filter == media, enabled = enabled, onClick = { submit(filter) },
                        label = { Text(stringResource(filter.title)) },
                    )
                }
            }
        }
    }
}
