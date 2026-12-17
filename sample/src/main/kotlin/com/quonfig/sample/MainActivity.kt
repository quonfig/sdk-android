package com.quonfig.sample

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.quonfig.android.Quonfig
import com.quonfig.android.QuonfigLogLevel
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as SampleApp
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) { SampleScreen(app) }
            }
        }
        if (savedInstanceState == null && intent.getBooleanExtra(SelfCheck.EXTRA, false)) {
            app.appScope.launch { SelfCheck.run(app) }
        }
    }
}

@Suppress("ktlint:standard:function-naming") // Compose functions are PascalCase.
@Composable
private fun SampleScreen(app: SampleApp) {
    val client by app.client.collectAsState()
    val initError by app.initError.collectAsState()
    Column(
        Modifier
            .safeDrawingPadding()
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Quonfig sample", style = MaterialTheme.typography.headlineSmall)
        Text(if (app.fixtureMode) "Fixture mode (in-process server, no key)" else "Live mode (quonfig.sdkKey)")
        val q = client
        when {
            initError != null -> Text("Init failed: $initError", color = MaterialTheme.colorScheme.error)
            q == null -> Text("Initializing…")
            else -> ClientPanel(app, q)
        }
    }
}

@Suppress("ktlint:standard:function-naming") // Compose functions are PascalCase.
@Composable
private fun ClientPanel(
    app: SampleApp,
    q: Quonfig,
) {
    // The documented Compose pattern: re-read the getters whenever `changes` bumps.
    val version by q.changes.collectAsState()
    val user by app.user.collectAsState()
    val scope = rememberCoroutineScope()
    var switching by remember { mutableStateOf(false) }

    val rows =
        remember(version, q) {
            listOf(
                SampleFlags.NEW_CHECKOUT to q.isEnabled(SampleFlags.NEW_CHECKOUT).toString(),
                SampleFlags.BUTTON_COLOR to q.string(SampleFlags.BUTTON_COLOR, "blue"),
                SampleFlags.RATE_LIMIT to q.int(SampleFlags.RATE_LIMIT, 100).toString(),
                SampleFlags.PRICING to q.json(SampleFlags.PRICING).toString(),
            )
        }
    val threshold = remember(version, q) { q.logLevelThreshold(SampleFlags.LOG_LEVEL) }

    Text("source: ${q.source}   ready: ${q.isReady}   changes: $version")
    Text("user.key: ${user.key}")
    HorizontalDivider()
    rows.forEach { (key, value) -> ValueRow(key, value) }
    HorizontalDivider()

    Button(
        enabled = !switching,
        onClick = {
            scope.launch {
                switching = true
                try {
                    app.switchUser(user.other)
                } finally {
                    switching = false
                }
            }
        },
    ) { Text(if (switching) "Switching…" else "Switch to ${user.other.key} (updateContext)") }

    HorizontalDivider()
    Text("Log-level gate: ${SampleFlags.LOG_LEVEL} = ${threshold ?: "unset (log everything)"}", fontWeight = FontWeight.Bold)
    QuonfigLogLevel.entries.forEach { level ->
        ValueRow(level.name, if (q.shouldLog(level, SampleFlags.LOG_LEVEL)) "logs" else "suppressed")
    }
    OutlinedButton(onClick = {
        val log = app.logger(q)
        log.debug { "debug line from the sample (user ${user.key})" }
        log.warn("warn line from the sample (user ${user.key})")
    }) { Text("Write a DEBUG and a WARN line (logcat tag Quonfig)") }

    app.fixtureServer?.let { server ->
        HorizontalDivider()
        Text("Fixture telemetry POSTs received: ${remember(version) { server.telemetryPosts }}")
    }
}

@Suppress("ktlint:standard:function-naming") // Compose functions are PascalCase.
@Composable
private fun ValueRow(
    name: String,
    value: String,
) {
    Row(Modifier.fillMaxWidth()) {
        Text(name, fontFamily = FontFamily.Monospace)
        Spacer(Modifier.weight(1f))
        Text(value, fontWeight = FontWeight.Bold)
    }
}
