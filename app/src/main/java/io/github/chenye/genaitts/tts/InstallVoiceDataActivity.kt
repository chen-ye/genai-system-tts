package io.github.chenye.genaitts.tts

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import io.github.chenye.genaitts.MainActivity

class InstallVoiceDataActivity : ComponentActivity() {
    private val launcher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        setResult(if (result.resultCode == Activity.RESULT_CANCELED) Activity.RESULT_CANCELED else Activity.RESULT_OK)
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_INSTALL_MODE, true)
        }
        launcher.launch(launchIntent)
    }
}
