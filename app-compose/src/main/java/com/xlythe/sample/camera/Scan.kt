package com.xlythe.sample.camera

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.xlythe.compose.camera.Camera
import com.xlythe.compose.camera.Permissions
import com.xlythe.compose.camera.barcodes
import com.xlythe.compose.camera.rememberCameraController
import com.xlythe.view.camera.Barcode
import kotlinx.coroutines.launch

@Composable
fun QrCodeDemoScreen() {
    val context = LocalContext.current
    val cameraController = rememberCameraController()
    // Scans while this screen is shown and the camera is open, entering the scanner again each
    // time the camera reopens.
    val barcodes = remember(cameraController) {
        cameraController.barcodes(Barcode.Format.ALL_FORMATS)
    }
    val detectedBarcodes by barcodes.collectAsStateWithLifecycle(initialValue = emptyList())
    var hasRequiredPermissions by remember { mutableStateOf(false) }

    val allPermissions = remember { (Permissions.REQUIRED_PERMISSIONS + Permissions.OPTIONAL_PERMISSIONS).distinct().toTypedArray() }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissionsMap ->
        hasRequiredPermissions = Permissions.REQUIRED_PERMISSIONS.all { permissionsMap[it] == true }
    }

    LaunchedEffect(Unit) { permissionLauncher.launch(allPermissions) }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {

        // Read so a granted answer shows the camera; checked again here for what it needs.
        if (hasRequiredPermissions
            && ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED) {
            Box(modifier = Modifier.fillMaxWidth().weight(1f).clip(RoundedCornerShape(24.dp))) {
                Camera(
                    controller = cameraController,
                    modifier = Modifier.fillMaxSize()
                )

                if (detectedBarcodes.isNotEmpty()) {
                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(16.dp)
                            .fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        detectedBarcodes.forEach { barcode ->
                            val url = barcode.url
                            val wifi = barcode.wifi
                            val phone = barcode.phone
                            val email = barcode.email
                            val sms = barcode.sms
                            val geo = barcode.geoPoint
                            val text = barcode.displayValue ?: barcode.rawValue

                            val (title, action) = when {
                                url != null && url.url != null -> "Open URL: ${url.url}" to {
                                    try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url.url))) } catch (_: Exception) {}
                                }
                                wifi != null && wifi.ssid != null -> "Connect Wi-Fi: ${wifi.ssid}" to {
                                    Toast.makeText(context, "Connecting to Wi-Fi: ${wifi.ssid}", Toast.LENGTH_SHORT).show()
                                }
                                phone != null && phone.number != null -> "Call: ${phone.number}" to {
                                    try { context.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${phone.number}"))) } catch (_: Exception) {}
                                }
                                email != null && email.address != null -> "Email: ${email.address}" to {
                                    try { context.startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:${email.address}"))) } catch (_: Exception) {}
                                }
                                sms != null && sms.phoneNumber != null -> "SMS: ${sms.phoneNumber}" to {
                                    try { context.startActivity(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${sms.phoneNumber}"))) } catch (_: Exception) {}
                                }
                                geo != null -> "Location: ${geo.lat}, ${geo.lng}" to {
                                    try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("geo:${geo.lat},${geo.lng}"))) } catch (_: Exception) {}
                                }
                                text != null -> "Search: $text" to {
                                    try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=${Uri.encode(text)}"))) } catch (_: Exception) {}
                                }
                                else -> "Barcode detected" to {}
                            }

                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { action() },
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                                shape = RoundedCornerShape(16.dp),
                                elevation = CardDefaults.cardElevation(6.dp)
                            ) {
                                Text(
                                    text = title,
                                    modifier = Modifier.padding(16.dp),
                                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onPrimaryContainer)
                                )
                            }
                        }
                    }
                }
            }
        } else {
            Button(onClick = { permissionLauncher.launch(allPermissions) }) {
                Text("Request Permission")
            }
        }
    }
}
