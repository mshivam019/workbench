package dev.pocket.workbench

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The app's only loading visuals: a wavy circular spinner. Screens show it in the top app bar
 * while a background command runs, centered while their content is unavailable, or inline
 * beside the control that is waiting. No linear progress bars, so content never shifts.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
internal object Loading {
    @Composable fun Spinner(modifier: Modifier = Modifier, size: Dp = 24.dp) {
        val width = with(LocalDensity.current) { (if (size < 32.dp) 2.5.dp else 4.dp).toPx() }
        val stroke = remember(width) { Stroke(width = width, cap = StrokeCap.Round) }
        CircularWavyProgressIndicator(modifier = modifier.size(size), stroke = stroke, trackStroke = stroke)
    }

    /** App-bar slot: a spinner while busy, otherwise [idle] (usually a refresh action). */
    @Composable fun BarAction(busy: Boolean, idle: @Composable () -> Unit = {}) {
        if (busy) Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { Spinner() } else idle()
    }

    /** Fills the content area when there is nothing to show until the load finishes. */
    @Composable fun Placeholder(label: String? = null, modifier: Modifier = Modifier) {
        Column(
            modifier.fillMaxSize().padding(32.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spinner(size = 48.dp)
            if (label != null) Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
