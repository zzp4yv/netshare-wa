package com.netsharewa.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.netsharewa.core.HotspotStateHolder
import com.netsharewa.core.Prefs
import com.netsharewa.service.HotspotService

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { MainScreen() } }
    }
}

@Composable
fun MainScreen() {
    val context = LocalContext.current
    val state by HotspotStateHolder.state.collectAsState()
    val prefs = remember { Prefs(context) }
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
        prefs.ssidSuffix = ssid.trim().ifEmpty { "NetShareWA" }
        prefs.passphrase = pass.ifBlank { "netshare123" }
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
        Text("NetShareWA", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text("Hotspot Wi-Fi Direct sem root + proxy HTTP/SOCKS5 otimizado para midia do WhatsApp.")

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Status: ${state.status}", fontWeight = FontWeight.SemiBold)
                state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (state.running) {
                    Text("SSID: ${state.ssid}")
                    Text("Senha: ${state.passphrase}")
                    Text("Proxy: ${state.hostIp}:${state.proxyPort}  (HTTP e SOCKS5)")
                    Text("Conexoes ativas: ${state.activeConnections}")
                    Text("Upload: ${formatBytes(state.bytesUp)}   Download: ${formatBytes(state.bytesDown)}")
                    Text("Clientes: " + if (state.clients.isEmpty()) "nenhum" else state.clients.joinToString())
                }
            }
        }

        OutlinedTextField(ssid, { ssid = it }, label = { Text("Nome da rede (sufixo)") },
            enabled = !state.running, modifier = Modifier.fillMaxWidth(), singleLine = true)
        OutlinedTextField(pass, { pass = it }, label = { Text("Senha (min. 8 caracteres)") },
            enabled = !state.running, modifier = Modifier.fillMaxWidth(), singleLine = true)
        OutlinedTextField(port, { port = it.filter(Char::isDigit) }, label = { Text("Porta do proxy") },
            enabled = !state.running, modifier = Modifier.fillMaxWidth(), singleLine = true)

        Button(onClick = ::toggle, modifier = Modifier.fillMaxWidth()) {
            Text(if (state.running) "Parar hotspot e proxy" else "Ligar hotspot e proxy")
        }
        OutlinedButton(onClick = { showHelp = !showHelp }, modifier = Modifier.fillMaxWidth()) {
            Text("Como conectar o cliente")
        }
        if (showHelp) {
            val host = if (state.running) state.hostIp else "192.168.49.1"
            val p = if (state.running) state.proxyPort else (port.toIntOrNull() ?: 8282)
            Text(
                "1) No cliente, conecte no Wi-Fi ${state.ssid.ifEmpty { "DIRECT-NW-..." }} com a senha acima.\n\n" +
                "2) Android: Configuracoes > Wi-Fi > rede conectada > Proxy > Manual. " +
                "Host $host, porta $p.\n\n" +
                "3) iOS: Ajustes > Wi-Fi > (i) > Configurar Proxy > Manual. " +
                "Servidor $host, porta $p.\n\n" +
                "4) Windows: Configuracoes > Rede e Internet > Proxy > Manual. " +
                "Endereco $host, porta $p.\n\n" +
                "5) WhatsApp (recomendado): no WhatsApp do cliente, Configuracoes > " +
                "Armazenamento e dados > Proxy > Usar proxy. Host $host, porta $p. " +
                "Isso forca audio, foto, video, figurinha e documento pelo tunel SOCKS5, " +
                "mesmo quando o Android ignora o proxy do sistema."
            )
        }
    }
}

fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
    bytes < 1024 * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
    else -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
}
