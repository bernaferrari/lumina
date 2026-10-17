package com.lumina.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.lumina.ui.res.*
import com.lumina.ui.text.fill
import org.jetbrains.compose.resources.stringResource

@Composable
fun LuminaRelayConnectCard(
    isHosting: Boolean,
    myDeviceId: String?,
    myDevicePassword: String?,
    onConnect: (deviceId: String, password: String) -> Unit,
    modifier: Modifier = Modifier,
    embedded: Boolean = false,
) {
    val l10nPassword = stringResource(Res.string.common_password)
    var deviceId by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }

    val content: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                text = stringResource(Res.string.ui_connect_with_a_code_bdd0a7),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(Res.string.ui_someone_shared_a_9_digit_id_and_password_with_yo_a93f3a),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (isHosting && !myDeviceId.isNullOrBlank()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(Res.string.ui_your_lumina_id_3ccb04),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = myDeviceId,
                        style = MaterialTheme.typography.headlineSmall,
                        fontFamily = MaterialTheme.typography.bodyMedium.fontFamily,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    if (!myDevicePassword.isNullOrBlank()) {
                        Text(
                            text = l10nPassword.fill(myDevicePassword),
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = MaterialTheme.typography.bodyMedium.fontFamily,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Text(
                            text = stringResource(Res.string.ui_password_saved_on_this_device_share_the_one_you__456d41),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = stringResource(Res.string.ui_give_this_id_and_password_to_the_person_who_need_480293),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                ConnectionFormField(
                    autoFocus = true,
                    value = deviceId,
                    onValueChange = { deviceId = it.filter { character -> character in '0'..'9' }.take(9) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = stringResource(Res.string.ui_lumina_id_473445),
                    placeholder = { Text(stringResource(Res.string.ui_9_digit_id_a9701f)) },
                    keyboardOptions =
                    KeyboardOptions(
                        keyboardType = KeyboardType.Number,
                        imeAction = ImeAction.Next,
                    ),
                )
                ConnectionFormField(
                    value = password,
                    onValueChange = { password = it.take(32) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = stringResource(Res.string.ui_password_8be3c9),
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions =
                    KeyboardOptions(
                        keyboardType = KeyboardType.Password,
                        imeAction = ImeAction.Go,
                    ),
                    onSubmit = {
                        val id = deviceId.trim()
                        val pass = password.trim()
                        if (id.length == 9 && pass.isNotEmpty()) onConnect(id, pass)
                    },
                )
            }

            OmarchyButton(
                onClick = {
                    val id = deviceId.trim()
                    val pass = password.trim()
                    if (id.length == 9 && pass.isNotEmpty()) onConnect(id, pass)
                },
                enabled = deviceId.length == 9 && password.isNotBlank(),
                shape = RoundedCornerShape(4.dp),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text(stringResource(Res.string.connect))
            }
        }
    }
    if (embedded) {
        content()
    } else {
        LuminaExpressiveSurface(modifier = modifier) { content() }
    }
}
