package app.yingliu.player

import android.content.SharedPreferences
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.withResumed

internal enum class GateAction(val label: String) {
    Enable("开启应用锁"),
    Disable("关闭应用锁"),
    Unlock("解锁映流"),
}

internal class AppGate(private val prefs: SharedPreferences) {
    var enabled by mutableStateOf(prefs.getBoolean("lockApplication", false))
        private set

    var locked by mutableStateOf(enabled)
        private set

    var pending by mutableStateOf<GateAction?>(null)
        private set

    var message by mutableStateOf("")
        private set

    var showingPrompt = false
    var autoPrompt = enabled

    fun request(action: GateAction) {
        if (pending != null || (locked && action != GateAction.Unlock)) return
        message = ""
        pending = action
    }

    fun finish(success: Boolean, error: String = "") {
        val action = pending ?: return
        showingPrompt = false
        pending = null
        message = error
        if (!success) return
        if (action != GateAction.Unlock) {
            enabled = action == GateAction.Enable
            prefs.edit { putBoolean("lockApplication", enabled) }
        }
        locked = false
        autoPrompt = false
    }

    fun lock() {
        if (!enabled) return
        locked = true
        autoPrompt = pending == null
    }
}

@Composable
internal fun ProtectedApp(m: PlayerModel, content: @Composable () -> Unit) {
    val gate = m.gate
    val activity = LocalActivity.current as FragmentActivity
    val prompt =
        remember(activity, gate) {
            BiometricPrompt(
                activity,
                activity.mainExecutor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(
                        result: BiometricPrompt.AuthenticationResult
                    ) {
                        gate.finish(true)
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        val cancelled =
                            errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                                errorCode == BiometricPrompt.ERROR_CANCELED
                        gate.finish(false, if (cancelled) "已取消验证，请重新解锁" else errString.toString())
                    }
                },
            )
        }
    val secure = gate.enabled || m.tools.unlocked
    SideEffect {
        if (secure) activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
    LaunchedEffect(gate.locked) {
        if (gate.locked && gate.autoPrompt) {
            gate.autoPrompt = false
            gate.request(GateAction.Unlock)
        }
    }
    LaunchedEffect(gate.pending) {
        val action = gate.pending ?: return@LaunchedEffect
        if (gate.showingPrompt) return@LaunchedEffect
        // onStop locks immediately. AndroidX ignores authenticate() after state has been saved.
        activity.lifecycle.withResumed {
            if (gate.pending != action || gate.showingPrompt) return@withResumed
            if (activity.supportFragmentManager.isStateSaved) {
                gate.finish(false, "请在应用回到前台后重试")
                return@withResumed
            }
            val methods =
                BiometricManager.Authenticators.BIOMETRIC_WEAK or
                    BiometricManager.Authenticators.DEVICE_CREDENTIAL
            if (
                BiometricManager.from(activity).canAuthenticate(methods) !=
                    BiometricManager.BIOMETRIC_SUCCESS
            ) {
                gate.finish(false, "请先在系统设置中设置锁屏凭据或录入指纹，再重试")
                return@withResumed
            }
            gate.showingPrompt = true
            try {
                prompt.authenticate(
                    BiometricPrompt.PromptInfo.Builder()
                        .setTitle(action.label)
                        .setSubtitle("使用设备指纹、面容或锁屏凭据确认身份")
                        .setAllowedAuthenticators(methods)
                        .build()
                )
            } catch (_: RuntimeException) {
                gate.finish(false, "暂时无法启动系统验证，请重试")
            }
        }
    }
    if (gate.locked) {
        Column(
            Modifier.fillMaxSize()
                .background(Night)
                .verticalScroll(rememberScrollState())
                .padding(26.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Logo(74)
            Spacer(Modifier.height(22.dp))
            Label("映流已锁定", 26, bold = true)
            Label(
                gate.message.ifEmpty { "使用系统身份验证继续" },
                15,
                Dim,
                modifier = Modifier.padding(vertical = 16.dp),
                lines = 3,
            )
            Primary("解锁映流", I.Fingerprint, enabled = gate.pending == null) {
                gate.request(GateAction.Unlock)
            }
        }
    } else content()
}

@Composable
internal fun LockOptions(m: PlayerModel) {
    val gate = m.gate
    OptionRow(
        I.Fingerprint,
        if (gate.enabled) "应用锁已开启" else "开启应用锁",
        if (gate.enabled) "切到后台即上锁，点此验证身份后关闭。" else "通过系统指纹、面容或锁屏凭据解锁。启用后禁用画中画、后台听视频及截屏。",
    ) {
        gate.request(if (gate.enabled) GateAction.Disable else GateAction.Enable)
    }
    if (gate.message.isNotBlank())
        Label(
            gate.message,
            14,
            Heart,
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp),
            lines = 3,
        )
    if (gate.enabled)
        TextButton(
            onClick = {
                m.tools.lock()
                gate.lock()
            }
        ) {
            Label("立即上锁", 15, Mint)
        }
}
