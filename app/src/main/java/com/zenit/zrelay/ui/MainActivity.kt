package com.zenit.zrelay.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.zenit.zrelay.core.ConnectionLog
import com.zenit.zrelay.core.HotspotStateHolder
import com.zenit.zrelay.core.Prefs
import com.zenit.zrelay.service.HotspotService

// Tema escuro fixo, alto contraste em todos os estados (ligado/desligado).
private val Bg = Color(0xFF0B141A)
private val Surface = Color(0xFF1F2C34)
private val SurfaceVariant = Color(0xFF2A3942)
private val OnBg = Color(0xFFE9EDEF)
private val OnSurface = Color(0xFFE9EDEF)
private val Muted = Color(0xFFB9C6CE)
private val Accent = Color(0xFF00C853)
private val AccentDark = Color(0xFF06281A)
private val Danger = Color(0xFFFF6B6B)
private val Warning = Color(0xFFFFC94D)

private val AppColors = darkColorScheme(
    primary = Accent,
    onPrimary = AccentDark,
    background = Bg,
    onBackground = OnBg,
    surface = Surface,
    onSurface = OnSurface,
    surfaceVariant = SurfaceVariant,
    onSurfaceVariant = OnSurface,
    outline = Muted,
    error = Danger,
    onError = Color(0xFF2B0606),
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = AppColors) {
                Surface(Modifier.fillMaxSize(), color = Bg) { MainScreen() }
            }
        }
    }
}

@Composable
private fun fieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = OnSurface,
    unfocusedTextColor = OnSurface,
    disabledTextColor = Muted,
    focusedContainerColor = Surface,
    unfocusedContainerColor = Surface,
    disabledContainerColor = Surface,
    focusedBorderColor = Accent,
    unfocusedBorderColor = Muted,
    disabledBorderColor = SurfaceVariant,
    focusedLabelColor = Accent,
    unfocusedLabelColor = Muted,
    disabledLabelColor = Muted,
    cursorColor = Accent,
)

@Composable
fun MainScreen() {
    val context = LocalContext.current
    val state by HotspotStateHolder.state.collectAsState()
    val prefs = remember { Prefs(context) }
    var logEnabled by remember { mutableStateOf(prefs.logEnabled) }
    LaunchedEffect(Unit) { ConnectionLog.enabled = prefs.logEnabled }
    var ssid by remember { mutableStateOf(prefs.ssidSuffix) }
    var pass by remember { mutableStateOf(prefs.passphrase) }
    var port by remember { mutableStateOf(prefs.proxyPort.toString()) }
    var showHelp by remember { mutableStateOf(false) }

    val neededPermissions = remember {
        buildList {
            if (Build.VERSION.SDK_INT >= 33) {
                add(Manifest.permission.NEARBY_WIFI_DEVICES)
                add(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
        }.toTypedArray()
    }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        if (grants.values.all { it }) HotspotService.start(context)
    }

    fun toggle() {
        if (state.running) { HotspotService.stop(context); return }
        prefs.ssidSuffix = ssid.trim().ifEmpty { "ZRelay" }
        prefs.passphrase = pass.ifBlank { "zenit123" }
        prefs.proxyPort = port.toIntOrNull()?.coerceIn(1024, 65535) ?: 8282
        val granted = neededPermissions.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
        if (granted) HotspotService.start(context)
        else permissionLauncher.launch(neededPermissions)
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("ZRelay", fontSize = 30.sp, fontWeight = FontWeight.Bold, color = OnBg)
        Text("by Zenit", color = Accent, fontSize = 15.sp, fontWeight = FontWeight.Bold)
        Text(
            "Hotspot Wi-Fi Direct sem root + proxy generico e proxy compativel com o WhatsApp.",
            color = Muted, fontSize = 15.sp,
        )

        // Status
        Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = Surface, contentColor = OnSurface),
            shape = RoundedCornerShape(16.dp),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.size(14.dp).background(
                            if (state.running) Accent else Danger, RoundedCornerShape(7.dp))
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        if (state.running) "ATIVO" else "PARADO",
                        fontWeight = FontWeight.Bold, fontSize = 18.sp,
                        color = if (state.running) Accent else Danger,
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(state.status, color = Muted, fontSize = 14.sp)
                }
                state.error?.let { Text(it, color = Danger, fontWeight = FontWeight.SemiBold) }
                if (state.running) {
                    InfoLine("Rede Wi-Fi", state.ssid.ifEmpty { "criando..." })
                    InfoLine("Senha", state.passphrase)
                    InfoLine("Proxy generico", "${state.hostIp}:${state.proxyPort} (HTTP/SOCKS5)")
                    if (state.waStatus.isNotEmpty()) {
                        Text(
                            state.waStatus,
                            color = if (state.waStatus.contains("falhou") ||
                                        state.waStatus.contains("nenhum")) Warning else Accent,
                            fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                        )
                    }
                    InfoLine("Conexoes ativas", state.activeConnections.toString())
                    InfoLine("Trafego", "subiu ${formatBytes(state.bytesUp)} - desceu ${formatBytes(state.bytesDown)}")
                    InfoLine("Clientes", if (state.clients.isEmpty()) "nenhum cliente detectado ainda"
                        else state.clients.joinToString("\n"))
                }
            }
        }

        // Configuracao
        Text("Configuracao", fontWeight = FontWeight.Bold, fontSize = 18.sp, color = OnBg)
        OutlinedTextField(ssid, { ssid = it }, label = { Text("Nome da rede (sufixo)") },
            enabled = !state.running, modifier = Modifier.fillMaxWidth(), singleLine = true,
            colors = fieldColors())
        OutlinedTextField(pass, { pass = it }, label = { Text("Senha (min. 8 caracteres)") },
            enabled = !state.running, modifier = Modifier.fillMaxWidth(), singleLine = true,
            colors = fieldColors())
        OutlinedTextField(port, { port = it.filter(Char::isDigit) },
            label = { Text("Porta do proxy generico (HTTP/SOCKS5)") },
            enabled = !state.running, modifier = Modifier.fillMaxWidth(), singleLine = true,
            colors = fieldColors())

        Button(
            onClick = ::toggle,
            modifier = Modifier.fillMaxWidth().height(56.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (state.running) Danger else Accent,
                contentColor = if (state.running) Color(0xFF2B0606) else AccentDark,
            ),
            shape = RoundedCornerShape(14.dp),
        ) {
            Text(
                if (state.running) "Parar hotspot e proxies" else "Ligar hotspot e proxies",
                fontSize = 17.sp, fontWeight = FontWeight.Bold,
            )
        }

        OutlinedButton(
            onClick = { showHelp = !showHelp },
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = Accent),
            border = androidx.compose.foundation.BorderStroke(1.5.dp, Accent),
            shape = RoundedCornerShape(14.dp),
        ) { Text("Como conectar o cliente", fontWeight = FontWeight.SemiBold) }

        if (showHelp) {
            val host = if (state.running) state.hostIp else "192.168.49.1"
            val p = if (state.running) state.proxyPort else (port.toIntOrNull() ?: 8282)
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Surface, contentColor = OnSurface),
                shape = RoundedCornerShape(16.dp),
            ) {
                Text(
                    "1) No cliente, conecte no Wi-Fi ${state.ssid.ifEmpty { "DIRECT-ZR-..." }} com a senha acima.\n\n" +
                    "2) WhatsApp no cliente: Configuracoes > Armazenamento e dados > Proxy > Usar proxy.\n" +
                    "   Endereco do proxy: $host\n" +
                    "   Porta do chat: 5222   (alternativa TLS: 8443)\n" +
                    "   Porta de midia: 7777   (alternativa: 8587)\n" +
                    "   Atencao: NAO use 443/587 direto - sem root o Android nao abre " +
                    "portas abaixo de 1024. E nao use a porta $p no WhatsApp, ela e do " +
                    "proxy generico. (Se o cliente ja estiver com 443/587 E com o proxy " +
                    "de sistema do passo 3, tambem funciona: o ZRelay mapeia.)\n\n" +
                    "3) Internet geral no cliente (navegador etc.): proxy manual do Wi-Fi " +
                    "para $host, porta $p (HTTP/SOCKS5).\n" +
                    "   Android: Wi-Fi > rede > Proxy > Manual. iOS: Wi-Fi > (i) > Proxy > Manual. " +
                    "Windows: Rede e Internet > Proxy > Manual.\n\n" +
                    "4) Chamadas de voz/video do WhatsApp nao passam por proxy (limitacao do WhatsApp); " +
                    "mensagens, audios, fotos, videos e documentos passam.",
                    Modifier.padding(16.dp), color = OnSurface, fontSize = 15.sp, lineHeight = 21.sp,
                )
            }
        }

        // Logs (secao isolada: atualizar log nao recompoe a tela toda)
        LogSection(
            enabled = logEnabled,
            onToggle = { on ->
                logEnabled = on
                prefs.logEnabled = on
                ConnectionLog.enabled = on
            },
        )
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row {
        Text("$label: ", color = Muted, fontSize = 15.sp)
        Text(value, color = OnSurface, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
    }
}

fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
    bytes < 1024 * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
    else -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
}

@Composable
private fun LogSection(enabled: Boolean, onToggle: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Logs de conexao", fontWeight = FontWeight.Bold, fontSize = 18.sp, color = OnBg)
        Spacer(Modifier.weight(1f))
        Text(
            if (enabled) "Ligado" else "Desligado",
            color = if (enabled) Accent else Muted,
            fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
        )
        Spacer(Modifier.width(8.dp))
        Switch(
            checked = enabled,
            onCheckedChange = onToggle,
            colors = SwitchDefaults.colors(
                checkedThumbColor = AccentDark,
                checkedTrackColor = Accent,
                uncheckedThumbColor = Muted,
                uncheckedTrackColor = SurfaceVariant,
                uncheckedBorderColor = Muted,
            ),
        )
        if (enabled) {
            TextButton(onClick = { ConnectionLog.clear() }) {
                Text("Limpar", color = Accent, fontWeight = FontWeight.SemiBold)
            }
        }
    }
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Surface, contentColor = OnSurface),
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (!enabled) {
                Text(
                    "Log desligado: nada e gravado nem exibido (menos CPU e bateria). " +
                    "Os contadores de trafego e conexoes continuam funcionando. " +
                    "Ligue para diagnosticar.",
                    color = Muted, fontSize = 14.sp, lineHeight = 19.sp,
                )
            } else {
                val logs by ConnectionLog.entries.collectAsState()
                if (logs.isEmpty()) {
                    Text("Nenhuma conexao ainda. Conecte um cliente e use o WhatsApp ou o navegador.",
                        color = Muted, fontSize = 14.sp)
                } else {
                    logs.take(30).forEach { entry ->
                        Text(
                            "${entry.time}  ${entry.protocol}  ${entry.target}  ${entry.detail}",
                            color = if (entry.ok) OnSurface else Danger,
                            fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 16.sp,
                        )
                    }
                }
            }
        }
    }
}
