package kr.ac.kongju.knupick.ui

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable internal actual fun DocumentBodyView(html: String, text: String, baseUrl: String, modifier: Modifier) {
    Text(text, modifier.verticalScroll(rememberScrollState()))
}
