package eu.kanade.tachiyomi.ui.browse.source.local

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.util.Screen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import mihon.app.di.appGraph
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.source.local.io.RemoteComicConnection
import tachiyomi.source.local.io.RemoteComicProtocol

class RemoteComicConnectionScreen(private val protocol: RemoteComicProtocol) : Screen() {
    @Composable
    override fun Content() {
        val navigator = LocalNavigator.currentOrThrow
        val context = LocalContext.current
        val library = remember { context.appGraph.remoteComicLibrary }
        val original = remember { library.connection(protocol) }
        val scope = rememberCoroutineScope()
        var address by remember { mutableStateOf(original?.address.orEmpty()) }
        var username by remember { mutableStateOf(original?.username.orEmpty()) }
        var password by remember { mutableStateOf(original?.password.orEmpty()) }
        var domain by remember { mutableStateOf(original?.domain.orEmpty()) }
        var saving by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf(false) }
        val smb = protocol == RemoteComicProtocol.Smb
        val connection = remember(address, username, password, domain) {
            RemoteComicConnection.create(protocol, address, username, password, domain)
        }

        Scaffold(
            topBar = {
                AppBar(
                    title = stringResource(
                        if (smb) {
                            MR.strings.local_browser_smb_connection
                        } else {
                            MR.strings.local_browser_webdav_connection
                        },
                    ),
                    navigateUp = navigator::pop,
                )
            },
        ) { padding ->
            Box(
                Modifier.fillMaxSize().padding(padding).imePadding().verticalScroll(rememberScrollState()),
                contentAlignment = Alignment.TopCenter,
            ) {
                Column(
                    modifier = Modifier.widthIn(max = 580.dp).fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    OutlinedTextField(
                        value = address,
                        onValueChange = {
                            address = it
                            error = false
                        },
                        label = { Text(stringResource(MR.strings.local_browser_remote_address)) },
                        supportingText = { Text(if (smb) "smb://server/share" else "https://server/comics/") },
                        isError = address.isNotBlank() && connection == null,
                        enabled = !saving,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = username,
                        onValueChange = {
                            username = it
                            error = false
                        },
                        label = { Text(stringResource(MR.strings.username)) },
                        enabled = !saving,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = password,
                        onValueChange = {
                            password = it
                            error = false
                        },
                        label = { Text(stringResource(MR.strings.password)) },
                        enabled = !saving,
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (smb) {
                        OutlinedTextField(
                            value = domain,
                            onValueChange = {
                                domain = it
                                error = false
                            },
                            label = { Text(stringResource(MR.strings.local_browser_smb_domain)) },
                            enabled = !saving,
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (error) {
                        Text(
                            stringResource(MR.strings.local_browser_remote_connection_error),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (saving) LinearProgressIndicator(Modifier.fillMaxWidth())
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    ) {
                        if (original != null) {
                            TextButton(
                                enabled = !saving,
                                onClick = {
                                    library.remove(protocol)
                                    navigator.pop()
                                },
                            ) {
                                Text(stringResource(MR.strings.action_remove))
                            }
                        }
                        Button(
                            enabled = connection != null && !saving,
                            onClick = {
                                val candidate = connection ?: return@Button
                                saving = true
                                error = false
                                scope.launch {
                                    try {
                                        library.list(candidate, emptyList())
                                        library.save(candidate)
                                        navigator.pop()
                                    } catch (exception: CancellationException) {
                                        throw exception
                                    } catch (_: Exception) {
                                        error = true
                                    } finally {
                                        saving = false
                                    }
                                }
                            },
                        ) {
                            Text(stringResource(MR.strings.local_browser_remote_test_save))
                        }
                    }
                }
            }
        }
    }
}
