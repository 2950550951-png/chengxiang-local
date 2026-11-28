package com.chengxiang.local

import android.graphics.Color
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color as ComposeColor
import com.chengxiang.local.ui.ChengXiangScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        setContent { AppTheme { ChengXiangScreen() } }
    }
}

@Composable
private fun AppTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = ComposeColor(0xFFE5B574),
            onPrimary = ComposeColor(0xFF171006),
            background = ComposeColor(0xFF080B0F),
            onBackground = ComposeColor(0xFFF2EDE3),
            surface = ComposeColor(0xFF11171F),
            onSurface = ComposeColor(0xFFF2EDE3),
        ),
        content = content,
    )
}
