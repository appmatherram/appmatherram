package com.example.data.messaging

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

private const val TAG_FCM = "MatherramFCM"
private const val CHANNEL_OPS_ID = "matherram_ops_alerts"

/**
 * Servicio de mensajería Firebase Cloud Messaging (FCM) para alertas operativas accionables.
 * Usa VISIBILITY_PRIVATE para jamás exponer datos comerciales sensibles en la pantalla bloqueada.
 */
class MatherramMessagingService : FirebaseMessagingService() {

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return
        runCatching {
            val dbId = applicationContext.getString(R.string.firestore_database_id)
            FirebaseFirestore.getInstance(dbId)
                .collection("users")
                .document(uid)
                .update(
                    mapOf(
                        "fcmToken" to token,
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ),
                )
        }.onFailure { e ->
            Log.w(TAG_FCM, "Could not sync new FCM token: ${e.message}")
        }
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        val title = message.data["title"]
            ?: message.notification?.title
            ?: "Alerta operativa MATHERRAM"
        // Mensaje breve genérico para evitar filtrar cantidades/precios en notificaciones públicas
        val body = message.data["publicSummary"]
            ?: message.notification?.body
            ?: "Tienes una tarea pendiente por revisar dentro de MATHERRAM."

        showPrivateOperationalNotification(applicationContext, title, body)
    }

    companion object {
        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val existing = manager.getNotificationChannel(CHANNEL_OPS_ID)
                if (existing == null) {
                    val channel = NotificationChannel(
                        CHANNEL_OPS_ID,
                        "Alertas administrativas MATHERRAM",
                        NotificationManager.IMPORTANCE_DEFAULT,
                    ).apply {
                        description = "Solicitudes de acceso, cierres listos e incidencias pendientes"
                        lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
                    }
                    manager.createNotificationChannel(channel)
                }
            }
        }

        fun showPrivateOperationalNotification(
            context: Context,
            title: String,
            body: String,
            notificationId: Int = (System.currentTimeMillis() % 100_000L).toInt(),
        ) {
            ensureChannel(context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) return
            }

            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                notificationId,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val publicFallback = NotificationCompat.Builder(context, CHANNEL_OPS_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("MATHERRAM")
                .setContentText("Actividad operativa pendiente de revisión.")
                .build()

            val builder = NotificationCompat.Builder(context, CHANNEL_OPS_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(body)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicFallback)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)

            runCatching {
                NotificationManagerCompat.from(context).notify(notificationId, builder.build())
            }
        }
    }
}
