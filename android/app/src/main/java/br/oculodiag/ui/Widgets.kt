package br.oculodiag.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.max
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView

/** Paleta da versão desktop. */
object C {
    val bg = Color(0xFF0E1116)
    val panel = Color(0xFF141920)
    val card = Color(0xFF1A2029)
    val card2 = Color(0xFF232A35)
    val card3 = Color(0xFF2D3543)
    val border = Color(0xFF2A3140)
    val text = Color(0xFFE9EDF3)
    val muted = Color(0xFF8B95A7)
    val faint = Color(0xFF586274)
    val accent = Color(0xFF4C8DFF)
    val rec = Color(0xFFFF4D5E)
    val ok = Color(0xFF34D399)
    val warn = Color(0xFFF5B041)
    val disBg = Color(0xFF181D25)
    val disFg = Color(0xFF475064)
    val video = Color(0xFF06080B)
    val okInk = Color(0xFF05261A)
}

fun Color.argb(): Int = android.graphics.Color.argb(
    (alpha * 255).toInt(), (red * 255).toInt(), (green * 255).toInt(), (blue * 255).toInt())

@Composable
fun RBtn(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: String = "neutral",
    enabled: Boolean = true,
    selected: Boolean = false,
    height: Dp = 38.dp,
    fontSize: TextUnit = 13.sp,
    radius: Dp = 10.dp,
) {
    val k = if (selected) "primary" else kind
    val (bg, fg) = when {
        !enabled -> C.disBg to C.disFg
        k == "primary" -> C.accent to Color.White
        k == "danger" -> C.rec to Color.White
        k == "success" -> C.ok to C.okInk
        k == "ghost" -> C.panel to C.muted
        else -> C.card2 to C.text
    }
    Box(
        modifier
            .height(height)
            .clip(RoundedCornerShape(radius))
            .background(bg)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = fg, fontSize = fontSize, fontWeight = FontWeight.Bold, maxLines = 1,
            overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
    }
}

@Composable
fun Segmented(
    options: List<Pair<String, String>>,
    value: String?,
    onSelect: (String) -> Unit,
    enabled: Boolean = true,
    height: Dp = 34.dp,
    fontSize: TextUnit = 13.sp,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        for ((key, label) in options) {
            RBtn(label, { if (key != value) onSelect(key) }, kind = "ghost", enabled = enabled,
                selected = key == value, height = height, fontSize = fontSize)
        }
    }
}

@Composable
fun Label(text: String, color: Color = C.muted, size: TextUnit = 12.sp, bold: Boolean = false,
          mono: Boolean = false, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) {
    Text(text, color = color, fontSize = size, modifier = modifier, maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
        fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default)
}

/** Imagem ao vivo de uma câmera num cartão com título e informações. */
@Composable
fun PreviewCard(
    title: String,
    sub: String,
    info: String,
    modifier: Modifier = Modifier,
    highlight: Color? = null,
    configure: (FrameView) -> Unit,
) {
    Column(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(C.card)
            .border(2.dp, highlight ?: C.card, RoundedCornerShape(12.dp))
            .padding(horizontal = 4.dp, vertical = 3.dp)
    ) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Label(title, C.text, 15.sp, bold = true)
            Label(sub, C.muted, 11.sp, modifier = Modifier.padding(start = 6.dp).weight(1f), maxLines = 1)
            Label(info, C.muted, 11.sp, mono = true, maxLines = 1)
        }
        AndroidView(factory = { FrameView(it) }, update = configure, modifier = Modifier.fillMaxSize())
    }
}

@Composable
fun Card(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(modifier.clip(RoundedCornerShape(12.dp)).background(C.card).padding(10.dp)) { content() }
}

@Composable
fun HSpace(w: Dp) = Box(Modifier.width(w))

/** As imagens das câmeras, juntas, ocupam no mínimo esta fração da largura da tela. */
const val MIN_VIEW_FRACTION = 0.5f
private const val CARD_CHROME_DP = 28     // título + bordas do PreviewCard

/** Altura mínima de um PreviewCard para que `nCams` imagens 4:3 lado a lado
 *  somem MIN_VIEW_FRACTION da largura da tela. */
@Composable
fun minPreviewHeight(nCams: Int): Dp {
    val sw = LocalConfiguration.current.screenWidthDp
    return (sw * MIN_VIEW_FRACTION / nCams * 0.75f + CARD_CHROME_DP).dp
}

/**
 * Coluna de tela com imagens de câmera: as imagens ficam com todo o espaço
 * que sobra dos controles, mas nunca abaixo de minPreviewHeight(nCams).
 * Se aí os controles não couberem, a tela rola (no celular deitado).
 * `content` recebe a altura a usar nos PreviewCards.
 */
@Composable
fun PreviewColumn(nCams: Int, modifier: Modifier = Modifier, content: @Composable ColumnScope.(previewH: Dp) -> Unit) {
    val minH = minPreviewHeight(nCams)
    val density = LocalDensity.current
    BoxWithConstraints(modifier.fillMaxSize()) {
        var others by remember { mutableStateOf(0.dp) }     // altura de tudo que não é imagem
        val h = max(minH, maxHeight - others)
        // onSizeChanged ANTES do padding: mede o conteúdo inteiro, com as margens
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .onSizeChanged { sz ->
                val o = with(density) { sz.height.toDp() } - h
                if (kotlin.math.abs((o - others).value) > 1f) others = o
            }
            .padding(horizontal = 12.dp, vertical = 8.dp)) {
            content(h)
        }
    }
}
