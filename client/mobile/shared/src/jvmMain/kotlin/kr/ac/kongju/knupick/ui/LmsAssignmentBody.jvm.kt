package kr.ac.kongju.knupick.ui

import androidx.compose.runtime.Composable

@Composable
internal actual fun AssignmentBody(
    html: String, baseUrl: String, loadImage: suspend (String) -> ByteArray, openLink: (String) -> Unit,
    emptyContent: @Composable () -> Unit,
) = PlainAssignmentBody(html, emptyContent)
