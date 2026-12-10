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

/** Esquemas de cores (os mesmos da versão desktop), trocados em Preferências. */
val THEMES: Map<String, Map<String, Long>> = mapOf(
    "escuro" to mapOf(
        "bg" to 0xFF0E1116, "panel" to 0xFF141920, "card" to 0xFF1A2029, "card2" to 0xFF232A35, "card3" to 0xFF2D3543,
        "border" to 0xFF2A3140, "text" to 0xFFE9EDF3, "muted" to 0xFF8B95A7, "faint" to 0xFF586274,
        "accent" to 0xFF4C8DFF, "rec" to 0xFFFF4D5E, "ok" to 0xFF34D399, "warn" to 0xFFF5B041,
        "disBg" to 0xFF181D25, "disFg" to 0xFF475064, "video" to 0xFF06080B),
    "claro" to mapOf(
        "bg" to 0xFFE9EDF2, "panel" to 0xFFF7F8FA, "card" to 0xFFFFFFFF, "card2" to 0xFFE6EAF0, "card3" to 0xFFD8DEE8,
        "border" to 0xFFD3D9E3, "text" to 0xFF151A22, "muted" to 0xFF566072, "faint" to 0xFF8A93A3,
        "accent" to 0xFF2F6FE0, "rec" to 0xFFE03445, "ok" to 0xFF22A873, "warn" to 0xFFC98410,
        "disBg" to 0xFFECEFF3, "disFg" to 0xFFA7AFBC, "video" to 0xFF06080B),
    "contraste" to mapOf(
        "bg" to 0xFF000000, "panel" to 0xFF0A0A0A, "card" to 0xFF121212, "card2" to 0xFF262626, "card3" to 0xFF3A3A3A,
        "border" to 0xFF5A5A5A, "text" to 0xFFFFFFFF, "muted" to 0xFFD6D6D6, "faint" to 0xFFA8A8A8,
        "accent" to 0xFF3D8BFF, "rec" to 0xFFFF3344, "ok" to 0xFF22E08A, "warn" to 0xFFFFC233,
        "disBg" to 0xFF1A1A1A, "disFg" to 0xFF6A6A6A, "video" to 0xFF000000),
)
val THEME_NAMES = listOf("escuro" to "Escuro", "claro" to "Claro", "contraste" to "Alto contraste")

/** Paleta em uso. É estado do Compose: trocar o tema redesenha tudo na hora. */
object C {
    var theme by mutableStateOf("escuro")
        private set
    private var p by mutableStateOf(THEMES.getValue("escuro"))
    fun apply(name: String) {
        theme = if (name in THEMES) name else "escuro"
        p = THEMES.getValue(theme)
    }
    private fun c(k: String) = Color(p.getValue(k))
    val bg get() = c("bg")
    val panel get() = c("panel")
    val card get() = c("card")
    val card2 get() = c("card2")
    val card3 get() = c("card3")
    val border get() = c("border")
    val text get() = c("text")
    val muted get() = c("muted")
    val faint get() = c("faint")
    val accent get() = c("accent")
    val rec get() = c("rec")
    val ok get() = c("ok")
    val warn get() = c("warn")
    val disBg get() = c("disBg")
    val disFg get() = c("disFg")
    val video get() = c("video")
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
