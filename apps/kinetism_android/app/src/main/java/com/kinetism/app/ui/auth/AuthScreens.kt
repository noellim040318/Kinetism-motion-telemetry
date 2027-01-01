package com.kinetism.app.ui.auth

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.kinetism.app.BuildConfig
import com.kinetism.app.R
import com.kinetism.data.backend.BackendException
import com.kinetism.data.backend.KinetismBackend
import com.kinetism.data.backend.SignUpResult
import com.kinetism.data.demo.DemoRole
import com.kinetism.ui.components.Banner
import com.kinetism.ui.components.KCard
import com.kinetism.ui.components.PrimaryButton
import com.kinetism.ui.components.QuietButton
import com.kinetism.ui.components.SecondaryButton
import com.kinetism.ui.components.Tone
import com.kinetism.ui.theme.Kin
import kotlinx.coroutines.launch

/** The clinical boundary, shown before anyone uses the app. */
const val DISCLAIMER =
    "Kinetism is development software, not a clinically validated medical device. Automatic grades are provisional estimates for a physiotherapist to review; force and torque are estimates, not measurements."

private enum class AuthPage { WELCOME, SIGN_IN, SIGN_UP }

/** Welcome → sign in / create account, or try the demo without an account. */
@Composable
fun AuthFlow(
    backend: KinetismBackend?,
    onStartDemo: (DemoRole) -> Unit,
) {
    var page by rememberSaveable { mutableStateOf(AuthPage.WELCOME) }
    Box(Modifier.fillMaxSize().systemBarsPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            when (page) {
                AuthPage.WELCOME -> Welcome(backend != null, { page = AuthPage.SIGN_IN }, { page = AuthPage.SIGN_UP }, onStartDemo)
                AuthPage.SIGN_IN -> SignIn(backend, onBack = { page = AuthPage.WELCOME }, onCreate = { page = AuthPage.SIGN_UP })
                AuthPage.SIGN_UP -> SignUp(backend, onBack = { page = AuthPage.WELCOME }, onSignIn = { page = AuthPage.SIGN_IN })
            }
        }
    }
}

@Composable
private fun Brand() {
    Column(Modifier.fillMaxWidth().padding(top = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier
                .size(88.dp)
                .background(Kin.Surface, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Image(painterResource(R.drawable.ic_launcher_foreground), contentDescription = null, modifier = Modifier.size(88.dp))
        }
        Spacer(Modifier.height(12.dp))
        Text("Kinetism", style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.Bold)
        Text(
            "Home arm rehabilitation with your physiotherapist",
            style = MaterialTheme.typography.bodyLarge,
            color = Kin.Muted,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun Welcome(
    serverConfigured: Boolean,
    onSignIn: () -> Unit,
    onSignUp: () -> Unit,
    onStartDemo: (DemoRole) -> Unit,
) {
    Brand()
    if (serverConfigured) {
        PrimaryButton("Sign in", onSignIn)
        SecondaryButton("Create a patient account", onSignUp, Modifier.fillMaxWidth())
    } else {
        Banner("This build has no Kinetism server configured. You can explore everything in the demo.", tone = Tone.WARN)
    }
    KCard {
        Text("Try the demo", style = MaterialTheme.typography.titleMedium)
        Text(
            demoIntroText(engineeringAvailable = BuildConfig.DEBUG),
            style = MaterialTheme.typography.bodyMedium,
            color = Kin.Muted,
        )
        Spacer(Modifier.height(12.dp))
        SecondaryButton("As a patient and caregiver", { onStartDemo(DemoRole.PATIENT) }, Modifier.fillMaxWidth())
        Spacer(Modifier.height(8.dp))
        SecondaryButton("As a physiotherapist", { onStartDemo(DemoRole.PHYSIO) }, Modifier.fillMaxWidth())
    }
    Text(DISCLAIMER, style = MaterialTheme.typography.bodySmall, color = Kin.Faint, textAlign = TextAlign.Center)
}

@Composable
private fun SignIn(
    backend: KinetismBackend?,
    onBack: () -> Unit,
    onCreate: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var email by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var busy by rememberSaveable { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    Brand()
    Text("Sign in", style = MaterialTheme.typography.headlineSmall)
    EmailField(email) { email = it }
    PasswordField(password, "Password") { password = it }
    error?.let { Banner(it, tone = Tone.ERROR) }
    PrimaryButton(
        "Sign in",
        enabled = email.contains('@') && password.isNotEmpty() && backend != null,
        loading = busy,
        onClick = {
            busy = true
            error = null
            scope.launch {
                try {
                    backend?.signIn(email, password)
                } catch (e: BackendException) {
                    error = e.message
                } finally {
                    busy = false
                }
            }
        },
    )
    QuietButton("No account yet? Create one", onCreate, Modifier.fillMaxWidth())
    QuietButton("Back", onBack, Modifier.fillMaxWidth(), color = Kin.Muted)
    Text(
        "Physiotherapist accounts are set up by your clinic's Kinetism administrator. Forgot your password? Ask your physiotherapist or administrator to reset it.",
        style = MaterialTheme.typography.bodySmall,
        color = Kin.Faint,
    )
}

@Composable
private fun SignUp(
    backend: KinetismBackend?,
    onBack: () -> Unit,
    onSignIn: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var name by rememberSaveable { mutableStateOf("") }
    var email by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var busy by rememberSaveable { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    var confirmEmail by rememberSaveable { mutableStateOf(false) }
    Brand()
    Text("Create a patient account", style = MaterialTheme.typography.headlineSmall)
    Text(
        "After signing up, enter the invitation code from your physiotherapist to link your account to your patient record.",
        style = MaterialTheme.typography.bodyMedium,
        color = Kin.Muted,
    )
    if (confirmEmail) {
        Banner("Account created. Open the email we sent you to confirm it, then sign in.", tone = Tone.GOOD)
        PrimaryButton("Go to sign in", onSignIn)
        return
    }
    OutlinedTextField(
        name,
        { name = it.take(200) },
        label = { Text("Full name (so your physiotherapist recognises you)") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
    )
    EmailField(email) { email = it }
    PasswordField(password, "Password (at least 8 characters)") { password = it }
    error?.let { Banner(it, tone = Tone.ERROR) }
    PrimaryButton(
        "Create account",
        enabled = name.isNotBlank() && email.contains('@') && password.length >= 8 && backend != null,
        loading = busy,
        onClick = {
            busy = true
            error = null
            scope.launch {
                try {
                    if (backend?.signUp(email, password, name) == SignUpResult.ConfirmEmail) confirmEmail = true
                } catch (e: BackendException) {
                    error = e.message
                } finally {
                    busy = false
                }
            }
        },
    )
    QuietButton("Already have an account? Sign in", onSignIn, Modifier.fillMaxWidth())
    QuietButton("Back", onBack, Modifier.fillMaxWidth(), color = Kin.Muted)
}

@Composable
private fun EmailField(
    value: String,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value,
        { onChange(it.trim()) },
        label = { Text("Email") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next),
    )
}

@Composable
private fun PasswordField(
    value: String,
    label: String,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value,
        onChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
    )
}

/** Leaving the demo clears its patients and results, not the engineering recording files of a debug build. */
internal fun demoIntroText(engineeringAvailable: Boolean): String = "Synthetic patients and a simulated sensor. Nothing is sent anywhere, and the demo's data is cleared when you leave it." +
    if (engineeringAvailable) " Engineering recording files are separate: they stay on this phone." else ""
