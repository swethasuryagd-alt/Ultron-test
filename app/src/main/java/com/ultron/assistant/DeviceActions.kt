package com.ultron.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.MediaStore
import android.telecom.TelecomManager
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

data class ContactInfo(val name: String, val phone: String)

class DeviceActions(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = UltronPrefs(appContext)
    private val tts = TtsManager.getInstance(appContext)
    private val mainHandler = Handler(Looper.getMainLooper())

    fun findContact(queryName: String): ContactInfo? {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.READ_CONTACTS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        val clean = queryName.trim()
        if (clean.isEmpty()) return null
        val uri = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER
        )
        val selection = "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?"
        val args = arrayOf("%$clean%")
        return try {
            appContext.contentResolver.query(uri, projection, selection, args, null)?.use { c ->
                var exactMatch: ContactInfo? = null
                var partialMatch: ContactInfo? = null
                while (c.moveToNext()) {
                    val name = c.getString(0) ?: continue
                    val number = c.getString(1) ?: continue
                    val info = ContactInfo(name, number)
                    if (name.equals(clean, ignoreCase = true)) {
                        exactMatch = info
                        break
                    }
                    if (partialMatch == null) partialMatch = info
                }
                exactMatch ?: partialMatch
            }
        } catch (_: Exception) {
            null
        }
    }

    fun sendWhatsAppMessage(contact: ContactInfo, message: String, mode: UltronMode): String {
        val digits = contact.phone.replace(Regex("[^0-9]"), "")
        val normalized = if (digits.length == 10) "91$digits" else digits
        if (normalized.isEmpty()) {
            return "Could not find a valid phone number for ${contact.name}."
        }
        val encoded = URLEncoder.encode(message, "UTF-8")
        val waUri = Uri.parse("https://wa.me/$normalized?text=$encoded")
        val intent = Intent(Intent.ACTION_VIEW, waUri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            setPackage("com.whatsapp")
        }
        return try {
            val accReady = UltronAccessibilityService.isConnected()
            if (accReady) UltronAccessibilityService.armWhatsAppAutoSend()
            appContext.startActivity(intent)
            PipelineTraceBus.log(
                TraceCategory.ACTION,
                "WhatsApp wa.me launched (accessibility=${if (accReady) "ON" else "OFF"})",
                mode
            )
            if (accReady) "Opening WhatsApp and sending to ${contact.name}."
            else "Opening WhatsApp for ${contact.name}. Enable Ultron Accessibility for automatic send, or tap Send."
        } catch (_: Exception) {
            try {
                val generic = Intent(Intent.ACTION_VIEW, waUri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                appContext.startActivity(generic)
                "Opening WhatsApp link for ${contact.name}."
            } catch (_: Exception) {
                "WhatsApp is not installed on this phone."
            }
        }
    }

    fun findNewestDownload(): Pair<Uri, String>? {
        // 1. Try MediaStore Downloads (Android 10+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val projection = arrayOf(
                    MediaStore.Downloads._ID,
                    MediaStore.Downloads.DISPLAY_NAME,
                    MediaStore.Downloads.DATE_MODIFIED
                )
                appContext.contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    projection,
                    null,
                    null,
                    "${MediaStore.Downloads.DATE_MODIFIED} DESC"
                )?.use { c ->
                    if (c.moveToFirst()) {
                        val id = c.getLong(0)
                        val name = c.getString(1) ?: "download_file"
                        val uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                        return Pair(uri, name)
                    }
                }
            } catch (_: Exception) {
            }
        }

        // 2. Fallback to direct Downloads directory scan
        return try {
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val newest = dir.listFiles()?.filter { it.isFile }?.maxByOrNull { it.lastModified() }
                ?: return null
            val uri = FileProvider.getUriForFile(
                appContext,
                "${appContext.packageName}.fileprovider",
                newest
            )
            Pair(uri, newest.name)
        } catch (_: Exception) {
            null
        }
    }

    fun openShareSheet(fileUri: Uri, fileName: String, contact: ContactInfo?, mode: UltronMode): String {
        return try {
            val mime = appContext.contentResolver.getType(fileUri) ?: "*/*"
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, fileUri)
                if (contact != null) {
                    putExtra(Intent.EXTRA_TEXT, "For ${contact.name}")
                    val digits = contact.phone.replace(Regex("[^0-9]"), "")
                    val jid = (if (digits.length == 10) "91$digits" else digits) + "@s.whatsapp.net"
                    putExtra("jid", jid)
                }
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val chooser = Intent.createChooser(sendIntent, "Send $fileName").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            appContext.startActivity(chooser)
            PipelineTraceBus.log(TraceCategory.ACTION, "Opened share sheet for $fileName", mode)
            "Opened the share sheet for $fileName."
        } catch (_: Exception) {
            "Could not open the share sheet for that file."
        }
    }

    /**
     * Creates an alarm or calendar event from parsed reminder details and returns the spoken read-back.
     */
    fun createReminder(title: String, cal: Calendar, preferAlarm: Boolean, mode: UltronMode): String {
        val dateFmt = SimpleDateFormat("EEEE, MMMM d 'at' h:mm a", Locale.getDefault())
        val readBack = dateFmt.format(cal.time)
        return try {
            if (preferAlarm) {
                val alarmIntent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                    putExtra(AlarmClock.EXTRA_MESSAGE, title)
                    putExtra(AlarmClock.EXTRA_HOUR, cal.get(Calendar.HOUR_OF_DAY))
                    putExtra(AlarmClock.EXTRA_MINUTES, cal.get(Calendar.MINUTE))
                    putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                appContext.startActivity(alarmIntent)
                PipelineTraceBus.log(TraceCategory.ACTION, "Alarm created: $title ($readBack)", mode)
                "Alarm set for $readBack: $title."
            } else {
                val calIntent = Intent(Intent.ACTION_INSERT).apply {
                    data = CalendarContract.Events.CONTENT_URI
                    putExtra(CalendarContract.Events.TITLE, title)
                    putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, cal.timeInMillis)
                    putExtra(CalendarContract.EXTRA_EVENT_END_TIME, cal.timeInMillis + 30 * 60_000L)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                appContext.startActivity(calIntent)
                PipelineTraceBus.log(TraceCategory.ACTION, "Calendar reminder opened: $title ($readBack)", mode)
                "Reminder set for $readBack: $title."
            }
        } catch (_: Exception) {
            "Could not open the clock or calendar app to set that reminder."
        }
    }

    /**
     * Answers an incoming call, enables speakerphone, speaks the busy greeting + saved message, then ends the call.
     */
    @SuppressLint("MissingPermission")
    fun attendCallAndDeliverMessage(mode: UltronMode): String {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.ANSWER_PHONE_CALLS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            val msg = "Allow phone call permission first so Ultron can attend the call."
            PipelineTraceBus.log(TraceCategory.SECURITY, msg, mode)
            return msg
        }

        val telecom = appContext.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager
        val audio = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

        if (telecom == null) {
            return "Phone call service is not available on this device."
        }

        return try {
            telecom.acceptRingingCall()
            PipelineTraceBus.log(TraceCategory.ACTION, "Call accepted; enabling speakerphone", mode)

            mainHandler.postDelayed({
                try {
                    audio?.mode = AudioManager.MODE_IN_COMMUNICATION
                    @Suppress("DEPRECATION")
                    audio?.isSpeakerphoneOn = true
                } catch (_: Exception) {
                }

                val owner = prefs.ownerName
                val customMsg = prefs.callBusyMessage
                val spoken = "This is $owner's assistant. $owner is busy. Please call later. $customMsg"
                PipelineTraceBus.log(
                    TraceCategory.ACTION,
                    "Speaking on speakerphone (caller audio depends on phone hardware): \"$spoken\"",
                    mode
                )
                tts.speakForCall(spoken) {
                    mainHandler.postDelayed({
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            try {
                                @Suppress("DEPRECATION")
                                telecom.endCall()
                                PipelineTraceBus.log(TraceCategory.ACTION, "Call ended after message", mode)
                            } catch (_: Exception) {
                                PipelineTraceBus.log(TraceCategory.ACTION, "Could not end call automatically", mode)
                            }
                        } else {
                            PipelineTraceBus.log(
                                TraceCategory.ACTION,
                                "Android 8.0/8.1 does not allow automatic hangup; please end the call manually",
                                mode
                            )
                        }
                    }, 500L)
                }
            }, 900L)

            "Attending the call on speakerphone and delivering your message. Note: the caller hears the speakerphone voice, and call routing depends on your phone."
        } catch (_: Exception) {
            "No incoming call could be answered right now."
        }
    }
}
