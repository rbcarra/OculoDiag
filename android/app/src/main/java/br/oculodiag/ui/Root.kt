package br.oculodiag.ui

import androidx.compose.foundation.background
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
