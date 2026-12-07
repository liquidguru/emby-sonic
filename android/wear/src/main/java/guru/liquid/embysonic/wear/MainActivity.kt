package guru.liquid.embysonic.wear

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.MessageClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable

/** Stage 1: find the phone, say hello, and ask it to carry on playing. */
class MainActivity : ComponentActivity(), MessageClient.OnMessageReceivedListener {

    private var status by mutableStateOf("Looking for phone…")
    private var phoneId by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Column(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("liquidWave", style = MaterialTheme.typography.titleMedium)
                    Text(status, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodySmall)
                    Button(
                        enabled = phoneId != null,
                        onClick = { send("/lw/continue", "Asking phone…") },
                    ) { Text("Continue") }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        Wearable.getMessageClient(this).addListener(this)
        findPhone()
    }

    override fun onPause() {
        Wearable.getMessageClient(this).removeListener(this)
        super.onPause()
    }

    override fun onMessageReceived(event: MessageEvent) {
        val text = String(event.data)
        when (event.path) {
            "/lw/pong" -> status = "Phone connected (liquidWave $text)"
            "/lw/result" -> status = text
        }
    }

    private fun findPhone() {
        Wearable.getCapabilityClient(this)
            .getCapability("liquidwave_phone", CapabilityClient.FILTER_REACHABLE)
            .addOnSuccessListener { info ->
                val node = info.nodes.firstOrNull { it.isNearby } ?: info.nodes.firstOrNull()
                phoneId = node?.id
                if (node == null) {
                    status = "Phone not reachable, or it needs the latest liquidWave"
                } else {
                    send("/lw/ping", "Saying hello…")
                }
            }
            .addOnFailureListener { status = "Watch link unavailable" }
    }

    private fun send(path: String, waiting: String) {
        val node = phoneId ?: return
        status = waiting
        Wearable.getMessageClient(this)
            .sendMessage(node, path, null)
            .addOnFailureListener { status = "Could not reach phone" }
    }
}
