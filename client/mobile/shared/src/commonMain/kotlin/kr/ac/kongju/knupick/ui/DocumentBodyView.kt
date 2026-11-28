package kr.ac.kongju.knupick.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable
internal expect fun DocumentBodyView(html: String, text: String, baseUrl: String, modifier: Modifier)

internal fun documentBodyHtml(body: String) = """<!doctype html><html lang="ko"><head>
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src 'self' data:; style-src 'unsafe-inline'">
<style>body{margin:12px;color:#14253f;font:14px/1.7 sans-serif;background:white}
p{white-space:normal;overflow-wrap:break-word}table{border-collapse:collapse;width:100%;font-size:12px;line-height:1.5;margin:12px 0}
th,td{border:1px solid #d9e2ed;padding:5px;word-break:keep-all;overflow-wrap:break-word;min-width:22px}
th{background:#e8f1fb}img{max-width:100%;height:auto}caption{font-weight:bold;text-align:left}</style>
</head><body>$body</body></html>"""
