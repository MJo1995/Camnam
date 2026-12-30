package com.camnam.app.ui

import android.content.Context
import android.graphics.Color
import android.os.Bundle
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.fragment.app.FragmentActivity
import com.camnam.app.compat.LocaleCompat
import com.camnam.app.ui.navigation.MainShell
import com.camnam.app.ui.navigation.MainShellViewModel
import com.camnam.app.ui.theme.CamNamTheme
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class MainActivity : FragmentActivity() {

    private val shellViewModel: MainShellViewModel by viewModels()

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleCompat.wrapContextForLocale(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        setContent {
            CamNamTheme {
                MainShell(
                    viewModel = shellViewModel,
                    onSelectLanguage = { tag ->
                        LocaleCompat.applyAppLocale(this@MainActivity, tag)
                    },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        shellViewModel.refreshReadiness()
    }
}
