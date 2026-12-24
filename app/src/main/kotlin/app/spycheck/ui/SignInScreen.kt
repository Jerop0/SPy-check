package app.spycheck.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.spycheck.cloud.CloudModel

@Composable
fun Field(
    label: String, value: String, keyboard: KeyboardType = KeyboardType.Text, secret: Boolean = false, note: String? = null, onChange: (String) -> Unit,
) = OutlinedTextField(
    value, onChange, Modifier.fillMaxWidth().testTag(label), label = { Text(label) }, singleLine = true,
    keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else keyboard, autoCorrectEnabled = false),
    visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
    supportingText = note?.let { { Text(it) } },
)

@Composable
fun Message(model: CloudModel) {
    val message by model.message.collectAsStateWithLifecycle()
    message?.let { Text(it, Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
}

/** Sign in, sign up and a forgotten password, one step at a time. */
@Composable
fun SignInScreen(model: CloudModel) {
    val cloud = model.cloud
    val busy by model.busy.collectAsStateWithLifecycle()
    var step by rememberSaveable { mutableStateOf("signin") }
    var name by rememberSaveable { mutableStateOf("") }
    var email by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") } // not saved to disk on purpose
    var code by rememberSaveable { mutableStateOf("") }
    fun go(to: String) {
        model.message.value = null
        code = ""
        step = to
    }
    LaunchedEffect(Unit) { model.message.value = null }

    Page(
        when (step) {
            "signup" -> "Create an account"
            "verify", "reset" -> "Check your email"
            "forgot" -> "Forgot password"
            else -> "Account"
        },
    ) {
        item {
            Column(Modifier.padding(horizontal = edge), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!cloud.available) {
                    Soft("This version of the app is not connected to a server, so accounts, backup and family are switched off. All checks on your phone work without them.")
                    return@Column
                }
                when (step) {
                    "signin" -> Soft("Optional. An account adds encrypted backup, synchronization between your phones and a family view. The checks work without it.")
                    "verify" -> Soft("We sent a 6-digit code to $email. It works for 15 minutes.")
                    "forgot" -> Soft("We send a code to your email. With it you choose a new password.")
                    "reset" -> Soft("If $email has an account, a 6-digit code is on its way.")
                }
                if (step == "signup") Field("Your name", name, note = "Shown to people in your family") { name = it }
                if (step == "signin" || step == "signup" || step == "forgot") Field("Email", email, KeyboardType.Email) { email = it.trim() }
                if (step == "verify" || step == "reset") Field("Code", code, KeyboardType.Number) { code = it.filter(Char::isDigit).take(6) }
                // After the app was closed in between, the password is no longer known and is asked again.
                var askAgain by remember(step) { mutableStateOf(step == "verify" && password.isEmpty()) }
                if (step == "signin" || step == "signup" || step == "reset" || askAgain) {
                    Field(if (step == "reset") "New password" else "Password", password, secret = true, note = if (step == "signup" || step == "reset") "At least 10 characters" else null) { password = it }
                }
                Message(model)
                val strong = password.length >= 10
                when (step) {
                    "signin" -> {
                        Main("Sign in", !busy && email.isNotEmpty() && password.isNotEmpty()) { model.act { cloud.login(email, password) } }
                        TextButton({ go("signup") }) { Text("Create an account") }
                        TextButton({ go("forgot") }) { Text("Forgot password") }
                    }
                    "signup" -> {
                        Main("Send me a code", !busy && email.isNotEmpty() && name.isNotBlank() && strong) { model.act({ cloud.register(email, password, name.trim()) }) { go("verify") } }
                        TextButton({ go("signin") }) { Text("I have an account") }
                    }
                    "verify" -> {
                        Main("Create account", !busy && code.length == 6 && strong) { model.act { cloud.verify(email, password, code) } }
                        TextButton({ go("signup") }) { Text("Send a new code") }
                    }
                    "forgot" -> {
                        Main("Send me a code", !busy && email.isNotEmpty()) {
                            model.act({ cloud.forgot(email) }) {
                                password = ""
                                go("reset")
                            }
                        }
                        TextButton({ go("signin") }) { Text("Back to sign in") }
                    }
                    "reset" -> {
                        Main("Save and sign in", !busy && code.length == 6 && strong) { model.act { cloud.reset(email, code, password) } }
                        TextButton({ go("forgot") }) { Text("Send a new code") }
                    }
                }
            }
        }
    }
}
