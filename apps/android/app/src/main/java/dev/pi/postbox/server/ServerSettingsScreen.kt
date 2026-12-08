package dev.pi.postbox.server

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.pi.postbox.onboarding.*
import dev.pi.postbox.protocol.ProtocolMismatchNotice
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ServerSettingsScreen(
    servers: List<ConfiguredServer>,
    onSave: (List<ConfiguredServer>) -> Unit,
    onReverify: (ConfiguredServer) -> Unit,
    onChatSettings: (ConfiguredServer) -> Unit,
    onBack: () -> Unit
) {
    androidx.activity.compose.BackHandler(onBack = onBack)
    val scope = rememberCoroutineScope()
    var url by rememberSaveable { mutableStateOf("") }
    var label by rememberSaveable { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var mismatch by remember { mutableStateOf<dev.pi.postbox.protocol.ProtocolMismatch?>(null) }
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        TextButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("Back to inbox") }
        Text("Servers", style = MaterialTheme.typography.headlineMedium)
        Text("Questions from all servers appear in one inbox. Each server keeps its own connection and shared Chat settings.")
        servers.forEach { server ->
            key(server.id) {
                var editLabel by rememberSaveable(server.label) { mutableStateOf(server.label) }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(server.baseUrl, style = MaterialTheme.typography.bodyMedium)
                        OutlinedTextField(editLabel, { editLabel = it }, enabled = !checking, label = { Text("Display label (optional)") }, modifier = Modifier.fillMaxWidth())
                        TextButton(enabled = !checking, onClick = { onSave(servers.map { if (it.id == server.id) it.copy(label = editLabel.trim()) else it }) }) { Text("Save label") }
                        TextButton(enabled = !checking, onClick = {
                            checking = true
                            scope.launch {
                                val result = withContext(Dispatchers.IO) { OkHttpPostboxHealthVerifier().verify(server.baseUrl) }
                                checking = false
                                mismatch = (result as? HealthVerificationResult.IncompatibleProtocol)?.mismatch
                                message = if (result is HealthVerificationResult.Valid) "${server.displayName}: verified · v${result.version} · build ${result.buildId}" else "${server.displayName}: verification failed. Check this server and try again."
                                if (result is HealthVerificationResult.Valid) onReverify(server)
                            }
                        }) { Text("Re-verify ${server.displayName}") }
                        TextButton(onClick = { onChatSettings(server) }) { Text("Chat settings for ${server.displayName}") }
                        TextButton(enabled = !checking, onClick = { onSave(servers.filterNot { it.id == server.id }) }) { Text("Remove ${server.displayName}") }
                    }
                }
            }
        }
        HorizontalDivider()
        Text("Add server", style = MaterialTheme.typography.titleLarge)
        OutlinedTextField(url, { url = it }, enabled = !checking, label = { Text("Server URL") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(label, { label = it }, enabled = !checking, label = { Text("Display label (optional)") }, modifier = Modifier.fillMaxWidth())
        Button(enabled = !checking, onClick = {
            val normalized = ServerUrlNormalizer.normalize(url)
            if (normalized !is ServerUrlValidationResult.Valid) {
                message = "Enter an explicit HTTPS server URL (local HTTP is supported for development)."
            } else if (servers.any { it.baseUrl == normalized.baseUrl }) {
                message = "This server is already configured."
            } else {
                checking = true
                scope.launch {
                    val (result, duplicate) = withContext(Dispatchers.IO) {
                        val verifier = OkHttpPostboxHealthVerifier()
                        val verified = verifier.verify(normalized.baseUrl)
                        verified to (verified as? HealthVerificationResult.Valid)?.let { findDuplicateServer(it, servers) }
                    }
                    checking = false
                    mismatch = (result as? HealthVerificationResult.IncompatibleProtocol)?.mismatch
                    if (duplicate != null) {
                        message = "This is the same Postbox server as ${duplicate.displayName}. It is already configured."
                    } else if (result is HealthVerificationResult.Valid) {
                        onSave(servers + ConfiguredServer(normalized.baseUrl, label.trim(), result.instanceId))
                        url = ""; label = ""; message = "Server added."
                    } else message = "Could not verify this Postbox server. Check the URL and connection."
                }
            }
        }) { Text(if (checking) "Checking…" else "Verify and add server") }
        message?.let { Text(it) }
        mismatch?.let { ProtocolMismatchNotice(it) }
    }
}

internal suspend fun findDuplicateServer(
    candidate: HealthVerificationResult.Valid,
    servers: List<ConfiguredServer>,
    verifier: PostboxHealthVerifier = OkHttpPostboxHealthVerifier(client = okhttp3.OkHttpClient.Builder()
        .connectTimeout(1, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(1, java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(1_200, java.util.concurrent.TimeUnit.MILLISECONDS).build()),
    timeoutMs: Long = 1_500,
    probe: suspend (String) -> HealthVerificationResult = { url -> withContext(Dispatchers.IO) { verifier.verify(url) } }
): ConfiguredServer? = supervisorScope {
    val instanceId = candidate.instanceId ?: return@supervisorScope null
    servers.map { server -> async {
        val live = withTimeoutOrNull(timeoutMs) { probe(server.baseUrl) }
        // A live instance overrides stale cached identity; the cache is only an offline fallback.
        val identity = if (live is HealthVerificationResult.Valid) live.instanceId else server.instanceId
        server.takeIf { identity == instanceId }
    } }.awaitAll().firstOrNull { it != null }
}
