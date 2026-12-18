package com.xmeye.client.ui.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

/**
 * The only login surface in the app: the device's serial number and its password, and a button.
 * No accounts, no cloud ceremony. Validation feedback is inline; [OnboardingState.Connecting]
 * replaces the button's work with a spinner and [OnboardingState.Error] explains itself in place.
 */
@Composable
fun OnboardingScreen(viewModel: OnboardingViewModel) {
    val sn by viewModel.sn.text.collectAsState()
    val snError by viewModel.sn.error.collectAsState()
    val password by viewModel.password.text.collectAsState()
    val canConnect by viewModel.canConnect.collectAsState()
    val state by viewModel.state.collectAsState()

    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(text = "XMEye Client", style = MaterialTheme.typography.headlineMedium)
        Text(
            text = "Log in with the serial number on the device and the password it was set up with",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 4.dp),
        )

        OutlinedTextField(
            value = sn,
            onValueChange = viewModel.sn::onChange,
            label = { Text("Serial number") },
            isError = snError != null,
            supportingText = { snError?.let { Text(it) } },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(top = 24.dp),
        )
        OutlinedTextField(
            value = password,
            onValueChange = viewModel.password::onChange,
            label = { Text("Device password") },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        )

        when (val current = state) {
            OnboardingState.Connecting -> CircularProgressIndicator(modifier = Modifier.padding(top = 24.dp))
            is OnboardingState.Error -> Text(
                text = current.message,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 24.dp),
            )
            else -> {}
        }

        Button(
            onClick = viewModel::connect,
            enabled = canConnect,
            modifier = Modifier.fillMaxWidth().padding(top = 24.dp),
        ) {
            Text("Connect")
        }
    }
}
