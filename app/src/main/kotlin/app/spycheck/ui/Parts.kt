package app.spycheck.ui

import android.content.Context
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import app.spycheck.R
import app.spycheck.core.Level
import app.spycheck.scan.attempt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

val edge = 20.dp

/** One scrolling page. With [onBack] it is a detail page with a back button. */
@Composable
fun Page(title: String, onBack: (() -> Unit)? = null, content: LazyListScope.() -> Unit) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 32.dp)) {
        item(key = "title") {
            Row(Modifier.fillMaxWidth().padding(start = if (onBack == null) edge else 8.dp, end = edge, top = 12.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (onBack != null) IconButton(onBack) { Icon(painterResource(R.drawable.ic_back), "Back") }
                Text(title, Modifier.semantics { heading() }, style = if (onBack == null) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleLarge)
            }
        }
        content()
    }
}

fun LazyListScope.section(title: String, note: String? = null) = item {
    Column(Modifier.padding(start = edge, end = edge, top = 28.dp, bottom = 8.dp)) {
        Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        if (note != null) Text(note, Modifier.padding(top = 2.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun Soft(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
fun Dot(level: Level) = Box(Modifier.size(10.dp).clip(CircleShape).background(level.color()))

/** A list row: optional picture or dot, a title, details below, and an optional action. */
@Composable
fun Line(
    title: String, detail: String? = null, level: Level? = null, app: String? = null, end: String? = null,
    onClick: (() -> Unit)? = null, below: (@Composable ColumnScope.() -> Unit)? = null,
) {
    Column(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = edge, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            if (app != null) AppIcon(app)
            else if (level != null) Box(Modifier.padding(top = 7.dp)) { Dot(level) }
            Column(Modifier.weight(1f)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (app != null && level != null && level != Level.OK) Dot(level)
                    Text(title, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodyLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
                if (detail != null) Soft(detail, Modifier.padding(top = 2.dp))
                below?.invoke(this)
            }
            if (end != null) Soft(end, Modifier.padding(top = 2.dp))
        }
        HorizontalDivider(Modifier.padding(start = edge), color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
fun Toggle(title: String, detail: String, on: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Switch) { onChange(!on) }.padding(horizontal = edge, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Soft(detail, Modifier.padding(top = 2.dp))
        }
        Switch(on, null, enabled = enabled)
    }
}

/** A highlighted block for the one thing that matters most on a page. */
@Composable
fun Panel(level: Level? = null, content: @Composable ColumnScope.() -> Unit) {
    val back = level?.color()?.copy(alpha = 0.12f) ?: MaterialTheme.colorScheme.surfaceContainerHigh
    Column(
        Modifier.fillMaxWidth().padding(horizontal = edge, vertical = 6.dp).clip(RoundedCornerShape(18.dp)).background(back).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp), content = content,
    )
}

@Composable
fun Main(text: String, enabled: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit) =
    Button(onClick, modifier.heightIn(min = 48.dp), enabled = enabled, shape = RoundedCornerShape(12.dp)) { Text(text) }

@Composable
fun Second(text: String, enabled: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit) =
    OutlinedButton(onClick, modifier.heightIn(min = 48.dp), enabled = enabled, shape = RoundedCornerShape(12.dp)) { Text(text) }

@Composable
fun AppIcon(packageName: String) {
    val context = LocalContext.current
    val icon by produceState<ImageBitmap?>(null, packageName) {
        value = withContext(Dispatchers.IO) { attempt { context.packageManager.getApplicationIcon(packageName).toBitmap(96, 96).asImageBitmap() } }
    }
    val shown = icon
    if (shown != null) Image(shown, null, Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)))
    else Box(Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) { Spacer(Modifier) }
}

fun ago(time: Long): String {
    val now = System.currentTimeMillis()
    return if (now - time < 60_000) "just now" else DateUtils.getRelativeTimeSpanString(time, now, DateUtils.MINUTE_IN_MILLIS).toString()
}

fun Context.date(time: Long): String = DateUtils.formatDateTime(this, time, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_YEAR or DateUtils.FORMAT_ABBREV_MONTH)
fun Context.moment(time: Long): String = DateUtils.formatDateTime(this, time, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH)
fun Context.size(bytes: Long): String = Formatter.formatShortFileSize(this, bytes)
fun many(n: Int, one: String, more: String = one + "s") = if (n == 1) "1 $one" else "$n $more"
