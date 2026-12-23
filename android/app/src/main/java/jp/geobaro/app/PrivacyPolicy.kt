package jp.geobaro.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.fromHtml
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Composable
internal fun PrivacyPolicy(close: () -> Unit) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val linkColor = MaterialTheme.colorScheme.primary
    var unavailable by remember { mutableStateOf<String?>(null) }
    val policy = remember(context, uriHandler, linkColor) {
        // The standalone web page and the offline reader share the same policy.
        val html = context.assets.open("privacy.html").bufferedReader().use { it.readText() }
        AnnotatedString.fromHtml(
            html.substringAfter("<main>").substringBefore("</main>"),
            linkStyles = TextLinkStyles(
                style = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)
            ),
            linkInteractionListener = { link ->
                if (link is LinkAnnotation.Url) {
                    try { uriHandler.openUri(link.url) }
                    catch (_: IllegalArgumentException) { unavailable = link.url }
                }
            }
        )
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.widthIn(max = 680.dp).fillMaxWidth().fillMaxHeight(0.94f).padding(8.dp),
            shape = MaterialTheme.shapes.large
        ) {
            Column {
                Text("プライバシーポリシー", Modifier.padding(20.dp), style = MaterialTheme.typography.titleLarge)
                HorizontalDivider()
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(20.dp)) {
                    SelectionContainer { Text(policy, style = MaterialTheme.typography.bodyLarge) }
                    unavailable?.let { SelectionContainer { Text("ブラウザで開いてください。\n$it") } }
                }
                HorizontalDivider()
                TextButton(close, Modifier.fillMaxWidth()) { Text("閉じる") }
            }
        }
    }
}
