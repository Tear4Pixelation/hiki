package io.hiki.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import io.hiki.app.export.AndroidDocumentCreator
import io.hiki.app.accounts.AndroidImagePicker
import io.hiki.app.AndroidHiki
import io.hiki.app.AndroidHikiApp
import io.hiki.app.accounts.AndroidSignInCallbacks
import io.hiki.app.sync.AppVisibility

class MainActivity : ComponentActivity() {
    /** The system picker for workspace icons (Workspace settings → General). */
    private val imagePicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri -> AndroidImagePicker.deliver(uri) }

    /** The system "Create document" picker for saving exports and other files the app writes. */
    private val documentCreator = registerForActivityResult(
        object : ActivityResultContract<AndroidDocumentCreator.Request, Uri?>() {
            override fun createIntent(context: Context, input: AndroidDocumentCreator.Request): Intent = input.intent()

            override fun parseResult(resultCode: Int, intent: Intent?): Uri? = AndroidDocumentCreator.parseResult(resultCode, intent)
        },
    ) { uri -> AndroidDocumentCreator.deliver(uri) }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        AndroidImagePicker.attach { mimeType -> imagePicker.launch(mimeType) }
        AndroidDocumentCreator.attach { request -> documentCreator.launch(request) }
        deliverSignInCallback(intent)
        setContent {
            AndroidHikiApp(applicationContext)
        }
    }

    /** The browser returns from the app sign-in with `io.hiki:/callback?…` (singleTask: this activity). */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        deliverSignInCallback(intent)
    }

    private fun deliverSignInCallback(intent: Intent?) {
        val uri = intent?.data ?: return
        AndroidSignInCallbacks.deliver(uri)
    }

    // A28: the app in the background withdraws the user's presence; back in front, it announces them again.
    override fun onStart() {
        super.onStart()
        AppVisibility.report(true)
    }

    // Flush hooks (docs/operations.md §5.3): the process may be killed any time after onStop.
    override fun onPause() {
        AndroidHiki.flushInBackground()
        super.onPause()
    }

    override fun onStop() {
        AppVisibility.report(false)
        AndroidHiki.flushInBackground()
        super.onStop()
    }
}
