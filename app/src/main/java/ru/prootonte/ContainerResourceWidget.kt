package ru.prootonte

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
fun ContainerResourceWidget(modifier: Modifier = Modifier) {
    val snapshot by ContainerServiceState.resources.collectAsState()
    val warning by ContainerServiceState.warning.collectAsState()
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.small,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("CPU ${snapshot.cpuPercent}%")
                Text("RAM ${snapshot.memoryBytes / (1024 * 1024)} МБ")
                Text("Процессы ${snapshot.processCount}")
            }
            warning?.let {
                Text(it, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}
