package com.example.nowatermark

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.example.nowatermark.ui.HomeScreen
import com.example.nowatermark.ui.theme.NoWatermarkTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            NoWatermarkTheme {
                HomeScreen()
            }
        }
    }
}
