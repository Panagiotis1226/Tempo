package app.tempo.player.ui

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import app.tempo.player.R
import app.tempo.player.repo
import kotlinx.coroutines.launch

class LoginActivity : ComponentActivity() {
    private lateinit var url: EditText
    private lateinit var user: EditText
    private lateinit var pass: EditText
    private lateinit var error: TextView
    private lateinit var progress: View
    private lateinit var signIn: View
    private var editing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_login)
        url = findViewById(R.id.url)
        user = findViewById(R.id.user)
        pass = findViewById(R.id.pass)
        error = findViewById(R.id.error)
        progress = findViewById(R.id.progress)
        signIn = findViewById(R.id.signIn)

        val adding = intent.getBooleanExtra(ADD, false)
        editing = intent.getBooleanExtra(EDIT, false) && repo.account != null
        if (adding) findViewById<TextView>(R.id.heading)?.text = "Add a user"
        if (editing) {
            findViewById<TextView>(R.id.heading)?.text = "Edit user"
            findViewById<TextView>(R.id.intro)?.text = "Change the server address, username or password your provider gave you. " +
                "The new details are checked before they are saved, and your favourites, resume positions and locks are kept."
            (signIn as TextView).text = "Save"
        }
        if (!adding) repo.account?.let {
            url.setText(it.baseUrl)
            user.setText(it.username)
            pass.setText(it.password)
        }
        signIn.setOnClickListener { submit() }
        pass.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) {
                submit(); true
            } else false
        }
        url.requestFocus()
    }

    private fun submit() {
        val u = url.text.toString().trim()
        val n = user.text.toString().trim()
        val p = pass.text.toString().trim()
        if (u.isEmpty() || n.isEmpty() || p.isEmpty()) {
            error.text = "Enter the server address, username and password"
            return
        }
        error.text = ""
        progress.visibility = View.VISIBLE
        signIn.isEnabled = false
        lifecycleScope.launch {
            try {
                if (editing) {
                    // The same user with new details: nothing stored for it is lost.
                    repo.editAccount(u, n, p)
                    toast("Saved")
                } else repo.login(u, n, p)
                repo.startSync(repo.staleKinds())
                startActivity(
                    Intent(this@LoginActivity, HomeActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                )
                finish()
            } catch (e: Exception) {
                error.text = (e.message ?: "Sign-in failed") + if (editing) "\nNothing was changed." else ""
                progress.visibility = View.GONE
                signIn.isEnabled = true
            }
        }
    }

    companion object {
        /** Set when another user is being added, so the form starts empty. */
        const val ADD = "add"

        /** Set to change the details of the user that is signed in, rather than sign in as another. */
        const val EDIT = "edit"
    }
}
