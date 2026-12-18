package com.deatrg.dnsfilter.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.deatrg.dnsfilter.ServiceLocator
import com.deatrg.dnsfilter.ui.screens.home.HomeScreen
import com.deatrg.dnsfilter.ui.theme.DnsFilterTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ServiceLocator.init(applicationContext)
        enableEdgeToEdge()
        setContent {
            DnsFilterTheme {
                HomeScreen()
            }
        }
    }
}
