package br.oculodiag.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import br.oculodiag.DEFAULT_NOTES
import br.oculodiag.R
import br.oculodiag.Storage
import br.oculodiag.VERSION
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun Root(app: OculoApp) {
    val focus = LocalFocusManager.current
    Box(Modifier.fillMaxSize().background(C.bg)) {
        Column(Modifier.fillMaxSize()) {
            // barra superior
            Row(Modifier.fillMaxWidth().background(C.panel).padding(horizontal = 14.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Label("OculoDiag", C.text, 19.sp, bold = true)
                // subtítulo só em tela larga: no celular o espaço vai para as abas e a resolução
                if (LocalConfiguration.current.screenWidthDp >= 900)
                    Label("motilidade ocular · IR", C.muted, 11.sp, modifier = Modifier.padding(start = 8.dp, end = 6.dp))
                HSpace(14.dp)
                Segmented(listOf("cam" to "1 Câmeras", "mot" to "2 Motilidade", "rec" to "3 Gravação", "pup" to "4 Pupila"),
                    app.current, { app.show(it) }, height = 34.dp)
                HSpace(8.dp)
                // resolução das câmeras, em destaque (substitui a barra de status inferior)
                Box(Modifier.height(34.dp).clip(RoundedCornerShape(8.dp)).background(C.card2)
                    .border(2.dp, C.accent, RoundedCornerShape(8.dp)).padding(horizontal = 10.dp),
                    contentAlignment = Alignment.Center) {
                    Label(app.resolution, C.text, 13.sp, bold = true, mono = true)
                }
                Box(Modifier.weight(1f))
                Label("Paciente", C.muted, 12.sp, modifier = Modifier.padding(end = 6.dp))
                BasicTextField(
                    value = app.patient,
                    onValueChange = { app.patient = it },
                    singleLine = true,
                    textStyle = TextStyle(color = C.text, fontSize = 14.sp),
                    cursorBrush = SolidColor(C.text),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
                    modifier = Modifier.width(180.dp)
                        .onFocusChanged { app.patientFocused = it.isFocused }
                        .clip(RoundedCornerShape(6.dp)).background(C.card2)
                        .border(1.dp, C.border, RoundedCornerShape(6.dp))
                        .padding(horizontal = 8.dp, vertical = 7.dp),
                )
                HSpace(8.dp)
                RBtn("⚙", { app.prefs = "" }, kind = "ghost", height = 34.dp, fontSize = 18.sp)
            }
            Box(Modifier.fillMaxWidth().weight(1f)) {
                when (app.current) {
                    "cam" -> CamerasScreen(app)
                    "mot" -> MotilityScreen(app)
                    "rec" -> RecordingScreen(app)
                    "pup" -> PupilScreen(app)
                    else -> Label("Aguardando a permissão de câmera…", C.muted, 14.sp,
                        modifier = Modifier.align(Alignment.Center))
                }
            }
        }
        app.toast?.let { t ->
            val col = when (t.kind) { "ok" -> C.ok; "warn" -> C.warn; "erro" -> C.rec; else -> C.text }
            Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 20.dp, start = 40.dp, end = 40.dp)
                .clip(RoundedCornerShape(10.dp)).background(C.card3).padding(horizontal = 18.dp, vertical = 10.dp)) {
                Text(t.text, color = col, fontSize = 14.sp)
            }
        }
        app.prefs?.let { PrefsDialog(app, focusNew = it == "anotacoes") }
        app.confirm?.let { c ->
            AlertDialog(
                onDismissRequest = { app.confirm = null; c.onNo() },
                title = { Text(c.title) },
                text = { Text(c.text) },
                confirmButton = { TextButton({ app.confirm = null; c.onYes() }) { Text("Sim") } },
                dismissButton = { TextButton({ app.confirm = null; c.onNo() }) { Text("Não") } },
            )
        }
    }
}

/** Preferências: textos de anotação, pasta dos exames, cores; versão e logo. */
@Composable
fun PrefsDialog(app: OculoApp, focusNew: Boolean) {
    val focus = LocalFocusManager.current
    var newText by remember { mutableStateOf("") }
    var sel by remember { mutableStateOf<Int?>(null) }
    val req = remember { FocusRequester() }
    fun add() {
        val t = newText.trim()
        if (t.isEmpty()) return
        if (t !in app.notes) { app.notes += t; app.saveNotes() }
        sel = app.notes.indexOf(t)
        newText = ""
    }
    fun move(d: Int) {
        val i = sel ?: return
        if (i + d !in app.notes.indices) return
        val x = app.notes[i]; app.notes[i] = app.notes[i + d]; app.notes[i + d] = x
        sel = i + d
        app.saveNotes()
    }
    Dialog(onDismissRequest = { app.prefs = null; app.patientFocused = false },
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(Modifier.widthIn(max = 640.dp).fillMaxWidth(0.92f).clip(RoundedCornerShape(14.dp)).background(C.bg)
            .verticalScroll(rememberScrollState())) {
            Row(Modifier.fillMaxWidth().background(C.panel).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Image(painterResource(R.drawable.logo), "Mori-Carra Industries", Modifier.size(84.dp))
                HSpace(14.dp)
                Column {
                    Label("OculoDiag", C.text, 22.sp, bold = true)
                    Label("versão ${VERSION.removeSuffix("-android")} · Android", C.accent, 14.sp)
                    Label("Mori-Carra Industries · Grupo de Neuroengenharia HCFMUSP, de Rafael B Carra", C.muted, 11.sp)
                }
            }
            Section("Textos de anotação", "lista do botão “Textos ▾” na Gravação") {
                Row {
                    Column(Modifier.weight(1f).clip(RoundedCornerShape(6.dp)).background(C.card2)
                        .border(1.dp, C.border, RoundedCornerShape(6.dp))) {
                        if (app.notes.isEmpty()) Label("(vazia)", C.faint, 13.sp, modifier = Modifier.padding(10.dp))
                        app.notes.forEachIndexed { i, t ->
                            Box(Modifier.fillMaxWidth().background(if (sel == i) C.accent else C.card2)
                                .clickable { sel = i }.padding(horizontal = 10.dp, vertical = 8.dp)) {
                                Label(t, if (sel == i) Color.White else C.text, 14.sp, maxLines = 1)
                            }
                        }
                    }
                    HSpace(8.dp)
                    Column {
                        RBtn("↑", { move(-1) }, enabled = (sel ?: 0) > 0, height = 34.dp)
                        Box(Modifier.height(6.dp))
                        RBtn("↓", { move(1) }, enabled = sel != null && sel!! < app.notes.size - 1, height = 34.dp)
                        Box(Modifier.height(6.dp))
                        RBtn("Remover", {
                            sel?.let { i -> app.notes.removeAt(i); app.saveNotes(); sel = null }
                        }, kind = "ghost", enabled = sel != null, height = 34.dp, fontSize = 12.sp)
                        Box(Modifier.height(6.dp))
                        RBtn("Editar", {
                            sel?.let { i -> newText = app.notes.removeAt(i); app.saveNotes(); sel = null; req.requestFocus() }
                        }, kind = "ghost", enabled = sel != null, height = 34.dp, fontSize = 12.sp)
                    }
                }
                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    BasicTextField(
                        value = newText,
                        onValueChange = { newText = it },
                        singleLine = true,
                        textStyle = TextStyle(color = C.text, fontSize = 14.sp),
                        cursorBrush = SolidColor(C.text),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { add() }),
                        modifier = Modifier.weight(1f).focusRequester(req)
                            .onFocusChanged { app.patientFocused = it.isFocused }
                            .clip(RoundedCornerShape(6.dp)).background(C.card2)
                            .border(1.dp, C.border, RoundedCornerShape(6.dp))
                            .padding(horizontal = 8.dp, vertical = 9.dp),
                    )
                    HSpace(6.dp)
                    RBtn("+ Adicionar", { add() }, kind = "primary", height = 36.dp, fontSize = 12.sp)
                    HSpace(6.dp)
                    RBtn("Padrão", {
                        DEFAULT_NOTES.forEach { if (it !in app.notes) app.notes += it }
                        app.saveNotes()
                    }, kind = "ghost", height = 36.dp, fontSize = 12.sp)
                }
            }
            Section("Pasta dos exames") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Label("Documentos/${Storage.PUBLIC_DIR}", C.text, 13.sp, mono = true, modifier = Modifier.weight(1f))
                    RBtn("Abrir ↗", { app.openOutput() }, kind = "ghost", height = 34.dp, fontSize = 12.sp)
                }
                Label("No Android a pasta é fixa: aparece no gerenciador de arquivos e no computador (cabo USB).",
                    C.faint, 11.sp, modifier = Modifier.padding(top = 4.dp))
            }
            Section("Cores") {
                Segmented(THEME_NAMES, C.theme, { app.setTheme(it) }, height = 34.dp, fontSize = 13.sp)
            }
            Row(Modifier.fillMaxWidth().padding(14.dp), horizontalArrangement = Arrangement.End) {
                RBtn("Fechar", { focus.clearFocus(); app.prefs = null; app.patientFocused = false }, kind = "primary", height = 40.dp)
            }
        }
    }
    if (focusNew) LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(200)
        runCatching { req.requestFocus() }
    }
}

@Composable
private fun Section(title: String, sub: String = "", content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 12.dp)
        .clip(RoundedCornerShape(10.dp)).background(C.card).padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Label(title, C.text, 15.sp, bold = true)
            if (sub.isNotEmpty()) Label(sub, C.muted, 11.sp, modifier = Modifier.padding(start = 8.dp))
        }
        Box(Modifier.height(8.dp))
        content()
    }
}
