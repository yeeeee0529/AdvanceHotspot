@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package net.oh4ma.advancehotspot.ui.network

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.oh4ma.advancehotspot.R
import net.oh4ma.advancehotspot.ui.components.HintText
import net.oh4ma.advancehotspot.ui.components.SectionHeader
import net.oh4ma.advancehotspot.ui.components.SegmentSurface
import net.oh4ma.advancehotspot.ui.components.SegmentedGroup
import net.oh4ma.advancehotspot.ui.components.SwitchItem
import net.oh4ma.advancehotspot.ui.devices.DevicesUiState
import net.oh4ma.advancehotspot.web.WebServerState
import net.oh4ma.advancehotspot.web.WebSettings

private const val LOCAL_NETWORK = Manifest.permission.ACCESS_LOCAL_NETWORK

/** 網頁設定：開關、密碼、連接埠與目前的網址。 */
@Composable
fun WebAccessSection(state: DevicesUiState) {
    val config by WebSettings.config.collectAsStateWithLifecycle()
    val serverState by WebSettings.serverState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    // 密碼欄一直顯示目前的密碼，可切換顯示或隱藏
    var savedPassword by remember { mutableStateOf(WebSettings.currentPassword()) }
    var password by rememberSaveable { mutableStateOf(savedPassword.orEmpty()) }
    var passwordVisible by rememberSaveable { mutableStateOf(false) }
    var passwordInvalid by rememberSaveable { mutableStateOf(false) }
    var passwordSaved by rememberSaveable { mutableStateOf(false) }
    var portText by rememberSaveable(config.port) { mutableStateOf(config.port.toString()) }
    var portInvalid by rememberSaveable { mutableStateOf(false) }
    // Android 17 會擋下沒有這個權限的 App 與區域網路之間的連線，熱點用戶端也包含在內
    val context = LocalContext.current
    val localNetworkGranted = { context.checkSelfPermission(LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED }
    var localNetworkAllowed by remember { mutableStateOf(localNetworkGranted()) }
    val localNetworkRequest = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        localNetworkAllowed = it
    }
    LifecycleResumeEffect(Unit) {
        localNetworkAllowed = localNetworkGranted()
        onPauseOrDispose {}
    }

    SectionHeader(stringResource(R.string.web_title))
    SegmentedGroup {
        item("toggle") { shapes ->
            SwitchItem(
                shapes = shapes,
                title = stringResource(R.string.web_switch),
                supporting = stringResource(
                    if (config.hasPassword) R.string.web_description else R.string.web_needs_password,
                ),
                checked = config.enabled,
                onCheckedChange = {
                    if (it && !localNetworkAllowed) localNetworkRequest.launch(LOCAL_NETWORK)
                    WebSettings.setEnabled(it)
                },
                enabled = config.hasPassword,
                icon = R.drawable.ic_public,
            )
        }
        if (config.enabled && !localNetworkAllowed) {
            item("permission") { shapes ->
                SegmentSurface(shapes) {
                    HintText(stringResource(R.string.web_local_network_needed), isError = true)
                    FilledTonalButton(
                        onClick = { localNetworkRequest.launch(LOCAL_NETWORK) },
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Text(stringResource(R.string.web_local_network_grant))
                    }
                }
            }
        }
        if (config.enabled) {
            item("address") { shapes ->
                SegmentSurface(shapes) {
                    val downstream = state.routingStatus.downstream
                    when (val server = serverState) {
                        is WebServerState.Failed -> HintText(stringResource(R.string.web_failed, server.message), isError = true)
                        is WebServerState.Running -> if (downstream == null) {
                            Text(stringResource(R.string.web_waiting), style = MaterialTheme.typography.bodyMedium)
                        } else {
                            // 自訂內網啟用時，裝置拿到的是內網網段，要連到內網閘道
                            val host = if (state.intranetEnabled) state.gateway else downstream.address
                            Text(stringResource(R.string.web_address_label), style = MaterialTheme.typography.labelLarge)
                            SelectionContainer {
                                Text("http://$host:${server.port}", style = MaterialTheme.typography.titleMedium)
                            }
                            HintText(stringResource(R.string.web_address_hint))
                        }
                        WebServerState.Stopped -> Text(
                            stringResource(R.string.web_waiting),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        }
        item("password") { shapes ->
            SegmentSurface(shapes) {
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = password,
                        onValueChange = {
                            password = it
                            passwordInvalid = false
                            passwordSaved = false
                        },
                        label = { Text(stringResource(R.string.web_password)) },
                        isError = passwordInvalid,
                        supportingText = {
                            Text(
                                when {
                                    passwordInvalid -> stringResource(R.string.web_password_error, WebSettings.MIN_PASSWORD_LENGTH)
                                    passwordSaved -> stringResource(R.string.web_password_saved)
                                    config.hasPassword -> stringResource(R.string.web_password_hint_change)
                                    else -> stringResource(R.string.web_password_hint, WebSettings.MIN_PASSWORD_LENGTH)
                                },
                            )
                        },
                        visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { passwordVisible = !passwordVisible }) {
                                Icon(
                                    painterResource(if (passwordVisible) R.drawable.ic_visibility_off else R.drawable.ic_visibility),
                                    contentDescription = stringResource(
                                        if (passwordVisible) R.string.action_hide else R.string.action_show,
                                    ),
                                )
                            }
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    FilledTonalButton(
                        onClick = {
                            val candidate = password
                            scope.launch {
                                // PBKDF2 需要一點時間，不要卡住畫面
                                val saved = withContext(Dispatchers.Default) { WebSettings.setPassword(candidate) }
                                passwordInvalid = !saved
                                passwordSaved = saved
                                if (saved) savedPassword = candidate
                            }
                        },
                        enabled = password.isNotEmpty() && password != savedPassword,
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.padding(top = 8.dp),
                    ) {
                        Text(stringResource(R.string.web_password_set))
                    }
                }
            }
        }
        item("port") { shapes ->
            SegmentSurface(shapes) {
                Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = portText,
                        onValueChange = {
                            portText = it.filter(Char::isDigit).take(5)
                            portInvalid = false
                        },
                        label = { Text(stringResource(R.string.web_port)) },
                        isError = portInvalid,
                        supportingText = {
                            Text(
                                stringResource(
                                    if (portInvalid) R.string.web_port_error else R.string.web_port_hint,
                                    WebSettings.PORT_RANGE.first,
                                    WebSettings.PORT_RANGE.last,
                                ),
                            )
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    FilledTonalButton(
                        onClick = { portInvalid = !WebSettings.setPort(portText.toIntOrNull() ?: -1) },
                        enabled = portText != config.port.toString(),
                        shapes = ButtonDefaults.shapes(),
                        modifier = Modifier.padding(top = 8.dp),
                    ) {
                        Text(stringResource(R.string.action_apply))
                    }
                }
            }
        }
    }
}
